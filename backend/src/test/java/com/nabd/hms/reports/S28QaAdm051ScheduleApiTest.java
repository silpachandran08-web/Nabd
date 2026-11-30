package com.nabd.hms.reports;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sprint 28 QA of ADM-051 (scheduled report delivery), written independently of the engineer's tests. The job's clock is a
 * MutableClock set only around job passes; API calls run on the real clock. Patient "Quorra Zephyrine" is the PHI marker: it must
 * never appear in a message, an event, an email body or a masked file. Logs are scanned for emails/phones by LogPhiCaptureExtension.
 */
@Import(S28QaAdm051ScheduleApiTest.FrozenClock.class)
@SuppressWarnings({"unchecked", "rawtypes"})
class S28QaAdm051ScheduleApiTest extends ApiTestBase {

    @TestConfiguration
    static class FrozenClock {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    @Autowired MutableClock clock;
    @Autowired ClinicClock clinicClock;
    @Autowired ReportScheduleJob job;
    @Autowired ReportScheduleService service;
    @Autowired NotificationService notifications;
    @Autowired TenantScope tenantScope;

    private static final String FIRST = "Quorra";
    private static final String LAST = "Zephyrine";
    private static final EmailSender NO_EMAIL = (to, subject, body) -> { };

    record Clinic(SeededTenant t, SeededStaff owner, String token, String ownerPhone, String patientPhone) {
    }

    @BeforeEach
    @AfterEach
    void realClock() {
        clock.reset();
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9196" + (10000000 + (int) (Math.random() * 89999999));
    }

