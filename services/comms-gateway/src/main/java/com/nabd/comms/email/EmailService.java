package com.nabd.comms.email;

import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.i18n.PatientCatalogue;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxException;
import com.nabd.comms.provider.Provider;
import com.nabd.comms.send.StatusApplier;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * COM-029: patient and owner email. A message is a short notice and a secure link from a PHI-linted template, never the document: the
 * template is linted again at send time (fail closed), the address is checked against the suppression list (hard bounce, complaint,
 * unsubscribe) before anything reaches the provider, and the consent gate runs like WhatsApp's (UTILITY). Bounce and complaint reports are
 * persisted then acked (inbound_events, field 'email_event') and applied here asynchronously: the address is suppressed, the message
 * moves to 'failed' (HARD_BOUNCE / COMPLAINT) and comms.message.status_changed.v1 (channel email) is published, which is how the desk
 * learns the address is undeliverable. Addresses are encrypted at rest and, like text, never logged.
 */
public class EmailService {

    /** subjectIsMinor (IDC-008): Core's verdict, evaluated at send time. fromName: the clinic's display name; "Clinic X via Nabd" is built here. */
    public record SendRequest(String to, String templateKey, String language, List<String> params, String fromName, UUID patientRef, UUID requestId, Boolean subjectIsMinor) {}

    public record Sent(UUID messageId, String status) {}

    public record TemplateBody(String key, String language, String subject, String bodyHtml, String bodyText) {}

    record Template(UUID id, String key, String language, String subject, String html, String text) {}

    private record Prepared(Sent sent, Template template, String to) {}

    static final Pattern ADDRESS = Pattern.compile("^[^@\\s<>\"]{1,64}@[^@\\s<>\"]+\\.[^@\\s<>\"]{2,}$");
    static final int MAX_PARAMS = 5;
    static final int MAX_PARAM_LENGTH = 300;
    static final int EVENT_MAX_ATTEMPTS = 10;
    private static final Pattern SLOT = Pattern.compile("\\{\\{(\\d+)}}");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FieldCrypto crypto;
    private final EmailProvider provider;
    private final SendGate gate;
    private final EmailPhiLint lint;
    private final StatusApplier statuses;
    private final StreamEventPublisher events;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final String fromAddress;

