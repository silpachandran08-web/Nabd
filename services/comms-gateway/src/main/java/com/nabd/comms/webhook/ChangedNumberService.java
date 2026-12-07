package com.nabd.comms.webhook;

import com.nabd.comms.inbox.FieldCrypto;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * COM-041: Meta's "user changed number" system message. {@link WhatsAppStatusService#store} keeps it (encrypted, field 'wa_changed_number') behind the
 * same signature check as statuses; this drain finds the clinic(s) from the number the message arrived on and tells Core to flag the OLD number
 * (Meta's 'from') for re-verification: Core flags it and audits it, the Edge then asks for a code plus the date of birth before records are shown.
 * A clinic's own number names its clinic; on the shared number every clinic that ever sent to that phone is flagged (a safety flag, so too many is
 * the safe side). The number leaves here only as its SHA-256 (Core's household hash). Core unreachable: the row goes back to pending and the tick
 * retries with exponential backoff (locked_until; Core's flag is idempotent) and the row goes dead only after GIVE_UP_AFTER (24 h), counted as outcome="dead" (alert on it). Nothing here is logged.
 */
@Service
@ConditionalOnProperty({"comms.field-key", "comms.core.base-url"})
public class ChangedNumberService {

    static final String FIELD = "wa_changed_number";
    static final Set<String> TYPES = Set.of("user_changed_number", "customer_changed_number");
    static final Duration GIVE_UP_AFTER = Duration.ofHours(24);
    static final long MAX_BACKOFF_SECONDS = 3600;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final RestClient core;
    private final String token;

    public ChangedNumberService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, ObjectMapper json, MeterRegistry metrics,
                                @Value("${comms.core.base-url}") String coreBaseUrl, @Value("${comms.core.token:}") String coreToken) {
        var f = new JdkClientHttpRequestFactory();
        f.setReadTimeout(Duration.ofSeconds(5));
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
        this.json = json;
        this.metrics = metrics;
        this.core = RestClient.builder().baseUrl(coreBaseUrl).requestFactory(f).build();
        this.token = coreToken;
    }

    @Scheduled(fixedDelayString = "${comms.wa.changed-number-tick-ms:2000}")
    public void scheduledDrain() {
        try {
            drain();
        } catch (RuntimeException e) { // DB down: the rows stay pending and the next tick retries
            metrics.counter("comms.wa.changed_number", "outcome", "drain_error").increment();
        }
    }

    /** @return numbers flagged in Core (a clinic that already had the number flagged or locked counts too: Core answers either way) */
    public int drain() {
        List<Object[]> rows = tx.execute(s -> {
            bind(new UUID(0, 0));
            // claim: SKIP LOCKED plus a 60 s lease in locked_until so two replicas never send the same row
            var claimed = jdbc.query("SELECT id, phone_number_id, body_enc, attempts, received_at < now() - make_interval(secs => ?) FROM inbound_events "
                    + "WHERE status = 'pending' AND field = ? AND (locked_until IS NULL OR locked_until <= now()) ORDER BY id LIMIT 50 FOR UPDATE SKIP LOCKED",
                    (rs, i) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getBytes(3), rs.getInt(4), rs.getBoolean(5)}, (double) GIVE_UP_AFTER.toSeconds(), FIELD);
            for (Object[] c : claimed) {
                jdbc.update("UPDATE inbound_events SET locked_until = now() + interval '60 seconds' WHERE id = ?", c[0]);
            }
            return claimed;
        });
        int sent = 0;
        for (Object[] row : rows) {
            String outcome;
            try {
                outcome = process((String) row[1], (byte[]) row[2]);
            } catch (RuntimeException e) { // Core unreachable, 4xx/5xx
                outcome = (boolean) row[4] ? "dead" : "pending";
            }
            sent += "done".equals(outcome) ? 1 : 0;
            String status = outcome;
            long id = (long) row[0];
            tx.executeWithoutResult(s -> {
                bind(new UUID(0, 0));
                jdbc.update("UPDATE inbound_events SET status = ?, attempts = attempts + 1, last_error_code = CASE WHEN ? = 'done' THEN NULL ELSE ? END, "
                        + "processed_at = CASE WHEN ? = 'pending' THEN NULL ELSE now() END, "
                        + "locked_until = CASE WHEN ? = 'pending' THEN now() + make_interval(secs => least(2 * power(2, least(attempts, 12)), ?)) ELSE NULL END WHERE id = ?",
                        status, status, "pending".equals(status) ? "CORE_UNAVAILABLE" : status.toUpperCase(), status, status, (double) MAX_BACKOFF_SECONDS, id);
            });
            metrics.counter("comms.wa.changed_number", "outcome", outcome).increment();
        }
        return sent;
    }

    /** done = Core told; ignored = no clinic for that number; dead = unreadable. Throws when Core gave no answer (retried). */
    private String process(String phoneNumberId, byte[] enc) {
        String digits;
        try {
            digits = json.readTree(crypto.decrypt(enc).getBytes(StandardCharsets.UTF_8)).path("from").asString("");
        } catch (RuntimeException e) {
            return "dead";
        }
        if (!digits.matches("[0-9]{6,15}")) {
            return "dead";
        }
        List<UUID> tenants = tenantsOf(phoneNumberId, digits);
        if (tenants.isEmpty()) {
            return "ignored";
        }
        String hash = sha256Hex(digits);
        for (UUID tenant : tenants) {
            JsonNode a = core.post().uri("/internal/v1/phone-reverifications:changed-number").header("X-Internal-Token", token)
                    .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(Map.of("tenantId", tenant, "phoneHash", hash)))
                    .retrieve().body(JsonNode.class);
            if (a == null || !a.path("flagged").isBoolean()) {
                throw new IllegalStateException("no answer");
            }
        }
        return "done";
    }

    private List<UUID> tenantsOf(String phoneNumberId, String digits) {
        return tx.execute(s -> {
            jdbc.queryForObject("SELECT set_config('app.route_lookup', 'on', true)", String.class); // SELECT-only policies, see V5 and V43
            var sender = jdbc.query("SELECT id, kind, tenant_id FROM sender_accounts WHERE phone_number_id = ? AND status <> 'disabled'",
                    (rs, i) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)}, phoneNumberId).stream().findFirst();
            if (sender.isEmpty()) {
                return List.<UUID>of();
            }
            if ("TENANT".equals(sender.get()[1])) {
                return List.of((UUID) sender.get()[2]);
            }
            return List.copyOf(new LinkedHashSet<>(jdbc.query("SELECT tenant_id FROM phone_routes WHERE sender_account_id = ? AND phone_hash = ?",
                    (rs, i) -> rs.getObject(1, UUID.class), sender.get()[0], crypto.hash("+" + digits))));
        });
    }

    static String sha256Hex(String digits) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(digits.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void bind(UUID tenant) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
    }
}
