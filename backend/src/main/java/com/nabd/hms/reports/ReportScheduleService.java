package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.GrantsFlattener;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.reports.dto.ReportFrame;
import com.nabd.hms.shared.files.ObjectStorage;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ADM-051: scheduled report delivery. The owner schedules a library report (ADM-047) daily, weekly or monthly at a clinic-local time
 * for staff (WhatsApp link to a PDF, names shown only if the recipient may read them) or an external address (email link to an Excel
 * file, names always masked). Every delivery is a file encrypted with the tenant key behind a 7-day, 3-download link that needs a
 * fresh OTP; nothing about the report travels in a message, an event or a log. A facility is its own tenant, so a schedule only
 * reports its own clinic, and staff recipients must be active staff of that clinic who hold the report's permission. Emails are
 * sent by {@link ReportScheduleJob} after commit: first try + 3 retries, then the delivery is failed and alerted (the owner's
 * reports screen shows it). Creation, every run, every final failure and every download are audited.
 */
@Service
public class ReportScheduleService {

    static final Set<String> FREQUENCIES = Set.of("daily", "weekly", "monthly");
    static final Duration LINK_TTL = Duration.ofDays(7);
    static final int MAX_DOWNLOADS = 3;
    static final int EMAIL_TRIES = 4; // the first try + 3 retries
    static final Duration RETRY_STEP = Duration.ofMinutes(5);
    static final int MAX_RECIPIENTS = 10;
    static final int MAX_DAYS = 92;
    static final Duration OTP_TTL = Duration.ofMinutes(10);
    static final Duration OTP_GAP = Duration.ofSeconds(30);
    static final int OTP_MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final java.util.regex.Pattern EMAIL = java.util.regex.Pattern.compile("^[^@\\s]{1,64}@[^@\\s]+\\.[^@\\s]{2,}$");

    public record Recipient(UUID staffId, String email, String channel) {
    }

    public record CreateRequest(String reportId, Map<String, Object> filters, String frequency, String time, Integer dayOfWeek, Integer dayOfMonth,
                                List<Recipient> recipients) {
    }

    public record Created(UUID scheduleId, Instant nextRunAt) {
    }

    /** status: sent | pending (an email still retrying, a WhatsApp not yet sent by the provider) | failed (at least one delivery failed for good: the owner's alert). */
    public record LastRun(Instant at, String status, int deliveries, int failedDeliveries) {
    }

    public record Summary(UUID scheduleId, String reportId, String frequency, String time, Integer dayOfWeek, Integer dayOfMonth, int recipients,
                          Instant nextRunAt, LastRun lastRun) {
    }

    record EmailDue(UUID deliveryId, String email, String url) {
    }

    public record LinkView(String clinicName, Instant expiresAt, int downloadsLeft, String format) {
    }

    /** Exactly one of phone (staff recipient) and email (external recipient) is set. */
    public record Otp(String phone, String email, String code) {
    }

    public enum Outcome { OK, EXPIRED, OTP_INVALID }

    public record Download(Outcome outcome, String format, byte[] file) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final NotificationPort notifications;
    private final ObjectStorage storage;
    private final FieldCipher cipher;
    private final ObjectMapper json;
    private final ReportLibraryService library;
    private final String webBase;

