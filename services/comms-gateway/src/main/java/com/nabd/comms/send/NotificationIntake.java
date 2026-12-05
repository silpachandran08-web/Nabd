package com.nabd.comms.send;

import com.nabd.comms.consumer.CommsEventHandler;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.schedule.ScheduledSendStore;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-008 / COM-007: turns Core's comms.notification.requested.v1 into a scheduled WhatsApp row. The event carries ids only; the recipient and
 * template params come from Core's claim check, which also says whether this tenant is switched to the remote gateway ({@code remote}): when it
 * is not, Core's in-process sender owns the request and this handler does nothing, so exactly one system sends it. Redelivery is harmless
 * (UNIQUE tenant_id, request_id, channel). Runs inside the consumer's ledger transaction; a Core outage throws, the consumer retries.
 * SMS_ONLY and EMAIL requests are not WhatsApp's. The scheduler (COM-023) then re-checks the claim, applies the clinic's send windows and queues
 * the row; {@link WhatsAppSendWorker} picks the sender and sends.
 */
public class NotificationIntake implements CommsEventHandler {

    /** Core's claim check as this handler needs it. {@code remote} = the tenant is switched to the gateway and the request is still waiting. */
    public record Claim(boolean remote, String templateKey, String language, List<String> params, String phoneE164, UUID patientId, Instant notBefore, Instant notAfter, boolean subjectIsMinor) {
        public Claim(boolean remote, String templateKey, String language, List<String> params, String phoneE164, UUID patientId, Instant notBefore, Instant notAfter) {
            this(remote, templateKey, language, params, phoneE164, patientId, notBefore, notAfter, false);
        }
    }

    public interface Core {
        /** Empty when Core says the request is gone (404/410). Throws when Core cannot answer. */
        Optional<Claim> claim(UUID requestId);
    }

    private final Core core;
    private final ScheduledSendStore store;
    private final JdbcTemplate jdbc;
    private final FieldCrypto crypto;
    private final ObjectMapper json;
    private final Clock clock;

    public NotificationIntake(Core core, ScheduledSendStore store, JdbcTemplate jdbc, FieldCrypto crypto, ObjectMapper json, Clock clock) {
        this.core = core;
        this.store = store;
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.json = json;
        this.clock = clock;
    }

    @Override
    public java.util.Set<String> types() {
        return java.util.Set.of("comms.notification.requested.v1");
    }

    @Override
    public void handle(Event event) {
        JsonNode d = json.readTree(event.dataJson());
        String policy = d.path("channelPolicy").asString("WHATSAPP_THEN_SMS");
        if (!policy.startsWith("WHATSAPP")) {
            return;
        }
        UUID requestId = UUID.fromString(d.path("requestId").asString());
        Claim c = core.claim(requestId).orElse(null);
        if (c == null || !c.remote() || c.phoneE164() == null) {
            return;
        }
        Instant now = clock.instant();
        Instant notBefore = c.notBefore() != null ? c.notBefore() : d.hasNonNull("notBefore") ? Instant.parse(d.path("notBefore").asString()) : null;
        Instant notAfter = c.notAfter() != null ? c.notAfter() : d.hasNonNull("notAfter") ? Instant.parse(d.path("notAfter").asString()) : null;
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, event.tenantId().toString()); // the consumer's transaction is not bound yet
        if (jdbc.queryForObject("SELECT count(*) FROM outbound_messages WHERE request_id = ? AND channel = 'whatsapp'", Integer.class, requestId) > 0) {
            return; // redelivered
        }
        UUID id = UUID.randomUUID();
        store.schedule(new ScheduledSendStore.NewSend(id, event.tenantId(), requestId, null, crypto.encrypt(normalise(c.phoneE164())), crypto.hash(normalise(c.phoneE164())),
                c.templateKey(), c.language(), d.path("priority").asString("REMINDER"), notBefore, notAfter), now);
        jdbc.update("UPDATE outbound_messages SET patient_ref = ?, params_enc = ?, subject_is_minor = ? WHERE id = ?", c.patientId(), crypto.encrypt(json.writeValueAsString(c.params())), c.subjectIsMinor(), id);
    }

    private static String normalise(String phone) {
        return phone.replaceAll("[^0-9+]", "");
    }
}
