package com.nabd.comms.webhook;

import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.send.StatusApplier;
import com.nabd.comms.usage.UsageService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * COM-015 / COM-010: Meta's 'statuses' webhook items, persist-then-ack like the SMS delivery reports. {@link #store} keeps one encrypted row
 * per (message, status) with only {id, status, timestamp, pricing, error code}: the recipient number Meta echoes is dropped here and
 * never stored. {@link #drain} finds the clinic from the message id (V92 policy), moves the status forward, prices the message once from
 * the pricing object (Meta sends it on the delivered status) and publishes comms.message.status_changed.v1. Nothing here is logged.
 */
@Service
@ConditionalOnProperty("comms.field-key")
public class WhatsAppStatusService {

    static final Set<String> STATUSES = Set.of("sent", "delivered", "read", "failed");
    static final int MAX_ATTEMPTS = 5; // a status can race the send worker's commit of provider_message_id
    private static final Pattern DIGITS = Pattern.compile("^[0-9]{1,10}$");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;
    private final StatusApplier statuses;
    private final UsageService usage;
    private final StreamEventPublisher events;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;

    public WhatsAppStatusService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, UsageService usage, StreamEventPublisher events,
                                 ObjectMapper json, MeterRegistry metrics, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
        this.statuses = new StatusApplier(jdbc);
        this.usage = usage;
        this.events = events;
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** @return status items stored (a repeated delivery stores nothing new; other change fields and message types are not ours) */
    public int store(JsonNode root) {
        return tx.execute(s -> {
            bind(new UUID(0, 0));
            int stored = 0;
            for (JsonNode entry : root.path("entry")) {
                for (JsonNode change : entry.path("changes")) {
                    if (!"messages".equals(change.path("field").asString(""))) {
                        continue;
                    }
                    String number = change.path("value").path("metadata").path("phone_number_id").asString(null);
                    for (JsonNode m : change.path("value").path("messages")) { // COM-041: Meta's changed-number notice, drained by ChangedNumberService
                        String wamid = m.path("id").asString(""), from = m.path("from").asString(m.path("wa_id").asString(""));
                        if (!"system".equals(m.path("type").asString("")) || !ChangedNumberService.TYPES.contains(m.path("system").path("type").asString(""))
                                || wamid.isBlank() || wamid.length() > 128) {
                            continue;
                        }
                        jdbc.update("INSERT INTO inbound_events (source, dedupe_key, field, phone_number_id, body_enc) VALUES ('meta_whatsapp', ?, ?, ?, ?) "
                                + "ON CONFLICT (dedupe_key) DO NOTHING", "wacn:" + wamid, ChangedNumberService.FIELD, number, crypto.encrypt(json.writeValueAsString(Map.of("from", from))));
                    }
                    for (JsonNode st : change.path("value").path("statuses")) {
                        String id = st.path("id").asString(""), status = st.path("status").asString("");
                        if (id.isBlank() || id.length() > 128 || !STATUSES.contains(status)) {
                            metrics.counter("comms.wa.webhook.item", "outcome", "ignored").increment();
                            continue;
                        }
                        Map<String, Object> keep = new LinkedHashMap<>();
                        keep.put("id", id);
                        keep.put("status", status);
                        keep.put("timestamp", st.path("timestamp").asString(""));
                        keep.put("errorCode", st.path("errors").path(0).path("code").asString(""));
                        if (st.path("pricing").isObject()) {
                            keep.put("pricing", Map.of("billable", st.path("pricing").path("billable").asBoolean(true),
                                    "category", st.path("pricing").path("category").asString("")));
                        }
                        stored += jdbc.update("INSERT INTO inbound_events (source, dedupe_key, field, phone_number_id, body_enc) VALUES ('meta_whatsapp', ?, 'wa_status', ?, ?) "
                                + "ON CONFLICT (dedupe_key) DO NOTHING", "wast:" + id + ":" + status, number, crypto.encrypt(json.writeValueAsString(keep)));
                    }
                }
            }
            return stored;
        });
    }

    @Scheduled(fixedDelayString = "${comms.wa.status-tick-ms:2000}")
    public void scheduledDrain() {
        try {
            drain();
        } catch (RuntimeException e) { // DB or Valkey down: the items stay pending and the next tick retries
            metrics.counter("comms.wa.webhook.item", "outcome", "drain_error").increment();
        }
    }

    /** @return statuses applied (the message row moved forward) */
    public int drain() {
        return tx.execute(s -> {
            bind(new UUID(0, 0)); // a pooled connection may hold '' from an earlier transaction, which the RLS ::uuid cast rejects
            var rows = jdbc.query("SELECT id, body_enc FROM inbound_events WHERE status = 'pending' AND field = 'wa_status' ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED",
                    (rs, i) -> new Object[] {rs.getLong(1), rs.getBytes(2)});
            int applied = 0;
            for (Object[] row : rows) {
                long eventId = (long) row[0];
                JsonNode d;
                try {
                    d = json.readTree(crypto.decrypt((byte[]) row[1]).getBytes(StandardCharsets.UTF_8));
                } catch (RuntimeException e) {
                    jdbc.update("UPDATE inbound_events SET status = 'dead', last_error_code = 'UNREADABLE', processed_at = now() WHERE id = ?", eventId);
                    continue;
                }
                String providerId = d.path("id").asString(), status = d.path("status").asString();
                jdbc.queryForObject("SELECT set_config('app.wa_status_lookup', 'on', true)", String.class);
                var msg = jdbc.query("SELECT id, tenant_id, request_id FROM outbound_messages WHERE provider_message_id = ? AND channel = 'whatsapp'",
                        (rs, i) -> new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)}, providerId);
                jdbc.queryForObject("SELECT set_config('app.wa_status_lookup', 'off', true)", String.class);
                if (msg.isEmpty()) { // not ours (Core still sends for clinics not cut over) or not committed yet
                    jdbc.update("UPDATE inbound_events SET attempts = attempts + 1, last_error_code = 'UNKNOWN_MESSAGE', "
                            + "status = CASE WHEN attempts + 1 >= ? THEN 'ignored' ELSE 'pending' END WHERE id = ?", MAX_ATTEMPTS, eventId);
                    continue;
                }
                UUID messageId = msg.get(0)[0], tenant = msg.get(0)[1], requestId = msg.get(0)[2];
                bind(tenant);
                boolean moved = statuses.apply(providerId, status);
                String err = d.path("errorCode").asString("");
                if (moved && "failed".equals(status) && DIGITS.matcher(err).matches()) {
                    jdbc.update("UPDATE outbound_messages SET error_code = ? WHERE id = ?", err, messageId);
                }
                if (d.path("pricing").isObject()) {
                    usage.priceFromMetaStatus(d); // once per message: a later status repeating the pricing prices nothing
                }
                jdbc.update("UPDATE inbound_events SET tenant_id = ?, status = 'done', attempts = attempts + 1, processed_at = now() WHERE id = ?", tenant, eventId);
                if (moved) {
                    applied++;
                    Instant at = clock.instant();
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("tenantId", tenant.toString());
                    data.put("messageId", messageId.toString());
                    if (requestId != null) {
                        data.put("requestId", requestId.toString());
                    }
                    data.put("channel", "whatsapp");
                    data.put("status", status);
                    data.put("at", at.toString());
                    data.put("version", at.toEpochMilli());
                    events.publish(messageId + ":" + status, "comms.message.status_changed.v1", tenant, data);
                }
            }
            return applied;
        });
    }

    private void bind(UUID tenant) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
    }
}
