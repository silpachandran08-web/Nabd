package com.nabd.comms.send;

import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.provider.Provider;
import com.nabd.comms.sender.RouteStore;
import com.nabd.comms.sender.SenderClientFactory;
import com.nabd.comms.sender.SenderSelector;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * COM-007 / COM-020 / COM-017: the production WhatsApp send path. Each {@link #tick} reads the 'queued' WhatsApp rows of every tenant (the
 * sender-admin read policy, V6: reads only, every write runs under the row's own tenant), settles which sender each leaves from
 * ({@link SenderSelector}: the clinic's own number once 'active', else the shared one, evaluated per message), puts it in that sender's lanes
 * and lets that sender's {@link SenderLoop} send through {@link com.nabd.comms.provider.MetaCloudProvider}. Before a message leaves, the
 * send-time consent gate runs and a past notAfter expires it; both settle the row without calling the provider. A 'sending' row older than
 * {@link #STALE_SENDING} (a crashed worker) is picked up again. Run by one replica at a time (leader lock): a 'sending' row is claimable by the
 * same sender, so two pumps must not hold the same row.
 * shortcut: a sender's provider (token) is built once per process; after a token rotation call {@link #evict} or restart. Senders are driven
 * one after the other in a tick, so one slow sender delays the rest by at most its provider timeouts; one thread per sender when that bites.
 */
public class WhatsAppSendWorker {

    static final Duration STALE_SENDING = Duration.ofMinutes(2);
    private static final Logger log = LoggerFactory.getLogger(WhatsAppSendWorker.class);
    private static final UUID NO_TENANT = new UUID(0, 0);

    private record Pump(LaneScheduler scheduler, SenderLoop loop) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SenderSelector selector;
    private final OutboundClaim claim;
    private final SendGate gate;
    private final SenderClientFactory<Provider> providers;
    private final TokenBucket bucket;
    private final Function<UUID, Set<Lane>> allowedLanes;
    private final RouteStore routes;
    private final StreamEventPublisher events;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final double perSecond;
    private final int maxAttempts;
    private final int batch;
    private final Map<UUID, Pump> pumps = new ConcurrentHashMap<>();
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public WhatsAppSendWorker(JdbcTemplate jdbc, TransactionTemplate tx, SenderSelector selector, OutboundClaim claim, SendGate gate,
                              SenderClientFactory<Provider> providers, TokenBucket bucket, Function<UUID, Set<Lane>> allowedLanes, RouteStore routes,
                              StreamEventPublisher events, MeterRegistry metrics, Clock clock, double perSecond, int maxAttempts, int batch) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.selector = selector;
        this.claim = claim;
        this.gate = gate;
        this.providers = providers;
        this.bucket = bucket;
        this.allowedLanes = allowedLanes;
        this.routes = routes;
        this.events = events;
        this.metrics = metrics;
        this.clock = clock;
        this.perSecond = perSecond;
        this.maxAttempts = maxAttempts;
        this.batch = batch;
    }

    public void evict(UUID senderId) {
        providers.evict(senderId);
        pumps.remove(senderId);
    }

    /** @return messages handed to the provider and accepted in this tick */
    public int tick() {
        Instant now = clock.instant();
        for (Row r : due(now)) {
            if (!inFlight.add(r.id())) {
                continue;
            }
            try {
                UUID sender = r.senderId() != null ? r.senderId() : assign(r);
                Pump p = sender == null ? null : pump(sender);
                if (p == null) {
                    inFlight.remove(r.id()); // stays queued: no sender (yet) or its credentials are not usable; the next tick looks again
                    metrics.counter("comms.send.deferred", "reason", sender == null ? "no_sender" : "sender_unavailable").increment();
                    continue;
                }
                p.scheduler().add(new LaneScheduler.Item(r.id(), r.tenantId(), Lane.of(r.priority()), r.createdAt(), now, r.attempts()));
            } catch (RuntimeException e) {
                inFlight.remove(r.id());
                log.warn("send worker could not enqueue a message: {}", e.getClass().getSimpleName());
            }
        }
        int sent = 0;
        for (Pump p : pumps.values()) {
            sent += p.loop().tick();
        }
        return sent;
    }

    private record Row(UUID id, UUID tenantId, UUID senderId, String priority, Instant createdAt, int attempts) {}

    private List<Row> due(Instant now) {
        return tx.execute(st -> {
            admin();
            return jdbc.query("""
                    SELECT id, tenant_id, sender_account_id, priority, created_at, attempts FROM outbound_messages
                    WHERE channel = 'whatsapp' AND (not_before IS NULL OR not_before <= ?)
                      AND (status = 'queued' OR (status = 'sending' AND last_attempt_at < ?))
                    ORDER BY created_at LIMIT ?
                    """, (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4),
                            rs.getTimestamp(5).toInstant(), rs.getInt(6)), Timestamp.from(now), Timestamp.from(now.minus(STALE_SENDING)), batch);
        });
    }

    /** COM-017: the sender for a message that names none, chosen now so a number that became active a moment ago is used by the next send. */
    private UUID assign(Row r) {
        UUID sender = selector.forTenant(r.tenantId()).map(SenderSelector.Selected::senderAccountId).orElse(null);
        if (sender == null) {
            return null;
        }
        Integer n = tx.execute(st -> {
            bind(r.tenantId());
            return jdbc.update("UPDATE outbound_messages SET sender_account_id = ? WHERE id = ? AND sender_account_id IS NULL AND status IN ('queued','sending')", sender, r.id());
        });
        if (n != null && n == 1) {
            return sender;
        }
        // lost the race to a switch-over re-point: take what the row names now
        return tx.execute(st -> {
            bind(r.tenantId());
            return jdbc.queryForList("SELECT sender_account_id FROM outbound_messages WHERE id = ? AND status IN ('queued','sending')", UUID.class, r.id()).stream()
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        });
    }

    private Pump pump(UUID senderId) {
        Pump hit = pumps.get(senderId);
        if (hit != null) {
            return hit;
        }
        Provider provider;
        try {
            provider = providers.forSender(senderId);
        } catch (RuntimeException e) { // unknown/disabled sender or no secret for it
            return null;
        }
        var scheduler = new LaneScheduler();
        var loop = new SenderLoop(senderId, it -> prepare(senderId, it), perSecond, maxAttempts, scheduler, bucket, provider, new Settle(senderId), allowedLanes, clock, metrics);
        return pumps.computeIfAbsent(senderId, id -> new Pump(scheduler, loop));
    }

    /** The send-time checks, then the atomic claim (COM-019). null = nothing to send (settled here, claimed elsewhere, or gone). */
    private Provider.OutboundRequest prepare(UUID senderId, LaneScheduler.Item it) {
        Provider.OutboundRequest req = tx.execute(st -> {
            bind(it.tenantId());
            var row = jdbc.query("""
                    SELECT m.patient_ref, m.not_after, m.status, COALESCE((SELECT COALESCE(t.meta_category, t.category) FROM whatsapp_templates t
                      WHERE (t.name = m.template_name OR t.meta_name = m.template_name) AND t.language = m.language LIMIT 1), 'UTILITY'),
                      m.subject_is_minor
                    FROM outbound_messages m WHERE m.id = ?
                    """, (rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getTimestamp(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)}, it.messageId()).stream().findFirst().orElse(null);
            if (row == null || !List.of("queued", "sending").contains(row[2])) {
                return null;
            }
            Instant now = clock.instant();
            if (row[1] != null && now.isAfter(((Timestamp) row[1]).toInstant())) {
                settle(it.messageId(), "expired", "window-closed", now);
                return null;
            }
            SendGate.Category category = switch (String.valueOf(row[3])) {
                case "MARKETING" -> SendGate.Category.MARKETING;
                case "AUTHENTICATION" -> SendGate.Category.AUTHENTICATION;
                default -> SendGate.Category.UTILITY;
            };
            var decision = gate.check(new SendGate.Request(it.tenantId(), (UUID) row[0], it.messageId(), category, false, null, ZoneOffset.UTC, (Boolean) row[4]));
            if (!decision.allowed()) {
                settle(it.messageId(), "blocked", decision.reason(), now);
                return null;
            }
            return claim.claim(senderId, it);
        });
        if (req == null) {
            inFlight.remove(it.messageId());
        }
        return req;
    }

    private void settle(UUID id, String status, String reason, Instant at) {
        jdbc.update("UPDATE outbound_messages SET status = ?, error_code = ?, updated_at = ? WHERE id = ? AND status IN ('queued','sending')", status, reason, Timestamp.from(at), id);
    }

    /** Outcomes of one sender's loop: the row, the shared-number route for inbound replies (COM-011), and the failure event for Core. */
    private final class Settle implements SenderLoop.Outcomes {
        private final UUID senderId;
        private final JdbcOutcomeStore store = new JdbcOutcomeStore(jdbc);

        Settle(UUID senderId) {
            this.senderId = senderId;
        }

        @Override
        public void sent(LaneScheduler.Item it, String providerMessageId, Instant at) {
            tx.executeWithoutResult(st -> {
                bind(it.tenantId());
                store.sent(it, providerMessageId, at);
                jdbc.queryForList("SELECT m.to_hash FROM outbound_messages m JOIN sender_accounts s ON s.id = m.sender_account_id WHERE m.id = ? AND s.kind = 'SHARED'", byte[].class, it.messageId())
                        .forEach(hash -> routes.recordOutbound(it.tenantId(), senderId, hash, at));
            });
            inFlight.remove(it.messageId());
        }

        @Override
        public void deadLettered(LaneScheduler.Item it, String errorCode, Instant at) {
            tx.executeWithoutResult(st -> {
                bind(it.tenantId());
                store.deadLettered(it, errorCode, at);
                UUID requestId = jdbc.queryForList("SELECT request_id FROM outbound_messages WHERE id = ?", UUID.class, it.messageId()).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("tenantId", it.tenantId().toString());
                d.put("messageId", it.messageId().toString());
                if (requestId != null) {
                    d.put("requestId", requestId.toString());
                }
                d.put("channel", "whatsapp");
                d.put("status", "failed");
                if (errorCode != null && errorCode.matches("[0-9]{1,10}")) {
                    d.put("errorCode", errorCode);
                }
                d.put("at", at.toString());
                d.put("version", at.toEpochMilli());
                events.publish(it.messageId() + ":failed", "comms.message.status_changed.v1", it.tenantId(), d);
            });
            inFlight.remove(it.messageId());
        }
    }

    private void bind(UUID tenantId) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
    }

    private void admin() {
        jdbc.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
        // a pooled connection keeps app.tenant_id = '' after an earlier transaction; the tenant policy would fail casting it to uuid
        bind(NO_TENANT);
    }
}