    ReportScheduleService(JdbcTemplate jdbc, TenantContext tenantContext, ClinicClock clock, AuditService audit, ActorDirectory actors, EventPublisher events,
                          NotificationPort notifications, ObjectStorage storage, FieldCipher cipher, ObjectMapper json, ReportLibraryService library,
                          @Value("${app.patient-web-base-url:http://localhost:3810}") String webBase) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.notifications = notifications;
        this.storage = storage;
        this.cipher = cipher;
        this.json = json;
        this.library = library;
        this.webBase = webBase.replaceAll("/+$", "");
    }

    // ---------------------------------------------------------------- owner: create, list

    @Transactional
    public Created create(UUID staffId, String ip, CreateRequest r) {
        UUID tenant = tenantContext.current();
        ReportLibraryService.Def def = ReportLibraryService.REGISTRY.get(r.reportId());
        if (def == null) throw ApiException.notFound("Unknown report.");
        if (def.requires() != null && !ReportLibraryService.has(def.requires())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Not allowed", "Your role cannot open this report.");
        }
        String frequency = r.frequency();
        if (frequency == null || !FREQUENCIES.contains(frequency)) throw invalid("frequency must be daily, weekly or monthly.");
        LocalTime time;
        try {
            time = LocalTime.parse(r.time() == null ? "" : r.time());
        } catch (DateTimeParseException e) {
            throw invalid("time must be HH:mm (clinic time).");
        }
        Integer dow = "weekly".equals(frequency) ? r.dayOfWeek() : null;
        Integer dom = "monthly".equals(frequency) ? r.dayOfMonth() : null;
        if ("weekly".equals(frequency) && (dow == null || dow < 1 || dow > 7)) throw invalid("dayOfWeek must be 1 (Monday) to 7 (Sunday).");
        if ("monthly".equals(frequency) && (dom == null || dom < 1 || dom > 31)) throw invalid("dayOfMonth must be 1 to 31.");
        Map<String, Object> filters = filters(r.filters());
        if (r.recipients() == null || r.recipients().isEmpty() || r.recipients().size() > MAX_RECIPIENTS) {
            throw invalid("Add 1 to " + MAX_RECIPIENTS + " recipients.");
        }
        UUID id = UUID.randomUUID();
        List<Map<String, Object>> stored = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int staffCount = 0;
        for (Recipient p : r.recipients()) {
            if (p == null) throw notAllowed();
            if ("whatsapp".equals(p.channel()) && p.staffId() != null && p.email() == null) {
                if (staffRecipient(tenant, p.staffId(), def) == null) throw notAllowed();
                if (seen.add("s:" + p.staffId())) {
                    stored.add(Map.of("channel", "whatsapp", "staffId", p.staffId().toString()));
                    staffCount++;
                }
            } else if ("email".equals(p.channel()) && p.staffId() == null && p.email() != null && EMAIL.matcher(p.email().trim()).matches()) {
                String email = p.email().trim().toLowerCase();
                if (seen.add("e:" + email)) {
                    byte[] enc = cipher.encrypt(email.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(tenant, "report_schedules", "recipients", id));
                    stored.add(Map.of("channel", "email", "email", Base64.getEncoder().encodeToString(enc), "hint", hint(email)));
                }
            } else {
                throw notAllowed();
            }
        }
        Instant next = NextRun.after(frequency, time, dow, dom, clock.zone(tenant), clock.now());
        jdbc.update("INSERT INTO report_schedules (id, tenant_id, report_id, filters, frequency, local_time, dow, dom, recipients, next_run_at, created_by) "
                        + "VALUES (?,?,?,?::jsonb,?,?,?,?,?::jsonb,?,?)",
                id, tenant, def.id(), json.writeValueAsString(filters), frequency, java.sql.Time.valueOf(time), dow, dom, json.writeValueAsString(stored),
                Timestamp.from(next), staffId);
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("reportId", def.id());
        after.put("frequency", frequency);
        after.put("time", time.toString());
        if (dow != null) after.put("dayOfWeek", dow);
        if (dom != null) after.put("dayOfMonth", dom);
        after.put("filters", filters);
        after.put("staffRecipients", staffCount);
        after.put("emailRecipients", stored.size() - staffCount); // counts only: addresses stay encrypted
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "report_schedule.created", "report_schedule", id, null, after);
        return new Created(id, next);
    }

    @Transactional(readOnly = true)
    public List<Summary> list() {
        UUID tenant = tenantContext.current();
        return jdbc.query("SELECT s.id, s.report_id, s.frequency, s.local_time, s.dow, s.dom, jsonb_array_length(s.recipients) AS n, s.next_run_at, s.last_run_at, "
                + "(SELECT count(*) FROM report_deliveries d WHERE d.schedule_id = s.id AND d.run_at = s.last_run_at) AS deliveries, "
                + "(SELECT count(*) FROM report_deliveries d WHERE d.schedule_id = s.id AND d.run_at = s.last_run_at AND d.status = 'failed') AS failed, "
                + "(SELECT count(*) FROM report_deliveries d WHERE d.schedule_id = s.id AND d.run_at = s.last_run_at AND d.status = 'pending') AS pending "
                + "FROM report_schedules s WHERE s.tenant_id = ? ORDER BY s.created_at", (rs, i) -> {
            Timestamp last = rs.getTimestamp("last_run_at");
            int failed = rs.getInt("failed");
            LastRun lr = last == null ? null : new LastRun(last.toInstant(), failed > 0 ? "failed" : rs.getInt("pending") > 0 ? "pending" : "sent",
                    rs.getInt("deliveries"), failed);
            return new Summary(rs.getObject("id", UUID.class), rs.getString("report_id"), rs.getString("frequency"), rs.getTime("local_time").toLocalTime().toString(),
                    (Integer) rs.getObject("dow"), (Integer) rs.getObject("dom"), rs.getInt("n"), rs.getTimestamp("next_run_at").toInstant(), lr);
        }, tenant);
    }

    // ---------------------------------------------------------------- worker: run, email retries

    @Transactional(propagation = Propagation.MANDATORY)
    List<UUID> dueIds() {
        return jdbc.queryForList("SELECT id FROM report_schedules WHERE tenant_id = ? AND next_run_at <= ? ORDER BY next_run_at LIMIT 50", UUID.class,
                tenantContext.current(), Timestamp.from(clock.now()));
    }

    /** One run of one schedule: a file and a delivery per recipient, WhatsApp through the outbox, email left pending for the job. */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean runOne(UUID scheduleId) {
        UUID tenant = tenantContext.current();
        Instant now = clock.now();
        Map<String, Object> s = jdbc.queryForList("SELECT * FROM report_schedules WHERE id = ? AND next_run_at <= ? FOR UPDATE SKIP LOCKED", scheduleId, Timestamp.from(now))
                .stream().findFirst().orElse(null);
        if (s == null) return false;
        ZoneId zone = clock.zone(tenant);
        Instant runAt = ((Timestamp) s.get("next_run_at")).toInstant();
        String frequency = (String) s.get("frequency");
        Map<String, Object> filters = json.readValue(String.valueOf(s.get("filters")), new TypeReference<Map<String, Object>>() { });
        int days = filters.get("days") instanceof Number n ? n.intValue() : switch (frequency) { case "weekly" -> 7; case "monthly" -> 30; default -> 1; };
        LocalDate to = runAt.atZone(zone).toLocalDate();
        LocalDate from = to.minusDays(days - 1L);
        BigDecimal threshold = filters.get("threshold") == null ? null : new BigDecimal(String.valueOf(filters.get("threshold")));
        String reportId = (String) s.get("report_id");
        ReportLibraryService.Def def = ReportLibraryService.REGISTRY.get(reportId);
        UUID creator = (UUID) s.get("created_by");
        List<Map<String, Object>> recipients = json.readValue(String.valueOf(s.get("recipients")), new TypeReference<List<Map<String, Object>>>() { });
        // ADM-051-D5: nothing leaves on behalf of a creator who was suspended or removed; every delivery fails, which alerts the owner
        boolean creatorActive = jdbc.queryForObject("SELECT count(*) FROM staff WHERE tenant_id = ? AND id = ? AND status = 'active'", Integer.class, tenant, creator) > 0;
        int failed = 0;
        int rows = 0;
        for (Map<String, Object> p : recipients) {
            UUID delivery = UUID.randomUUID();
            String channel = (String) p.get("channel");
            if ("whatsapp".equals(channel)) {
                UUID staff = UUID.fromString((String) p.get("staffId"));
                StaffRecipient sr = def == null ? null : staffRecipient(tenant, staff, def);
                if (!creatorActive || sr == null || !notifications.sendable(NotificationPurpose.REPORT_READY, "en")) {
                    // no file is stored for a recipient who left, lost the permission or cannot be messaged: the row is the owner's alert
                    insertDelivery(delivery, tenant, scheduleId, runAt, channel, staff, null, "pdf", "", "failed", now);
                    failed++;
                } else {
                    ReportFrame f = library.scheduledFrame(tenant, staff, reportId, from, to, threshold, sr.grants().contains("staff:view"), sr.grants().contains("patients:view"));
                    rows = Math.max(rows, f.rows().size());
                    String token = OpaqueTokens.generate();
                    String key = store(tenant, delivery, ReportFiles.pdf(f), "pdf");
                    insertDelivery(delivery, tenant, scheduleId, runAt, channel, staff, null, "pdf", key, "pending", now); // sent once the provider is (D1)
                    jdbc.update("UPDATE report_deliveries SET token_hash = ? WHERE id = ?", OpaqueTokens.sha256Hex(token), delivery);
                    notifications.request(new NotificationRequest(NotificationPurpose.REPORT_READY, "report_delivery", delivery, null, sr.mobile(), "en",
                            List.of(downloadUrl(token)), null, null, null, "report-ready:" + delivery));
                }
            } else {
                byte[] email = Base64.getDecoder().decode((String) p.get("email"));
                String address = new String(cipher.decrypt(email, FieldCipher.Aad.of(tenant, "report_schedules", "recipients", scheduleId)), StandardCharsets.UTF_8);
                byte[] encAddress = cipher.encrypt(address.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(tenant, "report_deliveries", "recipient_email", delivery));
                if (!creatorActive) {
                    insertDelivery(delivery, tenant, scheduleId, runAt, channel, null, encAddress, "xlsx", "", "failed", now);
                    failed++;
                } else {
                    ReportFrame f = library.scheduledFrame(tenant, creator, reportId, from, to, threshold, grantsOf(tenant, creator).contains("staff:view"), false);
                    rows = Math.max(rows, f.rows().size());
                    String key = store(tenant, delivery, ReportFiles.xlsx(f), "xlsx");
                    insertDelivery(delivery, tenant, scheduleId, runAt, channel, null, encAddress, "xlsx", key, "pending", now);
                }
            }
            events.publish(tenant, DomainEventType.REPORTING_REPORT_DELIVERY_REQUESTED, delivery,
                    Map.of("scheduleId", scheduleId, "linkId", delivery, "channel", channel));
        }
        if (failed > 0) {
            jdbc.update("UPDATE report_deliveries SET alerted_at = ? WHERE schedule_id = ? AND run_at = ? AND status = 'failed'", Timestamp.from(now), scheduleId, Timestamp.from(runAt));
        }
        Instant next = NextRun.after(frequency, ((java.sql.Time) s.get("local_time")).toLocalTime(), (Integer) intOrNull(s.get("dow")), (Integer) intOrNull(s.get("dom")),
                zone, runAt.isAfter(now) ? runAt : now);
        jdbc.update("UPDATE report_schedules SET next_run_at = ?, last_run_at = ? WHERE id = ?", Timestamp.from(next), Timestamp.from(runAt), scheduleId);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("reportId", reportId);
        after.put("from", from.toString());
        after.put("to", to.toString());
        after.put("deliveries", recipients.size());
        after.put("failed", failed);
        if (!creatorActive) after.put("creatorInactive", true);
        after.put("rows", rows);
        after.put("nextRunAt", next.toString());
        audit.record(tenant, "system", null, "report scheduler", "system", null, "report_schedule.run", "report_schedule", scheduleId, null, after);
        return true;
    }

    /** A run that threw (the report could not be built): skip to the next slot so it does not retry every pass, and audit it. */
    @Transactional(propagation = Propagation.MANDATORY)
    void runFailed(UUID scheduleId) {
        Map<String, Object> s = jdbc.queryForList("SELECT * FROM report_schedules WHERE id = ? FOR UPDATE", scheduleId).stream().findFirst().orElse(null);
        if (s == null) return;
        Instant now = clock.now();
        Instant next = NextRun.after((String) s.get("frequency"), ((java.sql.Time) s.get("local_time")).toLocalTime(), (Integer) intOrNull(s.get("dow")),
                (Integer) intOrNull(s.get("dom")), clock.zone(tenantContext.current()), now);
        jdbc.update("UPDATE report_schedules SET next_run_at = ? WHERE id = ?", Timestamp.from(next), scheduleId);
        audit.record(tenantContext.current(), "system", null, "report scheduler", "system", null, "report_schedule.run_failed", "report_schedule", scheduleId, null,
                Map.of("nextRunAt", next.toString()));
    }

    /** Emails due now: each attempt mints a new link (the old one stops working) and books the next retry before the send. */
    @Transactional(propagation = Propagation.MANDATORY)
    List<EmailDue> claimEmails() {
        UUID tenant = tenantContext.current();
        Instant now = clock.now();
        List<EmailDue> out = new ArrayList<>();
        for (Map<String, Object> d : jdbc.queryForList("SELECT id, recipient_email, attempts FROM report_deliveries WHERE tenant_id = ? AND channel = 'email' "
                + "AND status = 'pending' AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT 50 FOR UPDATE SKIP LOCKED", tenant, Timestamp.from(now))) {
            UUID id = (UUID) d.get("id");
            int attempt = (Integer) d.get("attempts") + 1;
            String token = OpaqueTokens.generate();
            jdbc.update("UPDATE report_deliveries SET token_hash = ?, attempts = ?, next_attempt_at = ? WHERE id = ?",
                    OpaqueTokens.sha256Hex(token), attempt, Timestamp.from(now.plus(RETRY_STEP.multipliedBy(attempt))), id);
            String email = new String(cipher.decrypt((byte[]) d.get("recipient_email"), FieldCipher.Aad.of(tenant, "report_deliveries", "recipient_email", id)),
                    StandardCharsets.UTF_8);
            out.add(new EmailDue(id, email, downloadUrl(token)));
        }
        return out;
    }

    /** After the send: sent, or failed for good (and alerted, audited) once the 4th attempt fails. */
    @Transactional(propagation = Propagation.MANDATORY)
    void emailOutcome(UUID deliveryId, boolean sent) {
        if (sent) {
            jdbc.update("UPDATE report_deliveries SET status = 'sent', next_attempt_at = NULL WHERE id = ?", deliveryId);
            return;
        }
        Map<String, Object> d = jdbc.queryForMap("SELECT schedule_id, attempts FROM report_deliveries WHERE id = ?", deliveryId);
        int attempts = (Integer) d.get("attempts");
        if (attempts >= EMAIL_TRIES) {
            failedForGood(deliveryId, (UUID) d.get("schedule_id"), Map.of("deliveryId", deliveryId.toString(), "channel", "email", "attempts", attempts));
        }
    }

    /** ADM-051-D1: a WhatsApp delivery follows its message (the outbox owns the retries): sent once the provider took it, failed and alerted
     * like an email once the provider gave up. Rows whose link has expired are no longer checked. */
    @Transactional(propagation = Propagation.MANDATORY)
    void whatsAppOutcomes() {
        for (Map<String, Object> d : jdbc.queryForList("SELECT id, schedule_id FROM report_deliveries WHERE tenant_id = ? AND channel = 'whatsapp' AND status = 'pending' "
                + "AND expires_at > ? ORDER BY created_at LIMIT 200 FOR UPDATE SKIP LOCKED", tenantContext.current(), Timestamp.from(clock.now()))) {
            UUID id = (UUID) d.get("id");
            String state = notifications.sendState("report_delivery", id);
            if ("sent".equals(state)) {
                jdbc.update("UPDATE report_deliveries SET status = 'sent' WHERE id = ?", id);
            } else if ("failed".equals(state)) {
                failedForGood(id, (UUID) d.get("schedule_id"), Map.of("deliveryId", id.toString(), "channel", "whatsapp"));
            }
        }
    }

    private void failedForGood(UUID deliveryId, UUID scheduleId, Map<String, Object> after) {
        jdbc.update("UPDATE report_deliveries SET status = 'failed', next_attempt_at = NULL, alerted_at = ? WHERE id = ?", Timestamp.from(clock.now()), deliveryId);
        audit.record(tenantContext.current(), "system", null, "report scheduler", "system", null, "report_schedule.delivery_failed", "report_schedule",
                scheduleId, null, after);
    }

    String downloadUrl(String token) {
        return webBase + "/report-download/" + token;
    }

    // ---------------------------------------------------------------- the link (public, OTP to the recipient)

    /** The token names no clinic by itself: the definer function (V3970) returns the delivery's tenant and nothing else. */
    UUID linkTenant(String hash) {
        UUID t = jdbc.queryForObject("SELECT report_delivery_link_tenant(?)", UUID.class, hash);
        if (t == null) throw gone();
        return t;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LinkView view(String hash) {
        Map<String, Object> l = live(hash, false);
        return new LinkView(jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenantContext.current()),
                ((Timestamp) l.get("expires_at")).toInstant(), (Integer) l.get("max_downloads") - (Integer) l.get("downloads"), (String) l.get("format"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Otp issueOtp(String hash) {
        UUID tenant = tenantContext.current();
        Map<String, Object> l = live(hash, true);
        Instant now = clock.now();
        Timestamp last = (Timestamp) l.get("otp_expires_at");
        if (last != null && last.toInstant().minus(OTP_TTL).plus(OTP_GAP).isAfter(now)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "otp-too-soon", "Please wait", "A code was sent a moment ago.");
        }
        String phone = null;
        String email = null;
        if (l.get("recipient_staff_id") != null) {
            phone = jdbc.queryForList("SELECT mobile_phone::text FROM staff WHERE id = ? AND status = 'active'", String.class, l.get("recipient_staff_id"))
                    .stream().findFirst().orElse(null);
            if (phone == null || phone.isBlank()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "no-mobile", "No mobile number", "The recipient has no mobile number on file.");
            }
        } else {
            UUID id = (UUID) l.get("id");
            email = new String(cipher.decrypt((byte[]) l.get("recipient_email"), FieldCipher.Aad.of(tenant, "report_deliveries", "recipient_email", id)), StandardCharsets.UTF_8);
        }
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        UUID challenge = UUID.randomUUID();
        jdbc.update("UPDATE report_deliveries SET otp_hash = ?, otp_expires_at = ?, otp_attempts = 0, otp_challenge_id = ? WHERE token_hash = ?",
                OpaqueTokens.sha256Hex(challenge + ":" + code), Timestamp.from(now.plus(OTP_TTL)), challenge, hash);
        return new Otp(phone, email, code);
    }

    /** One download per OTP. A wrong code counts an attempt and is committed (outcome, not exception). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Download download(String hash, String otp, String ip) {
        UUID tenant = tenantContext.current();
        Map<String, Object> l = jdbc.queryForList("SELECT * FROM report_deliveries WHERE token_hash = ? FOR UPDATE", hash).stream().findFirst().orElse(null);
        Instant now = clock.now();
        if (l == null || !usable(l, now)) {
            return new Download(Outcome.EXPIRED, null, null);
        }
        UUID challenge = (UUID) l.get("otp_challenge_id");
        Timestamp otpExp = (Timestamp) l.get("otp_expires_at");
        boolean live = challenge != null && otpExp != null && otpExp.toInstant().isAfter(now) && (Integer) l.get("otp_attempts") < OTP_MAX_ATTEMPTS;
        if (!live || otp == null || !MessageDigest.isEqual(OpaqueTokens.sha256Hex(challenge + ":" + otp).getBytes(StandardCharsets.UTF_8),
                String.valueOf(l.get("otp_hash")).getBytes(StandardCharsets.UTF_8))) {
            if (live) {
                jdbc.update("UPDATE report_deliveries SET otp_attempts = otp_attempts + 1 WHERE token_hash = ?", hash);
            }
            return new Download(Outcome.OTP_INVALID, null, null);
        }
        jdbc.update("UPDATE report_deliveries SET downloads = downloads + 1, otp_hash = NULL, otp_challenge_id = NULL WHERE token_hash = ?", hash);
        UUID id = (UUID) l.get("id");
        byte[] enc = storage.get(ObjectStorage.Bucket.CLEAN, (String) l.get("object_key")).orElseThrow(ApiException::notFound);
        UUID staff = (UUID) l.get("recipient_staff_id");
        ActorDirectory.Actor a = staff == null ? null : actors.findActor(tenant, staff).orElse(null);
        audit.record(tenant, staff == null ? "system" : "staff", staff, a != null ? a.name() : staff == null ? "external report recipient" : "staff", a != null ? a.role() : staff == null ? "external" : "staff", // the audit hash needs a role
                ip, "report_delivery.downloaded", "report_schedule", (UUID) l.get("schedule_id"), null,
                Map.of("deliveryId", id.toString(), "download", (Integer) l.get("downloads") + 1, "otpChallengeId", challenge.toString()));
        return new Download(Outcome.OK, (String) l.get("format"), cipher.decrypt(enc, fileAad(tenant, id)));
    }

    // ---------------------------------------------------------------- helpers

    record StaffRecipient(String mobile, List<String> grants) {
    }

    /** An active staff member of this clinic with a mobile who holds reports:view and the report's own permission, else null. */
    private StaffRecipient staffRecipient(UUID tenant, UUID staffId, ReportLibraryService.Def def) {
        Map<String, Object> s = jdbc.queryForList("SELECT s.mobile_phone::text AS mobile, r.grants::text AS grants FROM staff s JOIN roles r ON r.id = s.role_id "
                + "WHERE s.tenant_id = ? AND s.id = ? AND s.status = 'active'", tenant, staffId).stream().findFirst().orElse(null);
        if (s == null || s.get("mobile") == null || ((String) s.get("mobile")).isBlank()) return null;
        List<String> grants = flatten((String) s.get("grants"));
        if (!grants.contains("reports:view") || (def.requires() != null && !grants.contains(def.requires()))) return null;
        return new StaffRecipient((String) s.get("mobile"), grants);
    }

    private List<String> grantsOf(UUID tenant, UUID staffId) {
        return jdbc.queryForList("SELECT r.grants::text FROM staff s JOIN roles r ON r.id = s.role_id WHERE s.tenant_id = ? AND s.id = ? AND s.status = 'active'", String.class, tenant, staffId)
                .stream().findFirst().map(this::flatten).orElse(List.of());
    }

    private List<String> flatten(String grantsJson) {
        return grantsJson == null ? List.of() : GrantsFlattener.flatten(json.readValue(grantsJson, new TypeReference<List<ModuleGrant>>() { }));
    }

    private String store(UUID tenant, UUID delivery, byte[] file, String format) {
        String key = "tenant/" + tenant + "/report-deliveries/" + delivery + "." + format + ".enc";
        storage.put(ObjectStorage.Bucket.CLEAN, key, cipher.encrypt(file, fileAad(tenant, delivery)));
        return key;
    }

    private void insertDelivery(UUID id, UUID tenant, UUID schedule, Instant runAt, String channel, UUID staff, byte[] email, String format, String key,
                                String status, Instant now) {
        jdbc.update("INSERT INTO report_deliveries (id, tenant_id, schedule_id, run_at, channel, recipient_staff_id, recipient_email, format, object_key, token_hash, "
                        + "expires_at, max_downloads, status, next_attempt_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, tenant, schedule, Timestamp.from(runAt), channel, staff, email, format, key, OpaqueTokens.sha256Hex(OpaqueTokens.generate()),
                Timestamp.from(now.plus(LINK_TTL)), MAX_DOWNLOADS, status, "pending".equals(status) && "email".equals(channel) ? Timestamp.from(now) : null);
    }

    private Map<String, Object> live(String hash, boolean lock) {
        Map<String, Object> l = jdbc.queryForList("SELECT * FROM report_deliveries WHERE token_hash = ?" + (lock ? " FOR UPDATE" : ""), hash).stream().findFirst().orElse(null);
        if (l == null || !usable(l, clock.now())) throw gone();
        return l;
    }

    private static boolean usable(Map<String, Object> l, Instant now) {
        return !"failed".equals(l.get("status")) && ((Timestamp) l.get("expires_at")).toInstant().isAfter(now)
                && (Integer) l.get("downloads") < (Integer) l.get("max_downloads");
    }

    private static Map<String, Object> filters(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (in == null) return out;
        for (Map.Entry<String, Object> e : in.entrySet()) {
            switch (e.getKey()) {
                case "days" -> {
                    if (!(e.getValue() instanceof Number n) || n.intValue() < 1 || n.intValue() > MAX_DAYS || n.doubleValue() != n.intValue()) {
                        throw invalid("filters.days must be 1 to " + MAX_DAYS + ".");
                    }
                    out.put("days", n.intValue());
                }
                case "threshold" -> {
                    BigDecimal t;
                    try {
                        t = new BigDecimal(String.valueOf(e.getValue()));
                    } catch (NumberFormatException x) {
                        throw invalid("filters.threshold must be a number.");
                    }
                    if (t.signum() < 0) throw invalid("filters.threshold must be 0 or more.");
                    out.put("threshold", t.toPlainString());
                }
                default -> throw invalid("Unknown filter " + e.getKey() + ": use days and threshold.");
            }
        }
        return out;
    }

    private static Object intOrNull(Object o) {
        return o == null ? null : ((Number) o).intValue();
    }

    /** a***@example.com: enough for the owner to tell addresses apart on screen. */
    static String hint(String email) {
        int at = email.indexOf('@');
        return email.charAt(0) + "***" + email.substring(at);
    }

    private static FieldCipher.Aad fileAad(UUID tenant, UUID delivery) {
        return FieldCipher.Aad.of(tenant, "report_deliveries", "file", delivery);
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private static ApiException notAllowed() {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "recipient-not-allowed", "Recipient not allowed",
                "Each recipient must be an active staff member of this clinic who can see this report (WhatsApp), or an email address.",
                Map.of("code", "RECIPIENT_NOT_ALLOWED"));
    }

    static ApiException gone() {
        return new ApiException(HttpStatus.GONE, "report-link-expired", "Link expired", "This report link has expired or was used three times. Ask the clinic for a new one.",
                Map.of("code", "report-link-expired"));
    }
}