    public EmailService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, EmailProvider provider, SendGate gate, StreamEventPublisher events,
                        ObjectMapper json, MeterRegistry metrics, Clock clock, String fromAddress) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypto = crypto;
        this.provider = provider;
        this.gate = gate;
        this.lint = new EmailPhiLint(jdbc);
        this.statuses = new StatusApplier(jdbc);
        this.events = events;
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
        this.fromAddress = fromAddress;
    }

    public EmailProvider provider() {
        return provider;
    }

    static String normalise(String address) {
        return address.strip().toLowerCase(Locale.ROOT);
    }

    // ---- templates ------------------------------------------------------------------------------------------------------------

    /** Saves the clinic's own template (one row per key and language, version bumped on change). @throws InboxException 422 EMAIL_TEMPLATE_PHI when the wording is not allowed */
    public void saveTemplate(UUID tenant, TemplateBody t) {
        if (t.key() == null || t.key().isBlank() || t.language() == null || t.language().isBlank() || t.subject() == null || t.subject().isBlank()
                || t.bodyHtml() == null || t.bodyText() == null || t.bodyHtml().isBlank() || t.bodyText().isBlank() || t.subject().length() > 200) {
            throw new InboxException(HttpStatus.BAD_REQUEST, "TEMPLATE_INVALID");
        }
        for (String body : new String[] {t.subject(), t.bodyHtml(), t.bodyText()}) { // a slot beyond the send limit can never be filled
            var slots = SLOT.matcher(body);
            while (slots.find()) {
                if (slots.group(1).length() > 2 || Integer.parseInt(slots.group(1)) > MAX_PARAMS) {
                    throw new InboxException(HttpStatus.BAD_REQUEST, "TEMPLATE_INVALID");
                }
            }
        }
        if (!lint.lint(t.subject(), t.bodyHtml(), t.bodyText()).isEmpty()) {
            metrics.counter("comms.email.template.rejected", "reason", "phi").increment();
            throw new InboxException(HttpStatus.UNPROCESSABLE_ENTITY, "EMAIL_TEMPLATE_PHI");
        }
        tx.executeWithoutResult(s -> {
            bind(tenant);
            int n = jdbc.update("UPDATE email_templates SET subject = ?, body_html = ?, body_text = ?, version = version + 1, status = 'active', updated_at = ? "
                    + "WHERE tenant_id = ? AND key = ? AND language = ?", t.subject(), t.bodyHtml(), t.bodyText(), Timestamp.from(clock.instant()), tenant, t.key(), t.language());
            if (n == 0) {
                jdbc.update("INSERT INTO email_templates (tenant_id, key, language, subject, body_html, body_text) VALUES (?,?,?,?,?,?)",
                        tenant, t.key(), t.language(), t.subject(), t.bodyHtml(), t.bodyText());
            }
        });
    }

    // ---- send -----------------------------------------------------------------------------------------------------------------

    public Sent send(UUID tenant, SendRequest r) {
        if (r.to() == null || !ADDRESS.matcher(r.to().strip()).matches() || r.to().length() > 254) {
            throw new InboxException(HttpStatus.BAD_REQUEST, "RECIPIENT_INVALID");
        }
        List<String> params = r.params() == null ? List.of() : r.params();
        if (r.templateKey() == null || r.templateKey().isBlank() || params.size() > MAX_PARAMS
                || params.stream().anyMatch(p -> p == null || p.length() > MAX_PARAM_LENGTH)) {
            throw new InboxException(HttpStatus.BAD_REQUEST, "PARAMS_INVALID");
        }
        UUID id = UUID.randomUUID();
        Prepared p;
        try {
            p = prepare(tenant, r, normalise(r.to()), id);
        } catch (DuplicateKeyException e) {
            throw new InboxException(HttpStatus.CONFLICT, "DUPLICATE_REQUEST");
        }
        if (p.template() == null || !"sending".equals(p.sent().status())) {
            return p.sent();
        }
        Template t = p.template();
        var result = provider.send(new EmailProvider.EmailRequest(id, fromName(r.fromName()), fromAddress, p.to(), render(t.subject(), params, false),
                render(t.html(), params, true), render(t.text(), params, false)));
        String status = result instanceof Provider.Accepted ? "sent" : "failed";
        tx.executeWithoutResult(s -> {
            bind(tenant);
            Timestamp now = Timestamp.from(clock.instant());
            switch (result) {
                case Provider.Accepted a -> jdbc.update("UPDATE outbound_messages SET status = 'sent', provider_message_id = ?, attempts = 1, last_attempt_at = ?, "
                        + "updated_at = ? WHERE id = ? AND status = 'sending'", a.providerMessageId(), now, now, id);
                case Provider.RateLimited x -> failed(id, x.code(), now);
                case Provider.Transient x -> failed(id, x.code(), now);
                case Provider.Rejected x -> failed(id, x.code(), now);
            }
        });
        metrics.counter("comms.email.send", "outcome", status).increment();
        return new Sent(id, status);
    }

    private Prepared prepare(UUID tenant, SendRequest r, String to, UUID id) {
        return tx.execute(s -> {
            bind(tenant);
            if (r.requestId() != null) {
                var again = jdbc.query("SELECT id, status FROM outbound_messages WHERE request_id = ? AND channel = 'email'",
                        (rs, i) -> new Sent(rs.getObject(1, UUID.class), rs.getString(2)), r.requestId());
                if (!again.isEmpty()) {
                    return new Prepared(again.get(0), null, to);
                }
            }
            String lang = r.language() == null || r.language().isBlank() ? "en" : r.language();
            Template t = jdbc.query("SELECT id, key, language, subject, body_html, body_text FROM email_templates WHERE status = 'active' AND key = ? "
                            + "AND language IN (?, 'en') ORDER BY (language = ?) DESC, tenant_id IS NULL",
                    (rs, i) -> new Template(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)),
                    r.templateKey(), lang, lang).stream().findFirst().orElseThrow(() -> refused(HttpStatus.UNPROCESSABLE_ENTITY, "EMAIL_TEMPLATE_NOT_FOUND"));
            if (!lint.lint(t.subject(), t.html(), t.text()).isEmpty()) { // a row loaded by SQL never skipped the lint
                throw refused(HttpStatus.UNPROCESSABLE_ENTITY, "EMAIL_TEMPLATE_PHI");
            }
            byte[] hash = crypto.hash(to);
            String refusal = jdbc.query("SELECT reason FROM email_suppressions WHERE address_hash = ?", (rs, i) -> rs.getString(1), hash).stream().findFirst()
                    .map(x -> "ADDRESS_UNDELIVERABLE").orElse(null);
            if (refusal == null) {
                var d = gate.check(new SendGate.Request(tenant, r.patientRef(), id, SendGate.Category.UTILITY, false, null, null, Boolean.TRUE.equals(r.subjectIsMinor())));
                refusal = d.allowed() ? null : d.reason();
            }
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.update("""
                    INSERT INTO outbound_messages (id, tenant_id, request_id, channel, patient_ref, to_address_enc, to_hash, template_id, template_name,
                      language, status, error_code, created_at, updated_at, catalogue_version)
                    VALUES (?,?,?, 'email', ?,?,?,?,?, ?,?,?,?,?,?)""",
                    id, tenant, r.requestId(), r.patientRef(), crypto.encrypt(to), hash, t.id(), t.key(), t.language(),
                    refusal == null ? "sending" : "blocked", refusal, now, now, PatientCatalogue.get().version());
            if (refusal != null) {
                metrics.counter("comms_send_refused_total", "reason", refusal).increment();
            }
            return new Prepared(new Sent(id, refusal == null ? "sending" : "blocked"), t, to);
        });
    }

    /** "Clinic X via Nabd": CR, LF, quotes and angle brackets stripped so a name can never inject a header or a second address. */
    static String fromName(String clinic) {
        String c = clinic == null ? "" : clinic.replaceAll("[\\p{Cntrl}\"<>]", " ").replaceAll("\\s+", " ").strip();
        return c.isEmpty() ? "Nabd" : c.substring(0, Math.min(c.length(), 60)).strip() + " via Nabd";
    }

    static String render(String template, List<String> params, boolean html) {
        var m = SLOT.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int n = m.group(1).length() > 4 ? 0 : Integer.parseInt(m.group(1)); // a huge slot index is simply empty, never a 500
            String v = n >= 1 && n <= params.size() ? params.get(n - 1).replaceAll("\\p{Cntrl}", " ") : "";
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(html ? escape(v) : v));
        }
        return m.appendTail(sb).toString();
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    /** True when this address bounced hard, complained or unsubscribed (the desk's "undeliverable" flag); an unknown address is false. */
    public java.util.Optional<String> suppression(String address) {
        return jdbc.query("SELECT reason FROM email_suppressions WHERE address_hash = ?", (rs, i) -> rs.getString(1), crypto.hash(normalise(address))).stream().findFirst();
    }

    // ---- webhook events ---------------------------------------------------------------------------------------------------------

    /** Persist-then-ack: one encrypted row per event, a repeated report stores nothing new. The tenant is unknown until processed. */
    public void storeEvents(List<EmailProvider.Event> evs) {
        tx.executeWithoutResult(s -> {
            bind(new UUID(0, 0));
            for (EmailProvider.Event e : evs) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.providerMessageId());
                m.put("type", e.type());
                m.put("address", e.address());
                jdbc.update("INSERT INTO inbound_events (source, dedupe_key, field, body_enc) VALUES (?,?, 'email_event', ?) ON CONFLICT (dedupe_key) DO NOTHING",
                        "email_" + provider.name(), "email:" + provider.name() + ":" + e.providerMessageId() + ":" + e.type() + ":" + (e.address() == null ? "" : java.util.HexFormat.of().formatHex(crypto.hash(normalise(e.address())))),
                        crypto.encrypt(json.writeValueAsString(m)));
            }
        });
    }

    @Scheduled(fixedDelayString = "${comms.email.event-tick-ms:2000}")
    public void scheduledDrain() {
        try {
            drainEvents();
        } catch (RuntimeException e) {
            metrics.counter("comms.email.events", "outcome", "drain_error").increment();
        }
    }

    /** @return events that moved a message forward or suppressed a new address */
    public int drainEvents() {
        return tx.execute(s -> {
            bind(new UUID(0, 0));
            var rows = jdbc.query("SELECT id, body_enc FROM inbound_events WHERE status = 'pending' AND field = 'email_event' ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED",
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
                String providerId = d.path("id").asString(), type = d.path("type").asString(), address = d.path("address").asString(null);
                Timestamp now = Timestamp.from(clock.instant());
                if (address != null && !type.equals("delivered")) { // the address is the truth even when the message row is unknown
                    applied += jdbc.update("INSERT INTO email_suppressions (address_hash, reason, at) VALUES (?,?,?) ON CONFLICT (address_hash) DO NOTHING",
                            crypto.hash(normalise(address)), type, now);
                }
                jdbc.queryForObject("SELECT set_config('app.dlr_lookup', 'on', true)", String.class);
                var msg = jdbc.query("SELECT id, tenant_id, request_id FROM outbound_messages WHERE provider_message_id = ? AND channel = 'email'",
                        (rs, i) -> new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)}, providerId);
                jdbc.queryForObject("SELECT set_config('app.dlr_lookup', 'off', true)", String.class);
                if (msg.isEmpty()) {
                    boolean suppressedOnly = !type.equals("delivered");
                    jdbc.update("UPDATE inbound_events SET attempts = attempts + 1, last_error_code = 'UNKNOWN_MESSAGE', processed_at = CASE WHEN ? THEN now() END, "
                            + "status = CASE WHEN ? THEN 'done' WHEN attempts + 1 >= ? THEN 'ignored' ELSE 'pending' END WHERE id = ?", suppressedOnly, suppressedOnly, EVENT_MAX_ATTEMPTS, eventId);
                    continue;
                }
                UUID messageId = msg.get(0)[0], tenant = msg.get(0)[1], requestId = msg.get(0)[2];
                bind(tenant);
                String status = type.equals("delivered") ? "delivered" : "failed";
                boolean moved = statuses.apply(providerId, status);
                if (moved && "failed".equals(status)) {
                    jdbc.update("UPDATE outbound_messages SET error_code = ? WHERE id = ?", type.equals("complaint") ? "COMPLAINT" : "HARD_BOUNCE", messageId);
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
                    data.put("channel", "email");
                    data.put("status", status);
                    data.put("at", at.toString());
                    data.put("version", at.toEpochMilli());
                    events.publish(messageId + ":" + status, "comms.message.status_changed.v1", tenant, data);
                }
            }
            return applied;
        });
    }

    private void failed(UUID id, String code, Timestamp now) {
        jdbc.update("UPDATE outbound_messages SET status = 'failed', error_code = ?, attempts = 1, last_attempt_at = ?, updated_at = ? WHERE id = ? AND status = 'sending'",
                code, now, now, id);
    }

    private InboxException refused(HttpStatus status, String code) {
        metrics.counter("comms_send_refused_total", "reason", code).increment();
        return new InboxException(status, code);
    }

    private void bind(UUID tenant) {
        jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
    }
}
