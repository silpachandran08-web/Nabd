package com.nabd.edge;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Consumer group `patient-edge` on the Core/Comms event streams ev:<region>:comms and ev:<region>:scheduling (events.md section 7;
 * one field `ce` with the CloudEvents envelope). Two independent pollers, so a slow conversation step never delays a projection
 * invalidation (target: invalidated within 2 s of the booking). Entries are acknowledged after handling; a failing entry is retried
 * every 5 s and moved to ev:<region>:dlq after 5 attempts.
 */
@Component
public class StreamConsumer {

    static final String GROUP = "patient-edge";
    private static final Logger log = LoggerFactory.getLogger(StreamConsumer.class);
    private static final int MAX_ATTEMPTS = 5;

    private final StringRedisTemplate valkey;
    private final ObjectMapper json;
    private final EdgeProperties props;
    private final MeterRegistry meters;
    private final ConversationEngine engine;
    private final AvailabilityProjection projection;
    private final EtaNotifications notifications;
    private final WaitlistIntent waitlist;
    private final ChangeOfferIntent changeOffers;
    private final AggregatorIndex aggregator;
    private final HandoffService handoff;
    private final ConcurrentHashMap<String, Integer> attempts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastPending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> groups = new ConcurrentHashMap<>();

    StreamConsumer(StringRedisTemplate valkey, ObjectMapper json, EdgeProperties props, MeterRegistry meters, ConversationEngine engine,
                   AvailabilityProjection projection, EtaNotifications notifications, WaitlistIntent waitlist, ChangeOfferIntent changeOffers, AggregatorIndex aggregator, HandoffService handoff) {
        this.handoff = handoff;
        this.aggregator = aggregator;
        this.valkey = valkey;
        this.json = json;
        this.props = props;
        this.meters = meters;
        this.engine = engine;
        this.projection = projection;
        this.notifications = notifications;
        this.waitlist = waitlist;
        this.changeOffers = changeOffers;
    }

    @Scheduled(fixedDelay = 100)
    void pollComms() {
        poll("ev:" + props.region() + ":comms", this::onComms);
    }

    @Scheduled(fixedDelay = 100)
    void pollScheduling() {
        poll("ev:" + props.region() + ":scheduling", this::onScheduling);
    }

    @Scheduled(fixedDelay = 100)
    void pollOrganization() {
        poll("ev:" + props.region() + ":organization", this::onOrganization);
    }

    @Scheduled(fixedDelay = 100)
    void pollVisit() {
        poll("ev:" + props.region() + ":visit", this::onVisit);
    }

