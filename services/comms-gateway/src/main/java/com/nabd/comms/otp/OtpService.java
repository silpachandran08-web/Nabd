package com.nabd.comms.otp;

import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * COM-009: delivers a one-time code. Core (iam) and patient-edge keep generation and verification; this only delivers.
 * The code becomes a priority-OTP WhatsApp row (an AUTHENTICATION template with the copy-code button, see MetaCloudProvider); the
 * send worker's OTP lane goes before every other lane, so a bulk campaign never delays it, and the COM-027 timer sends the SMS when
 * Meta has not delivered after 30 s. Per number: at most {@link #MAX_PER_HOUR} codes an hour (OTP_RATE_LIMITED, nothing sent).
 * The code lives only encrypted in params_enc (the send and the SMS fallback need it). Neither the code nor the number is logged.
 * shortcut: no 60 s resend cooldown here, Core owns it; staff login carries no tenant, so its row is the all-zero tenant on the shared sender.
 */
public class OtpService {

    public record Sent(UUID messageId, String channel) {}

    public record Status(String status, Instant at) {}

    static final int MAX_PER_HOUR = 5;
    static final Set<String> PURPOSES = Set.of("staff_login", "patient_link", "patient_reverify", "trial_signup");
    static final UUID NO_TENANT = new UUID(0, 0);
    private static final Pattern E164 = Pattern.compile("\\+[1-9][0-9]{7,14}");
    private static final Pattern CODE = Pattern.compile("[0-9A-Za-z]{4,12}");
    private static final Pattern LANG = Pattern.compile("[a-z]{2}(_[A-Z]{2})?");
    private static final Duration RETENTION = Duration.ofDays(7);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final String template;

    public OtpService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, ObjectMapper json, MeterRegistry metrics, Clock clock, String template) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
        this.template = template;
    }

    public Sent send(UUID tenant, String phone, String code, String purpose, String language) {
        if (phone == null || !E164.matcher(phone).matches() || code == null || !CODE.matcher(code).matches() || purpose == null || !PURPOSES.contains(purpose)) {
            throw new InboxException(HttpStatus.BAD_REQUEST, "INVALID_OTP_REQUEST");
        }
        if ("trial_signup".equals(purpose) && tenant != null) { // PLG-OTP: trial_signup is pre-tenant only
            throw new InboxException(HttpStatus.BAD_REQUEST, "INVALID_OTP_REQUEST");
        }
        if (tenant == null && !"staff_login".equals(purpose) && !"trial_signup".equals(purpose)) { // m6: patient purposes always belong to a clinic
            throw new InboxException(HttpStatus.BAD_REQUEST, "INVALID_OTP_REQUEST");
        }
        String lang = language != null && LANG.matcher(language).matches() ? language : "en";
        UUID owner = tenant == null ? NO_TENANT : tenant;
        byte[] hash = crypto.hash(phone);
        Instant now = clock.instant();
        UUID id = UUID.randomUUID();
        Boolean limited = tx.execute(st -> {
            bind(owner);
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(encode(?, 'hex')))", Object.class, hash); // two parallel requests cannot both take the 5th slot
            jdbc.update("DELETE FROM otp_send_log WHERE sent_at < ?", Timestamp.from(now.minus(RETENTION)));
            Integer n = jdbc.queryForObject("SELECT count(*) FROM otp_send_log WHERE phone_hash = ? AND sent_at > ?", Integer.class, hash, Timestamp.from(now.minus(Duration.ofHours(1))));
            if (n != null && n >= MAX_PER_HOUR) {
                return true;
            }
            jdbc.update("INSERT INTO otp_send_log (id, phone_hash, purpose, tenant_id, sent_at) VALUES (?,?,?,?,?)", id, hash, purpose, tenant, Timestamp.from(now));
            jdbc.update("""
                    INSERT INTO outbound_messages (id, tenant_id, request_id, channel, to_address_enc, to_hash, template_name, language, params_enc, priority, status, created_at, updated_at)
                    VALUES (?,?,?, 'whatsapp', ?,?,?,?,?, 'OTP', 'queued', ?, ?)""",
                    id, owner, UUID.randomUUID(), crypto.encrypt(phone), hash, template, lang, crypto.encrypt(json.writeValueAsString(List.of(code))), Timestamp.from(now), Timestamp.from(now));
            return false;
        });
        if (Boolean.TRUE.equals(limited)) {
            metrics.counter("comms.otp", "outcome", "rate_limited").increment();
            throw new InboxException(HttpStatus.TOO_MANY_REQUESTS, "OTP_RATE_LIMITED");
        }
        metrics.counter("comms.otp", "outcome", "accepted").increment();
        return new Sent(id, "whatsapp");
    }

    /** Delivery status for Core's fallback decision; 404 for another clinic's id (RLS) and for anything that is not an OTP row. */
    public Status status(UUID tenant, UUID messageId) {
        UUID owner = tenant == null ? NO_TENANT : tenant;
        return tx.execute(st -> {
            bind(owner);
            return jdbc.query("SELECT status, updated_at FROM outbound_messages WHERE id = ? AND priority = 'OTP'",
                    (rs, i) -> new Status(rs.getString(1), rs.getTimestamp(2).toInstant()), messageId).stream().findFirst()
                    .orElseThrow(() -> new InboxException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND"));
        });
    }

    private void bind(UUID tenant) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
    }
}