    /** A clinic in the zone, an owner with a mobile, the report_ready template (when asked) and one paid visit of the named patient. */
    private Clinic clinic(String zone, String patientName, boolean template) {
        SeededTenant t = seedTenant();
        su().update("UPDATE tenants SET timezone = ? WHERE id = ?", zone, t.id());
        clinicClock.evict(t.id());
        String mobile = phone();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "q51-" + UUID.randomUUID() + "@a.com", mobile, false);
        String token = loginAndGetAccessToken(owner);
        if (template) {
            inTenantTx(t.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                    + "VALUES (?, 'report_ready', ?, 'en', 'UTILITY', 'Nabd', 'Your scheduled report is ready: {{1}}', 1, 'approved')", t.id(), "q_" + UUID.randomUUID().toString().replace("-", "")));
        }
        String pPhone = phone();
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", patientName, "phone", pPhone, "dob", "1980-02-02", "gender", "female")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", owner.id().toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", s)), Map.class);
        }
        String invoice = (String) exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(token, Map.of("lineItems", List.of(Map.of(
                "override", Map.of("reasonCode", "other"), "chargeCode", "Q", "chargeName", "Q", "category", "Service", "quantity", 1, "unitPrice", 700, "taxRatePercent", 0)))), Map.class).getBody().get("id");
        exchange("/v1/billing/invoices/" + invoice + "/payments", HttpMethod.POST, authedJsonBody(token, Map.of("method", "cash", "amount", 700)), Map.class);
        return new Clinic(t, owner, token, mobile, pPhone);
    }

    private Clinic clinic() {
        return clinic("Asia/Kolkata", FIRST + " " + LAST, true);
    }

    private ResponseEntity<Map> create(String token, String key, Map<String, Object> body) {
        return exchange("/v1/reports/schedules", HttpMethod.POST, authedJsonBodyWithHeader(token, "Idempotency-Key", key, body), Map.class);
    }

    private ResponseEntity<Map> create(String token, Map<String, Object> body) {
        return create(token, UUID.randomUUID().toString(), body);
    }

    private static Map<String, Object> daily(String reportId, List<Map<String, Object>> recipients) {
        return Map.of("reportId", reportId, "filters", Map.of("days", 2), "frequency", "daily", "time", "21:30", "recipients", recipients);
    }

    private static Map<String, Object> wa(SeededStaff s) {
        return Map.of("staffId", s.id().toString(), "channel", "whatsapp");
    }

    private static Map<String, Object> mail(String email) {
        return Map.of("email", email, "channel", "email");
    }

    private String scheduleOf(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("scheduleId");
    }

    private List<Map<String, Object>> list(String token) {
        return exchange("/v1/reports/schedules", HttpMethod.GET, authed(token), List.class).getBody();
    }

    private Map<String, Object> lastRun(String token, String scheduleId) {
        return (Map<String, Object>) list(token).stream().filter(m -> scheduleId.equals(m.get("scheduleId"))).findFirst().orElseThrow().get("lastRun");
    }

    private void due(String scheduleId) {
        su().update("UPDATE report_schedules SET next_run_at = now() - interval '1 minute' WHERE id = ?::uuid", scheduleId);
    }

    private int deliveries(String scheduleId) {
        return su().queryForObject("SELECT count(*) FROM report_deliveries WHERE schedule_id = ?::uuid", Integer.class, scheduleId);
    }

    private UUID requestOf(UUID tenant, UUID staff, String scheduleId) {
        return inTenantTx(tenant, () -> jdbc.queryForObject("SELECT n.id FROM notification_requests n JOIN report_deliveries d ON d.id = n.subject_id "
                + "WHERE n.purpose = 'report_ready' AND d.recipient_staff_id = ? AND d.schedule_id = ?::uuid", UUID.class, staff, scheduleId));
    }

    /** The WhatsApp request: exactly one param (the link), sent to the staff mobile; returns the link token. */
    private String whatsAppToken(Clinic c, SeededStaff staff, String phone, String scheduleId) {
        var claim = notifications.claim(requestOf(c.t().id(), staff.id(), scheduleId));
        assertThat(claim.recipient().phoneE164()).isEqualTo(phone);
        assertThat(claim.params()).hasSize(1);
        String url = claim.params().get(0);
        assertThat(url).contains("/report-download/").doesNotContain(FIRST).doesNotContain(LAST).doesNotContain(c.patientPhone());
        return url.substring(url.lastIndexOf('/') + 1).trim();
    }

    private ResponseEntity<Map> postPublic(String path, Object body) {
        return http.exchange(url(path), HttpMethod.POST, body == null ? new HttpEntity<>(new HttpHeaders()) : jsonBody(body), Map.class);
    }

    private ResponseEntity<Map> view(String token) {
        return http.exchange(url("/v1/public/report-links/" + token), HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class);
    }

    /** Asks for a code (as the recipient would), pins its value, downloads. */
    private ResponseEntity<byte[]> download(String token, String code) {
        // the clock is frozen: stand in for the 30-second resend gap having passed
        su().update("UPDATE report_deliveries SET otp_expires_at = NULL WHERE token_hash = ?", OpaqueTokens.sha256Hex(token));
        assertThat(postPublic("/v1/public/report-links/" + token + "/otp", null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String hash = OpaqueTokens.sha256Hex(token);
        UUID challenge = su().queryForObject("SELECT otp_challenge_id FROM report_deliveries WHERE token_hash = ?", UUID.class, hash);
        su().update("UPDATE report_deliveries SET otp_hash = ? WHERE token_hash = ?", OpaqueTokens.sha256Hex(challenge + ":" + code), hash);
        return http.exchange(url("/v1/public/report-links/" + token + "/download"), HttpMethod.POST, jsonBody(Map.of("otp", code)), byte[].class);
    }

    /** Every XML part of the workbook (sheets, shared strings, doc props): "every cell", not one column. */
    private static String allXlsxText(byte[] xlsx) throws Exception {
        StringBuilder b = new StringBuilder();
        int parts = 0;
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                b.append(new String(z.readAllBytes(), StandardCharsets.UTF_8));
                parts++;
            }
        }
        assertThat(parts).as("xlsx is a zip").isPositive();
        return b.toString();
    }

    private static Map<String, Object> problem(ResponseEntity<Map> r) {
        Map<String, Object> m = new HashMap<>();
        m.put("status", r.getStatusCode().value());
        for (String k : List.of("code", "title", "detail", "type")) m.put(k, r.getBody() == null ? null : r.getBody().get(k));
        return m;
    }

    // ------------------------------------------------------------------------------------------------ AC1

    /** AC1: 21:30 clinic time in IST is 16:00Z and in KSA 18:30Z; nothing at 21:29:59, one WhatsApp link at 21:30, audited, next = +1 day. */
    @Test
    void ac1_daily2130FiresAtTheClinicLocalInstantInKolkataAndRiyadh() {
        for (String[] z : new String[][]{{"Asia/Kolkata", "16:00"}, {"Asia/Riyadh", "18:30"}}) {
            Clinic c = clinic(z[0], FIRST + " " + LAST, true);
            String id = scheduleOf(create(c.token(), daily("leakage", List.of(wa(c.owner())))));
            Instant n = Instant.parse((String) list(c.token()).get(0).get("nextRunAt"));
            assertThat(n.atZone(ZoneId.of(z[0])).toLocalTime()).as(z[0]).isEqualTo(LocalTime.of(21, 30));
            assertThat(n.atZone(ZoneOffset.UTC).toLocalTime()).as(z[0] + " in UTC").isEqualTo(LocalTime.parse(z[1]));
            assertThat(n).isAfter(Instant.now()).isBefore(Instant.now().plus(Duration.ofDays(1)));

            clock.set(n.minusSeconds(1));
            job.runOnce(NO_EMAIL);
            assertThat(deliveries(id)).as("not before 21:30 local").isZero();
            clock.set(n);
            job.runOnce(NO_EMAIL);
            clock.reset();
            assertThat(deliveries(id)).as("at 21:30 local").isEqualTo(1);
            assertThat(su().queryForObject("SELECT format FROM report_deliveries WHERE schedule_id = ?::uuid", String.class, id)).isEqualTo("pdf");
            assertThat(su().queryForObject("SELECT next_run_at FROM report_schedules WHERE id = ?::uuid", java.sql.Timestamp.class, id).toInstant())
                    .isEqualTo(n.plus(Duration.ofDays(1)));
            Map<String, Object> run = su().queryForMap("SELECT actor_type, after::text AS after FROM audit_log WHERE tenant_id = ? AND action = 'report_schedule.run' AND entity_id = ?::uuid",
                    c.t().id(), id);
            assertThat((String) run.get("after")).contains("leakage").doesNotContain(FIRST).doesNotContain(LAST);
            whatsAppToken(c, c.owner(), c.ownerPhone(), id);
        }
    }

    /** AC1: the link needs a fresh OTP, is bound to one clinic, and expires (7 days / 3 downloads); bad/expired links look like unknown ones. */
    @Test
    void ac1_theLinkNeedsAnOtpIsSingleTenantAndExpiresRevealingNothing() {
        Clinic c = clinic();
        Clinic other = clinic();
        String id = scheduleOf(create(c.token(), daily("takings", List.of(wa(c.owner())))));
        due(id);
        job.runOnce(NO_EMAIL);
        String token = whatsAppToken(c, c.owner(), c.ownerPhone(), id);

        // single-tenant: the delivery is invisible from another clinic under RLS
        assertThat(inTenantTx(other.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM report_deliveries WHERE token_hash = ?", Integer.class,
                OpaqueTokens.sha256Hex(token)))).isZero();

        ResponseEntity<Map> v = view(token);
        assertThat(v.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(v.getBody().keySet()).containsExactlyInAnyOrder("clinicName", "expiresAt", "downloadsLeft", "format"); // no report data, no recipient
        // no OTP asked yet, a guessed code, and a code on another clinic's token all fail
        assertThat(postPublic("/v1/public/report-links/" + token + "/download", Map.of("otp", "123456")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postPublic("/v1/public/report-links/" + token + "/otp", null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(postPublic("/v1/public/report-links/" + token + "/download", Map.of("otp", "000000")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postPublic("/v1/public/report-links/" + token + "/download", Map.of("otp", "12ab")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<byte[]> pdf = download(token, "246810");
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(pdf.getBody(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        assertThat(pdf.getHeaders().getCacheControl()).contains("no-store");
        // the same code does not open it twice (one download per OTP)
        assertThat(postPublic("/v1/public/report-links/" + token + "/download", Map.of("otp", "246810")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String unknown = OpaqueTokens.generate();
        Map<String, Object> unknownView = problem(view(unknown));
        assertThat(unknownView.get("status")).isEqualTo(410);
        // expired by time: every endpoint answers exactly like an unknown token
        clock.set(Instant.now().plus(Duration.ofDays(7)).plusSeconds(120));
        assertThat(problem(view(token))).isEqualTo(unknownView);
        assertThat(problem(postPublic("/v1/public/report-links/" + token + "/otp", null))).isEqualTo(problem(postPublic("/v1/public/report-links/" + unknown + "/otp", null)));
        assertThat(problem(postPublic("/v1/public/report-links/" + token + "/download", Map.of("otp", "246810"))))
                .isEqualTo(problem(postPublic("/v1/public/report-links/" + unknown + "/download", Map.of("otp", "246810"))));
        clock.reset();
        // exhausted by downloads (3): also indistinguishable from unknown
        download(token, "135791");
        download(token, "975311");
        assertThat(problem(view(token))).isEqualTo(unknownView);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'report_delivery.downloaded' AND entity_id = ?::uuid",
                Integer.class, c.t().id(), id)).isEqualTo(3);
    }

    // ------------------------------------------------------------------------------------------------ AC2

    /** AC2: the accountant's email is a link only; the Excel behind it has names masked in every part of the workbook; address encrypted. */
    @Test
    void ac2_accountantGetsALinkAndEveryCellOfTheExcelIsMasked() throws Exception {
        Clinic c = clinic();
        List<String> ids = new ArrayList<>();
        for (String report : List.of("takings", "patient-sources")) { // two reports with a patient column
            ids.add(scheduleOf(create(c.token(), daily(report, List.of(mail("  Ledger.Keeper@Books.example "))))));
        }
        String stored = su().queryForObject("SELECT recipients::text FROM report_schedules WHERE id = ?::uuid", String.class, ids.get(0));
        assertThat(stored.toLowerCase()).doesNotContain("ledger.keeper").doesNotContain("ledger.keeper@books.example");
        assertThat(su().queryForObject("SELECT count(*) FROM report_schedules WHERE recipients::text ILIKE '%ledger.keeper%'", Integer.class)).isZero();

        long before = su().queryForObject("SELECT coalesce(max(id), 0) FROM outbox_events", Long.class);
        ids.forEach(this::due);
        List<String[]> sent = new ArrayList<>();
        job.runOnce((to, subject, body) -> sent.add(new String[]{to, subject, body}));
        List<String[]> mine = sent.stream().filter(s -> s[0].equals("ledger.keeper@books.example")).toList();
        assertThat(mine).hasSize(2);
        for (String[] m : mine) {
            assertThat(m[1] + m[2]).contains("/report-download/").doesNotContain(FIRST).doesNotContain(LAST).doesNotContain(c.patientPhone())
                    .doesNotContain("Takings").doesNotContain("Daily money");
            String token = m[2].substring(m[2].lastIndexOf('/') + 1).trim();
            ResponseEntity<byte[]> xlsx = download(token, "424242");
            assertThat(xlsx.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(xlsx.getHeaders().getContentType().toString()).contains("spreadsheetml");
            String all = allXlsxText(xlsx.getBody());
            assertThat(all).contains("Q*** Z***");
            assertThat(all).doesNotContain(FIRST).doesNotContain(LAST).doesNotContain("uorra").doesNotContain("ephyrine")
                    .doesNotContain(c.patientPhone()).doesNotContain(c.patientPhone().substring(3));
        }
        // no PHI or address in any event of this run
        for (String p : su().queryForList("SELECT payload::text FROM outbox_events WHERE id > ? AND tenant_id = ?", String.class, before, c.t().id())) {
            assertThat(p).doesNotContain(FIRST).doesNotContain(LAST).doesNotContain("ledger").doesNotContain(c.patientPhone()).doesNotContain(c.ownerPhone());
        }
        List<String> evs = su().queryForList("SELECT payload::text FROM outbox_events WHERE id > ? AND tenant_id = ? AND event_type = 'reporting.report_delivery.requested.v1'",
                String.class, before, c.t().id());
        assertThat(evs).hasSize(2).allSatisfy(p -> assertThat(p).contains("\"channel\"").contains("email").contains("linkId"));
        // the delivery keeps the address encrypted too
        assertThat(su().queryForList("SELECT encode(recipient_email, 'escape') FROM report_deliveries WHERE schedule_id = ?::uuid", String.class, ids.get(0)))
                .allSatisfy(e -> assertThat(e.toLowerCase()).doesNotContain("ledger"));
    }

    /** AC2: an external address can only be an email link to an Excel; it cannot be sent a WhatsApp/PDF or be named as staff. */
    @Test
    void ac2_externalAddressCannotAskForAnUnmaskedPdf() {
        Clinic c = clinic();
        for (Map<String, Object> bad : List.of(Map.<String, Object>of("email", "a@b.example", "channel", "whatsapp"),
                Map.<String, Object>of("email", "a@b.example", "staffId", c.owner().id().toString(), "channel", "email"),
                Map.<String, Object>of("email", "a@b.example", "channel", "pdf"))) {
            ResponseEntity<Map> r = create(c.token(), daily("takings", List.of(bad)));
            assertThat(r.getStatusCode()).as(bad.toString()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(r.getBody()).containsEntry("code", "RECIPIENT_NOT_ALLOWED");
        }
    }

    // ------------------------------------------------------------------------------------------------ AC3

    /** AC3: a branch manager's copy holds their clinic's rows only; recipients from another clinic or without the report permission are 422. */
    @Test
    void ac3_branchManagerCopyIsTheirBranchOnlyAndOutsidersAreRejected() {
        Clinic a = clinic();
        Clinic b = clinic("Asia/Kolkata", "Velasquez Onboard", true);
        UUID mgrRole = seedRole(a.t().id(), "Branch manager", false, new ModuleGrant("reports", true, false, false, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false), new ModuleGrant("billing", true, false, false, false, false, false, false));
        String mgrPhone = phone();
        SeededStaff mgr = seedStaff(a.t(), mgrRole, "mgr-" + UUID.randomUUID() + "@a.com", mgrPhone, false);
        String id = scheduleOf(create(a.token(), daily("takings", List.of(wa(mgr)))));
        due(id);
        job.runOnce(NO_EMAIL);
        String pdf = new String(download(whatsAppToken(a, mgr, mgrPhone, id), "112233").getBody(), StandardCharsets.ISO_8859_1);
        assertThat(pdf).contains(FIRST).doesNotContain("Velasquez");

        // another clinic's owner, a staff member without reports:view, one without the report's own permission, a suspended one
        UUID noReports = seedRole(a.t().id(), "Front", false, new ModuleGrant("patients", true, true, false, false, false, false, false));
        SeededStaff front = seedStaff(a.t(), noReports, "front-" + UUID.randomUUID() + "@a.com", phone(), false);
        UUID reportsOnly = seedRole(a.t().id(), "Reports only", false, new ModuleGrant("reports", true, false, false, false, false, false, false));
        SeededStaff ro = seedStaff(a.t(), reportsOnly, "ro-" + UUID.randomUUID() + "@a.com", phone(), false);
        SeededStaff gone = seedStaff(a.t(), mgrRole, "gone-" + UUID.randomUUID() + "@a.com", phone(), false);
        su().update("UPDATE staff SET status = 'suspended' WHERE id = ?", gone.id());
        for (Object[] bad : new Object[][]{{"takings", b.owner()}, {"takings", front}, {"package-liability", ro}, {"takings", gone}}) {
            ResponseEntity<Map> r = create(a.token(), daily((String) bad[0], List.of(wa((SeededStaff) bad[1]))));
            assertThat(r.getStatusCode()).as(bad[0] + "").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(r.getBody()).containsEntry("code", "RECIPIENT_NOT_ALLOWED");
        }
        ResponseEntity<Map> unknownStaff = create(a.token(), daily("takings", List.of(Map.of("staffId", UUID.randomUUID().toString(), "channel", "whatsapp"))));
        assertThat(unknownStaff.getBody()).containsEntry("code", "RECIPIENT_NOT_ALLOWED");

        // a recipient who loses the permission after the schedule was made gets no file: the delivery fails and alerts
        su().update("UPDATE staff SET role_id = ? WHERE id = ?", noReports, mgr.id());
        due(id);
        job.runOnce(NO_EMAIL);
        assertThat(lastRun(a.token(), id)).containsEntry("status", "failed").containsEntry("failedDeliveries", 1);
    }

    // ------------------------------------------------------------------------------------------------ AC4

    /** AC4: first try + 3 retries on the 5/10/15-minute ladder; no alert before the 3rd retry fails, alert + audit after it, no 5th try. */
    @Test
    void ac4_emailFailsThenAlertsOwnerAfterTheThirdRetryOnly() {
        Clinic c = clinic();
        String id = scheduleOf(create(c.token(), daily("takings", List.of(mail("acc-" + UUID.randomUUID() + "@books.example")))));
        due(id);
        int[] tries = {0};
        EmailSender down = (to, subject, body) -> {
            tries[0]++;
            throw new IllegalStateException("provider down for " + to);
        };
        Instant t0 = Instant.now();
        clock.set(t0);
        job.runOnce(down);
        int[] ladder = {5, 10, 15};
        Instant at = t0;
        for (int retry = 1; retry <= 3; retry++) {
            Map<String, Object> d = su().queryForMap("SELECT status, attempts, alerted_at FROM report_deliveries WHERE schedule_id = ?::uuid", id);
            assertThat(d).containsEntry("status", "pending").containsEntry("attempts", retry);
            assertThat(d.get("alerted_at")).as("no alert before the 3rd retry").isNull();
            assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE action = 'report_schedule.delivery_failed' AND entity_id = ?::uuid", Integer.class, id)).isZero();
            clock.set(at.plus(Duration.ofMinutes(ladder[retry - 1])).minusSeconds(1));
            job.runOnce(down);
            assertThat(su().queryForObject("SELECT attempts FROM report_deliveries WHERE schedule_id = ?::uuid", Integer.class, id)).as("not yet due").isEqualTo(retry);
            at = at.plus(Duration.ofMinutes(ladder[retry - 1]));
            clock.set(at);
            job.runOnce(down);
        }
        Map<String, Object> d = su().queryForMap("SELECT status, attempts, alerted_at FROM report_deliveries WHERE schedule_id = ?::uuid", id);
        assertThat(d).containsEntry("status", "failed").containsEntry("attempts", 4);
        assertThat(d.get("alerted_at")).isNotNull();
        clock.set(at.plus(Duration.ofHours(2)));
        job.runOnce(down);
        clock.reset();
        assertThat(su().queryForObject("SELECT attempts FROM report_deliveries WHERE schedule_id = ?::uuid", Integer.class, id)).as("no 5th try").isEqualTo(4);
        assertThat(lastRun(c.token(), id)).containsEntry("status", "failed").containsEntry("failedDeliveries", 1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE action = 'report_schedule.delivery_failed' AND entity_id = ?::uuid", Integer.class, id)).isEqualTo(1);
    }

    /** AC4 for WhatsApp: a recipient who cannot be messaged (no approved template) fails at once and alerts. */
    @Test
    void ac4_whatsAppThatCannotBeSentAlertsTheOwner() {
        Clinic c = clinic("Asia/Kolkata", FIRST + " " + LAST, false);
        String id = scheduleOf(create(c.token(), daily("takings", List.of(wa(c.owner())))));
        due(id);
        job.runOnce(NO_EMAIL);
        assertThat(lastRun(c.token(), id)).containsEntry("status", "failed").containsEntry("failedDeliveries", 1);
        assertThat(su().queryForObject("SELECT alerted_at FROM report_deliveries WHERE schedule_id = ?::uuid", java.sql.Timestamp.class, id)).isNotNull();
    }

    /** AC4 / spec "Failed deliveries retry 3 times then alert the owner": a WhatsApp send that the provider finally fails must reach the owner. */
    @org.junit.jupiter.api.Disabled("ADM-051-D1 open: WhatsApp delivery marked 'sent' when only queued; provider failure never alerts the owner")
    @Test
    void ac4_whatsAppProviderFailureAlertsTheOwner() {
        Clinic c = clinic();
        String id = scheduleOf(create(c.token(), daily("takings", List.of(wa(c.owner())))));
        due(id);
        job.runOnce(NO_EMAIL);
        UUID req = requestOf(c.t().id(), c.owner().id(), id);
        tenantScope.run(c.t().id(), () -> notifications.deliver(req));
        UUID message = su().queryForObject("SELECT message_id FROM notification_requests WHERE id = ?", UUID.class, req);
        assertThat(message).as("the WhatsApp was queued").isNotNull();
        su().update("UPDATE whatsapp_messages SET status = 'failed' WHERE id = ?", message); // the provider gave up
        job.runOnce(NO_EMAIL);
        assertThat(lastRun(c.token(), id)).containsEntry("status", "failed").containsEntry("failedDeliveries", 1);
    }

    // ------------------------------------------------------------------------------------------------ permissions, idempotency, tenancy

    @Test
    void permissions_postNeedsExportGetNeedsViewAndPostIsIdempotent() {
        Clinic c = clinic();
        UUID viewOnly = seedRole(c.t().id(), "Viewer", false, new ModuleGrant("reports", true, false, false, false, false, false, false));
        UUID none = seedRole(c.t().id(), "Desk", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.t(), viewOnly, "v-" + UUID.randomUUID() + "@a.com", phone(), false));
        String desk = loginAndGetAccessToken(seedStaff(c.t(), none, "d-" + UUID.randomUUID() + "@a.com", phone(), false));
        Map<String, Object> body = daily("takings", List.of(wa(c.owner())));
        assertThat(create(viewer, body).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(create(desk, body).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/reports/schedules", HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/reports/schedules", HttpMethod.GET, authed(viewer), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/reports/schedules", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String key = UUID.randomUUID().toString();
        String id = scheduleOf(create(c.token(), key, body));
        ResponseEntity<Map> again = create(c.token(), key, body);
        assertThat(again.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(again.getBody()).containsEntry("scheduleId", id);
        assertThat(create(c.token(), key, daily("leakage", List.of(wa(c.owner())))).getStatusCode().is5xxServerError()).isFalse();
        assertThat(su().queryForObject("SELECT count(*) FROM report_schedules WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE action = 'report_schedule.created' AND tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(list(viewer)).extracting(m -> m.get("scheduleId")).containsExactly(id);
    }

    @Test
    void crossTenant_anotherClinicCannotListRunOrReadDeliveries() {
        Clinic a = clinic();
        Clinic b = clinic();
        String id = scheduleOf(create(a.token(), daily("takings", List.of(wa(a.owner())))));
        due(id);
        assertThat(list(b.token())).isEmpty();
        // B's worker context cannot see, claim or run A's schedule
        assertThat(tenantScope.run(b.t().id(), service::dueIds)).doesNotContain(UUID.fromString(id));
        assertThat(tenantScope.run(b.t().id(), () -> service.runOne(UUID.fromString(id)))).isFalse();
        assertThat(deliveries(id)).isZero();
        job.runOnce(NO_EMAIL);
        assertThat(deliveries(id)).isEqualTo(1);
        assertThat(inTenantTx(b.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM report_deliveries WHERE schedule_id = ?::uuid", Integer.class, id))).isZero();
        assertThat(inTenantTx(b.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM report_schedules WHERE id = ?::uuid", Integer.class, id))).isZero();
        // B cannot write a schedule into A either (RLS WITH CHECK)
        Integer forced = null;
        try {
            forced = inTenantTx(b.t().id(), () -> jdbc.update("UPDATE report_schedules SET next_run_at = now() WHERE id = ?::uuid", id));
        } catch (RuntimeException expected) {
            forced = 0;
        }
        assertThat(forced).isZero();
    }

    /** A's link with B's staff session attached: must be the same 401/410 as an anonymous caller, never a 500. */
    @org.junit.jupiter.api.Disabled("ADM-051-D2 open: public report link + another clinic's Bearer -> 500 TenantMismatchException (ReportLinkController:58/65/82)")
    @Test
    void crossTenant_foreignStaffSessionOnPublicLinkIsNot500() {
        Clinic a = clinic();
        Clinic b = clinic();
        String id = scheduleOf(create(a.token(), daily("takings", List.of(wa(a.owner())))));
        due(id);
        job.runOnce(NO_EMAIL);
        String token = whatsAppToken(a, a.owner(), a.ownerPhone(), id);
        assertThat(exchange("/v1/public/report-links/" + token + "/download", HttpMethod.POST, authedJsonBody(b.token(), Map.of("otp", "123456")), Map.class)
                .getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.GONE);
        assertThat(exchange("/v1/public/report-links/" + token, HttpMethod.GET, authed(b.token()), Map.class).getStatusCode().is5xxServerError()).isFalse();
    }

    // ------------------------------------------------------------------------------------------------ next run

    @Test
    void nextRun_edgeCases() {
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        ZoneId ksa = ZoneId.of("Asia/Riyadh");
        LocalTime t = LocalTime.of(21, 30);
        Instant morning = Instant.parse("2026-11-30T04:00:00Z");
        assertThat(NextRun.after("daily", t, null, null, ist, morning)).isEqualTo(Instant.parse("2026-11-30T16:00:00Z"));
        assertThat(NextRun.after("daily", t, null, null, ksa, morning)).isEqualTo(Instant.parse("2026-11-30T18:30:00Z"));
        // created after today's time -> tomorrow; exactly at the time -> tomorrow (no double run)
        assertThat(NextRun.after("daily", t, null, null, ist, Instant.parse("2026-11-30T16:00:01Z"))).isEqualTo(Instant.parse("2026-12-01T16:00:00Z"));
        assertThat(NextRun.after("daily", t, null, null, ist, Instant.parse("2026-11-30T16:00:00Z"))).isEqualTo(Instant.parse("2026-12-01T16:00:00Z"));
        // late evening UTC is already tomorrow in IST
        assertThat(NextRun.after("daily", LocalTime.of(0, 15), null, null, ist, Instant.parse("2026-11-30T18:40:00Z"))).isEqualTo(Instant.parse("2026-11-30T18:45:00Z"));
        // weekly: Monday from a Wednesday; same day when the time has not passed
        assertThat(NextRun.after("weekly", t, 1, null, ist, Instant.parse("2026-12-02T04:00:00Z"))).isEqualTo(Instant.parse("2026-12-07T16:00:00Z"));
        assertThat(NextRun.after("weekly", t, 3, null, ist, Instant.parse("2026-12-02T04:00:00Z"))).isEqualTo(Instant.parse("2026-12-02T16:00:00Z"));
        assertThat(NextRun.after("weekly", t, 7, null, ksa, Instant.parse("2026-12-06T18:30:00Z"))).isEqualTo(Instant.parse("2026-12-13T18:30:00Z"));
        // monthly 31: Feb (28, leap 29), Apr 30, then back to 31; monthly 3rd ("tax summary on the 3rd")
        assertThat(NextRun.after("monthly", t, null, 31, ist, Instant.parse("2027-02-01T00:00:00Z"))).isEqualTo(Instant.parse("2027-02-28T16:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, ist, Instant.parse("2028-02-01T00:00:00Z"))).isEqualTo(Instant.parse("2028-02-29T16:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, ist, Instant.parse("2027-01-31T16:00:00Z"))).isEqualTo(Instant.parse("2027-02-28T16:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, ksa, Instant.parse("2027-04-02T00:00:00Z"))).isEqualTo(Instant.parse("2027-04-30T18:30:00Z"));
        assertThat(NextRun.after("monthly", t, null, 31, ksa, Instant.parse("2027-04-30T18:30:00Z"))).isEqualTo(Instant.parse("2027-05-31T18:30:00Z"));
        assertThat(NextRun.after("monthly", t, null, 30, ist, Instant.parse("2027-02-28T16:00:00Z"))).isEqualTo(Instant.parse("2027-03-30T16:00:00Z"));
        assertThat(NextRun.after("monthly", t, null, 3, ist, Instant.parse("2026-12-04T00:00:00Z"))).isEqualTo(Instant.parse("2027-01-03T16:00:00Z"));
    }

    /** After downtime the missed runs collapse into one run; the next run is the next future slot. */
    @Test
    void nextRun_missedRunsAfterDowntimeRunOnceNotN() {
        Clinic c = clinic();
        String id = scheduleOf(create(c.token(), daily("takings", List.of(wa(c.owner())))));
        su().update("UPDATE report_schedules SET next_run_at = now() - interval '3 days 2 hours' WHERE id = ?::uuid", id);
        job.runOnce(NO_EMAIL);
        job.runOnce(NO_EMAIL);
        assertThat(deliveries(id)).isEqualTo(1);
        Instant next = su().queryForObject("SELECT next_run_at FROM report_schedules WHERE id = ?::uuid", java.sql.Timestamp.class, id).toInstant();
        assertThat(next).isAfter(Instant.now()).isBefore(Instant.now().plus(Duration.ofDays(1)).plusSeconds(60));
        assertThat(next.atZone(ZoneId.of("Asia/Kolkata")).toLocalTime()).isEqualTo(LocalTime.of(21, 30));
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE action = 'report_schedule.run' AND entity_id = ?::uuid", Integer.class, id)).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------------ validation

    @Test
    void validation_badInputIs4xxNever500() {
        Clinic c = clinic();
        List<Map<String, Object>> one = List.of(wa(c.owner()));
        List<Map<String, Object>> eleven = new ArrayList<>();
        for (int i = 0; i < 11; i++) eleven.add(mail("a" + i + "@b.example"));
        Map<String, Object>[] bad = new Map[]{
                Map.of("reportId", "takings", "frequency", "daily", "time", "25:00", "recipients", one),
                Map.of("reportId", "takings", "frequency", "daily", "time", "9.30pm", "recipients", one),
                Map.of("reportId", "takings", "frequency", "daily", "recipients", one),
                Map.of("reportId", "takings", "frequency", "hourly", "time", "21:30", "recipients", one),
                Map.of("reportId", "takings", "time", "21:30", "recipients", one),
                Map.of("reportId", "takings", "frequency", "weekly", "time", "21:30", "dayOfWeek", 8, "recipients", one),
                Map.of("reportId", "takings", "frequency", "weekly", "time", "21:30", "dayOfWeek", "Mon", "recipients", one),
                Map.of("reportId", "takings", "frequency", "monthly", "time", "21:30", "dayOfMonth", 32, "recipients", one),
                Map.of("reportId", "takings", "frequency", "monthly", "time", "21:30", "dayOfMonth", 0, "recipients", one),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", eleven),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", List.of()),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30"),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", List.of(mail("not-an-email"))),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", List.of(mail("a@b"))),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", List.of(Map.of("staffId", "not-a-uuid", "channel", "whatsapp"))),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", "everyone"),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "filters", Map.of("days", "x"), "recipients", one),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "filters", Map.of("days", 1000), "recipients", one),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "filters", Map.of("threshold", "abc"), "recipients", one),
                Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "filters", Map.of("branch", "x"), "recipients", one),
                Map.of("reportId", "no-such-report", "frequency", "daily", "time", "21:30", "recipients", one),
                Map.of("frequency", "daily", "time", "21:30", "recipients", one),
                Map.of(),
        };
        for (Map<String, Object> b : bad) {
            ResponseEntity<Map> r = create(c.token(), b);
            assertThat(r.getStatusCode().is4xxClientError()).as(b + " -> " + r.getStatusCode()).isTrue();
        }
        assertThat(create(c.token(), Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", eleven)).getStatusCode().value()).isIn(400, 422);
        assertThat(create(c.token(), Map.of("reportId", "takings", "frequency", "daily", "time", "21:30", "recipients", List.of(mail("not-an-email")))).getStatusCode().value())
                .isIn(400, 422);
        ResponseEntity<Map> raw = exchange("/v1/reports/schedules", HttpMethod.POST,
                authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(), "{not json"), Map.class);
        assertThat(raw.getStatusCode().is4xxClientError()).isTrue();
        assertThat(su().queryForObject("SELECT count(*) FROM report_schedules WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
    }

    // ------------------------------------------------------------------------------------------------ PHI

    /** Spec NFR: no PHI in the WhatsApp body, the event or the audit; the WhatsApp request names the link only. */
    @Test
    void phi_whatsAppEventAndAuditCarryIdsOnly() {
        Clinic c = clinic();
        long before = su().queryForObject("SELECT coalesce(max(id), 0) FROM outbox_events", Long.class);
        String id = scheduleOf(create(c.token(), daily("takings", List.of(wa(c.owner())))));
        due(id);
        job.runOnce(NO_EMAIL);
        String token = whatsAppToken(c, c.owner(), c.ownerPhone(), id);
        for (String p : su().queryForList("SELECT payload::text FROM outbox_events WHERE id > ? AND tenant_id = ?", String.class, before, c.t().id())) {
            assertThat(p).doesNotContain(FIRST).doesNotContain(LAST).doesNotContain(c.patientPhone()).doesNotContain(c.ownerPhone()).doesNotContain(token);
        }
        Map<String, Object> ev = su().queryForMap("SELECT payload::text AS p FROM outbox_events WHERE id > ? AND tenant_id = ? AND event_type = 'reporting.report_delivery.requested.v1'",
                before, c.t().id());
        Map<String, Object> payload = objectMapper.readValue((String) ev.get("p"), Map.class);
        assertThat(payload.keySet()).isSubsetOf("tenantId", "scheduleId", "linkId", "channel", "version");
        assertThat(payload).containsEntry("scheduleId", id).containsEntry("channel", "whatsapp");
        for (String a : su().queryForList("SELECT coalesce(after::text, '') FROM audit_log WHERE tenant_id = ? AND entity_id = ?::uuid", String.class, c.t().id(), id)) {
            assertThat(a).doesNotContain(FIRST).doesNotContain(LAST).doesNotContain(c.ownerPhone()).doesNotContain(token);
        }
    }

    /** A schedule keeps emailing the creator's view of the report to an external address after the creator is suspended. */
    @Test
    @org.junit.jupiter.api.Disabled("ADM-051-D5 open: suspended creator's schedule keeps emailing external copies (grantsOf ignores staff status)")
    void security_suspendedCreatorStopsExternalDeliveries() {
        Clinic c = clinic();
        SeededStaff co = c.owner();
        String id = scheduleOf(create(c.token(), daily("takings", List.of(mail("ext-" + UUID.randomUUID() + "@books.example")))));
        su().update("UPDATE staff SET status = 'suspended' WHERE id = ?", co.id());
        due(id);
        List<String> sent = new ArrayList<>();
        job.runOnce((to, subject, body) -> {
            if (to.startsWith("ext-")) sent.add(to);
        });
        assertThat(sent).as("no report leaves the clinic on behalf of a suspended creator").isEmpty();
    }
}