    private void poll(String stream, java.util.function.Consumer<JsonNode> handler) {
        try {
            if (groups.get(stream) == null) {
                valkey.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
                    try {
                        c.streamCommands().xGroupCreate(stream.getBytes(StandardCharsets.UTF_8), GROUP, ReadOffset.from("0"), true);
                    } catch (RuntimeException e) {
                        if (!String.valueOf(e.getMessage()).contains("BUSYGROUP") && !String.valueOf(e.getCause()).contains("BUSYGROUP")) {
                            throw e;
                        }
                    }
                    return null;
                });
                groups.put(stream, true);
            }
            org.springframework.data.redis.connection.stream.Consumer me = org.springframework.data.redis.connection.stream.Consumer.from(GROUP, props.consumerName());
            long now = System.currentTimeMillis();
            if (now - lastPending.getOrDefault(stream, 0L) > 5_000) {
                lastPending.put(stream, now);
                handle(stream, handler, valkey.opsForStream().read(me, StreamReadOptions.empty().count(50), StreamOffset.create(stream, ReadOffset.from("0"))));
            }
            handle(stream, handler, valkey.opsForStream().read(me, StreamReadOptions.empty().count(50), StreamOffset.create(stream, ReadOffset.lastConsumed())));
        } catch (RuntimeException e) {
            if (String.valueOf(e.getMessage()).contains("NOGROUP") || String.valueOf(e.getCause()).contains("NOGROUP")) {
                groups.remove(stream);
            }
            meters.counter("edge_stream_poll_errors_total").increment();
        }
    }

    private void handle(String stream, java.util.function.Consumer<JsonNode> handler, List<MapRecord<String, Object, Object>> records) {
        if (records == null) {
            return;
        }
        for (MapRecord<String, Object, Object> r : records) {
            String entry = stream + "/" + r.getId().getValue();
            try {
                handler.accept(json.readTree(String.valueOf(r.getValue().get("ce"))));
                valkey.opsForStream().acknowledge(stream, GROUP, r.getId());
                attempts.remove(entry);
            } catch (RuntimeException e) {
                meters.counter("edge_event_failures_total").increment();
                if (attempts.merge(entry, 1, Integer::sum) >= MAX_ATTEMPTS) {
                    valkey.opsForStream().add("ev:" + props.region() + ":dlq",
                            Map.of("originalStream", stream, "entryId", r.getId().getValue(), "consumer", GROUP));
                    valkey.opsForStream().acknowledge(stream, GROUP, r.getId());
                    attempts.remove(entry);
                    meters.counter("edge_event_dlq_total").increment();
                    log.error("event moved to dlq: {}", entry);
                }
            }
        }
    }

    /** COM-032: staff took the thread (mode human) or handed it back (bot). Keyed by threadId, which the inbound event also carries, so no contact hash is needed. */
    private static final java.time.Duration PAUSE_TTL = java.time.Duration.ofDays(90); // shortcut: a paused thread untouched for 90 days answers again, upgrade to a table if that matters

    private String pauseKey(UUID tenant, String threadId) {
        return "edge:paused:" + tenant + ":" + threadId;
    }

    private void onComms(JsonNode ce) {
        String type = ce.path("type").asString("");
        if ("comms.thread.mode_changed.v1".equals(type)) {
            JsonNode m = ce.path("data");
            String threadId = m.path("threadId").asString("");
            if (!threadId.isBlank()) { // never write the bare "edge:paused:<tenant>:" key
                String key = pauseKey(tenant(ce), threadId);
                if ("human".equals(m.path("mode").asString(""))) {
                    valkey.opsForValue().set(key, "1", PAUSE_TTL);
                } else {
                    valkey.delete(key);
                }
            }
            onModeChanged(ce); // COM-002/030 contact-hash handoff runs alongside the COM-032 thread pause
            return;
        }
        if (!"comms.inbound.received.v1".equals(type)) {
            return;
        }
        JsonNode d = ce.path("data");
        if (d.hasNonNull("threadId") && Boolean.TRUE.equals(valkey.hasKey(pauseKey(tenant(ce), d.path("threadId").asString(""))))) {
            meters.counter("edge_bot_paused_total").increment(); // a person has the thread: the bot sends nothing until it is handed back
            return;
        }
        // `messageId` per the ACC-039 spec; COM-011's published schema names the same id `inboundId`.
        String messageId = d.hasNonNull("messageId") ? d.path("messageId").asString("") : d.path("inboundId").asString("");
        if (messageId.isBlank()) {
            throw new IllegalArgumentException("inbound event without message id");
        }
        engine.process(tenant(ce), messageId, d.path("channel").asString("whatsapp"), d.path("contactHash").asString(""));
    }

    /** COM-002/COM-030: staff took the thread (human) or gave it back (bot). contactHash is Comms' hex of the thread's phone hash, never the number;
     * an event without it (older publisher) cannot be matched to a conversation and is skipped. */
    void onModeChanged(JsonNode ce) {
        JsonNode d = ce.path("data");
        String hash = d.path("contactHash").asString("");
        if (hash.isBlank()) {
            return;
        }
        String channel = d.path("channel").asString("whatsapp");
        long version = d.path("version").asLong(0); // stale redeliveries (older version) are ignored by HandoffService
        switch (d.path("mode").asString("")) {
            case "human" -> handoff.takeOver(tenant(ce), channel, hash, version);
            case "bot" -> handoff.handBack(tenant(ce), channel, hash, version);
            default -> { }
        }
    }

    /** ACC-044: visit.eta.updated.v1 { tenantId, appointmentId, p50, mode, arrived } drives the leave-now / ETA-shift rules. */
    private void onVisit(JsonNode ce) {
        if (!"visit.eta.updated.v1".equals(ce.path("type").asString(""))) {
            return;
        }
        JsonNode d = ce.path("data");
        String p50 = d.path("p50").asString("");
        notifications.onEta(tenant(ce), d.path("appointmentId").asString(""), p50.isEmpty() ? null : java.time.Instant.parse(p50),
                d.path("mode").asString("range"), d.path("arrived").asBoolean(false));
    }

    private void onScheduling(JsonNode ce) {
        if ("scheduling.appointment.cancelled.v1".equals(ce.path("type").asString(""))) {
            notifications.untrack(tenant(ce), ce.path("data").path("appointmentId").asString("")); // ACC-044: no alerts for a cancelled visit
        }
        switch (ce.path("type").asString("")) {
            case "scheduling.appointment.booked.v1", "scheduling.appointment.cancelled.v1", "scheduling.appointment.rescheduled.v1" -> {
                UUID doctor = UUID.fromString(ce.path("data").path("doctorId").asString(""));
                projection.invalidateDoctor(tenant(ce), doctor);
                aggregator.markDirty(tenant(ce), doctor); // ACC-049: next slot rebuilt within 60 s
            }
            case "scheduling.appointment.arrived.v1" -> notifications.markArrived(tenant(ce), ce.path("data").path("appointmentId").asString(""));
            case "scheduling.booking_policy.published.v1" -> projection.invalidateTenant(tenant(ce));
            case "scheduling.booking.routed.v1" -> { // ACC-006: only the staff "other times" offer is ours; every other outcome is for the desk
                JsonNode d = ce.path("data");
                if ("change".equals(d.path("offerKind").asString(""))) {
                    java.util.List<java.time.Instant> slots = new java.util.ArrayList<>();
                    d.path("slots").forEach(x -> slots.add(java.time.Instant.parse(x.asString(""))));
                    changeOffers.onOffer(tenant(ce), d.path("appointmentId").asString(""), d.path("offerId").asString(""), slots);
                }
            }
            case "scheduling.waitlist.offer_made.v1" -> {
                JsonNode d = ce.path("data");
                waitlist.onOfferMade(tenant(ce), d.path("waitlistEntryId").asString(""), java.time.Instant.parse(d.path("slotStart").asString("")),
                        java.time.Instant.parse(d.path("expiresAt").asString("")));
            }
            default -> { }
        }
    }

    /** ACC-051: opt-in or opt-out. Core is asked what is true now (the event carries only the flag), so a replayed event cannot list a clinic that opted out. */
    private void onOrganization(JsonNode ce) {
        if ("organization.listing.changed.v1".equals(ce.path("type").asString(""))) {
            if (ce.path("data").path("listed").asBoolean(true)) {
                aggregator.refresh(tenant(ce));
            } else {
                aggregator.delist(tenant(ce)); // no Core call: removal must not wait on an upstream
            }
        }
    }

    private static UUID tenant(JsonNode ce) {
        String t = ce.hasNonNull("tenantid") ? ce.path("tenantid").asString("") : ce.path("data").path("tenantId").asString("");
        return UUID.fromString(t);
    }
}
