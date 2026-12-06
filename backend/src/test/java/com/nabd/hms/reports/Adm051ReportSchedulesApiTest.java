package com.nabd.hms.reports;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADM-051: scheduled report delivery. Create/list (idempotent, recipient rules, RLS), the daily 21:30 WhatsApp PDF link end to end
 * (OTP, download, audit), the accountant's masked Excel by email link, a restricted recipient's own-scope copy, and the email that
 * fails 4 times (first try + 3 retries) and alerts the owner. Events carry ids only.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
// The background ReportScheduleJob (60 s) would race the test's own runOnce(sender) in a long multi-class run and send or count first.
@org.springframework.test.context.TestPropertySource(properties = "app.report-schedules.interval-ms=86400000")
class Adm051ReportSchedulesApiTest extends ApiTestBase {

    @Autowired ReportScheduleJob job;
    @Autowired NotificationService notifications;
    @Autowired TenantScope tenantScope;
    @Autowired ClinicClock clock;

    private static final EmailSender NO_EMAIL = (to, subject, body) -> { };

    record Clinic(SeededTenant t, SeededStaff owner, String token, String ownerPhone) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9195" + (10000000 + (int) (Math.random() * 89999999));
    }

    /** An IST clinic, an owner with a mobile, the report_ready template and one paid visit for "Rollup Pat". */
    private Clinic clinic() {
        SeededTenant t = seedTenant();
        su().update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        clock.evict(t.id());
        String mobile = phone();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "a51-" + UUID.randomUUID() + "@a.com", mobile, false);
        String token = loginAndGetAccessToken(owner);
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'report_ready', ?, 'en', 'UTILITY', 'Nabd', 'Your scheduled report is ready: {{1}}', 1, 'approved')", t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Rollup Pat", "phone", phone(), "dob", "1971-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", owner.id().toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", s)), Map.class);
        }
        String invoice = (String) exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(token, Map.of("lineItems", List.of(Map.of(
                "override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X", "category", "Service", "quantity", 1, "unitPrice", 500, "taxRatePercent", 0)))), Map.class).getBody().get("id");
        exchange("/v1/billing/invoices/" + invoice + "/payments", HttpMethod.POST, authedJsonBody(token, Map.of("method", "cash", "amount", 500)), Map.class);
        return new Clinic(t, owner, token, mobile);
    }

    private ResponseEntity<Map> create(String token, String key, Map<String, Object> body) {
        return exchange("/v1/reports/schedules", HttpMethod.POST, authedJsonBodyWithHeader(token, "Idempotency-Key", key, body), Map.class);
    }

    private static Map<String, Object> daily(List<Map<String, Object>> recipients) {
        return Map.of("reportId", "takings", "filters", Map.of("days", 1), "frequency", "daily", "time", "21:30", "recipients", recipients);
    }

    private List<Map<String, Object>> list(String token) {
        return exchange("/v1/reports/schedules", HttpMethod.GET, authed(token), List.class).getBody();
    }

    /** Makes the schedule due now (as if 21:30 had passed). */
    private void due(UUID tenant, String scheduleId) {
        su().update("UPDATE report_schedules SET next_run_at = now() - interval '1 minute' WHERE id = ?::uuid", scheduleId);
    }

    private ResponseEntity<byte[]> download(String token, String code) {
        assertThat(http.exchange(url("/v1/public/report-links/" + token + "/otp"), HttpMethod.POST, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        String hash = OpaqueTokens.sha256Hex(token);
        UUID challenge = su().queryForObject("SELECT otp_challenge_id FROM report_deliveries WHERE token_hash = ?", UUID.class, hash);
        su().update("UPDATE report_deliveries SET otp_hash = ? WHERE token_hash = ?", OpaqueTokens.sha256Hex(challenge + ":" + code), hash);
        return http.exchange(url("/v1/public/report-links/" + token + "/download"), HttpMethod.POST, jsonBody(Map.of("otp", code)), byte[].class);
    }

    private String whatsAppToken(UUID tenant, UUID staff, String expectPhone) {
        UUID req = inTenantTx(tenant, () -> jdbc.queryForObject("SELECT n.id FROM notification_requests n JOIN report_deliveries d ON d.id = n.subject_id "
                + "WHERE n.purpose = 'report_ready' AND d.recipient_staff_id = ?", UUID.class, staff));
        var claim = notifications.claim(req);
        assertThat(claim.recipient().phoneE164()).isEqualTo(expectPhone);
        assertThat(claim.params()).hasSize(1); // the link only: no report data in the message
        String url = claim.params().get(0);
        assertThat(url).contains("/report-download/");
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private static String sheet(byte[] xlsx) throws Exception {
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                if (e.getName().equals("xl/worksheets/sheet1.xml")) return new String(z.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("no sheet");
    }

    @Test
    void createIsIdempotentListsAndRefusesRecipientsOutsideTheClinic() {
        Clinic c = clinic();
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = daily(List.of(Map.of("staffId", c.owner().id().toString(), "channel", "whatsapp")));
        ResponseEntity<Map> r = create(c.token(), key, body);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("scheduleId");
        Instant next = Instant.parse((String) r.getBody().get("nextRunAt"));
        assertThat(next.atZone(ZoneId.of("Asia/Kolkata")).toLocalTime()).isEqualTo(LocalTime.of(21, 30)); // clinic-local, not UTC
        assertThat(create(c.token(), key, body).getBody()).containsEntry("scheduleId", id); // replay
        HttpEntity<String> keyless = authedJsonBody(c.token(), body);
        HttpHeaders noKey = new HttpHeaders();
        noKey.putAll(keyless.getHeaders());
        noKey.remove("Idempotency-Key");
        ResponseEntity<Map> none = exchange("/v1/reports/schedules", HttpMethod.POST, new HttpEntity<>(keyless.getBody(), noKey), Map.class);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(none.getBody()).containsEntry("code", "IDEMPOTENCY_KEY_REQUIRED");

        Clinic other = clinic();
        ResponseEntity<Map> foreign = create(c.token(), UUID.randomUUID().toString(), daily(List.of(Map.of("staffId", other.owner().id().toString(), "channel", "whatsapp"))));
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(foreign.getBody()).containsEntry("code", "RECIPIENT_NOT_ALLOWED");
        assertThat(create(c.token(), UUID.randomUUID().toString(), daily(List.of(Map.of("email", "acc@books.example", "staffId", c.owner().id().toString(), "channel", "email"))))
                .getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // a staff member without reports:view cannot be a recipient
        UUID noReports = seedRole(c.t().id(), "Front", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff front = seedStaff(c.t(), noReports, "front-" + UUID.randomUUID() + "@a.com", phone(), false);
        assertThat(create(c.token(), UUID.randomUUID().toString(), daily(List.of(Map.of("staffId", front.id().toString(), "channel", "whatsapp"))))
                .getBody()).containsEntry("code", "RECIPIENT_NOT_ALLOWED");
        assertThat(create(c.token(), UUID.randomUUID().toString(), Map.of("reportId", "takings", "frequency", "monthly", "time", "08:00",
                "recipients", List.of(Map.of("email", "a@b.co", "channel", "email")))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // no dayOfMonth

        List<Map<String, Object>> mine = list(c.token());
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0)).containsEntry("scheduleId", id).containsEntry("reportId", "takings");
        assertThat(mine.get(0).get("lastRun")).isNull();
        // the other clinic sees none of it, through the API or under RLS
        assertThat(list(other.token())).isEmpty();
        assertThat(inTenantTx(other.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM report_schedules", Integer.class))).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM report_schedules WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
        // the creation is audited without any address
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'report_schedule.created' AND entity_id = ?::uuid",
                Integer.class, c.t().id(), id)).isEqualTo(1);
    }

    @Test
    void daily2130WhatsAppPdfArrivesAsASecureLinkAndTheRunIsAudited() { // AC1, the e2e schedule -> WhatsApp link
        Clinic c = clinic();
        String id = (String) create(c.token(), UUID.randomUUID().toString(), daily(List.of(Map.of("staffId", c.owner().id().toString(), "channel", "whatsapp"))))
                .getBody().get("scheduleId");
        due(c.t().id(), id);
        job.runOnce(NO_EMAIL);
        String token = whatsAppToken(c.t().id(), c.owner().id(), c.ownerPhone());

        Map view = http.exchange(url("/v1/public/report-links/" + token), HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getBody();
        assertThat(view).containsEntry("format", "pdf").containsEntry("downloadsLeft", 3);
        assertThat(http.exchange(url("/v1/public/report-links/" + token + "/download"), HttpMethod.POST, jsonBody(Map.of("otp", "000000")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED); // no code asked for yet
        ResponseEntity<byte[]> pdf = download(token, "123456");
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(pdf.getBody(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        assertThat(new String(pdf.getBody(), StandardCharsets.ISO_8859_1)).doesNotContain("Patient names are masked"); // the owner may read names

        // audited: the run (system) and the download (the recipient)
        assertThat(su().queryForList("SELECT action FROM audit_log WHERE tenant_id = ? AND entity_id = ?::uuid ORDER BY id", String.class, c.t().id(), id))
                .contains("report_schedule.created", "report_schedule.run", "report_delivery.downloaded");
        // ADM-051-D1: the delivery is sent once the provider sent the WhatsApp, not when it was queued
        UUID req = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT n.id FROM notification_requests n JOIN report_deliveries d ON d.id = n.subject_id "
                + "WHERE n.purpose = 'report_ready' AND d.recipient_staff_id = ?", UUID.class, c.owner().id()));
        tenantScope.run(c.t().id(), () -> notifications.deliver(req));
        su().update("UPDATE whatsapp_messages SET status = 'sent' WHERE id = (SELECT message_id FROM notification_requests WHERE id = ?)", req);
        job.runOnce(NO_EMAIL);
        Map<String, Object> last = (Map<String, Object>) list(c.token()).get(0).get("lastRun");
        assertThat(last).containsEntry("status", "sent").containsEntry("failedDeliveries", 0).containsEntry("deliveries", 1);
        Instant next = Instant.parse((String) list(c.token()).get(0).get("nextRunAt"));
        assertThat(next).isAfter(Instant.now());
        assertThat(next.atZone(ZoneId.of("Asia/Kolkata")).toLocalTime()).isEqualTo(LocalTime.of(21, 30));

        // the event names ids and the channel only (no PHI)
        List<String> payloads = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'reporting.report_delivery.requested.v1'",
                String.class, c.t().id());
        assertThat(payloads).hasSize(1);
        assertThat(payloads.get(0)).contains(id).contains("whatsapp").doesNotContain("Rollup").doesNotContain(c.ownerPhone());
        // a running schedule does not run twice in one slot
        job.runOnce(NO_EMAIL);
        assertThat(su().queryForObject("SELECT count(*) FROM report_deliveries WHERE schedule_id = ?::uuid", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void accountantGetsMaskedExcelAsALinkAndARestrictedStaffCopyIsTheirOwnScope() throws Exception { // AC2, AC3
        Clinic c = clinic();
        UUID frontRole = seedRole(c.t().id(), "Desk", false, new ModuleGrant("reports", true, false, false, false, false, false, false));
        String deskPhone = phone();
        SeededStaff desk = seedStaff(c.t(), frontRole, "desk-" + UUID.randomUUID() + "@a.com", deskPhone, false);
        String id = (String) create(c.token(), UUID.randomUUID().toString(), daily(List.of(
                Map.of("email", "Accounts@Books.example", "channel", "email"),
                Map.of("staffId", desk.id().toString(), "channel", "whatsapp")))).getBody().get("scheduleId");
        assertThat(su().queryForObject("SELECT recipients::text FROM report_schedules WHERE id = ?::uuid", String.class, id)).doesNotContain("accounts@books.example");
        due(c.t().id(), id);
        List<String[]> sent = new ArrayList<>();
        job.runOnce((to, subject, body) -> sent.add(new String[]{to, subject, body}));

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)[0]).isEqualTo("accounts@books.example");
        assertThat(sent.get(0)[2]).contains("/report-download/").doesNotContain("Rollup"); // a link, not the report
        String emailToken = sent.get(0)[2].substring(sent.get(0)[2].lastIndexOf('/') + 1).trim();
        ResponseEntity<byte[]> xlsx = download(emailToken, "654321");
        assertThat(xlsx.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(xlsx.getHeaders().getContentType().toString()).contains("spreadsheetml");
        String sheet = sheet(xlsx.getBody());
        assertThat(sheet).contains("R*** P***").doesNotContain("Rollup Pat"); // names masked for an external recipient

        // the desk member (reports:view only) gets their own scope: names masked in their PDF too
        String deskToken = whatsAppToken(c.t().id(), desk.id(), deskPhone);
        ResponseEntity<byte[]> pdf = download(deskToken, "111111");
        assertThat(new String(pdf.getBody(), StandardCharsets.ISO_8859_1)).contains("Patient names are masked");
        assertThat(su().queryForObject("SELECT status FROM report_deliveries WHERE schedule_id = ?::uuid AND channel = 'email'", String.class, id)).isEqualTo("sent");
    }

    @Test
    void anEmailFailingFourTimesIsFailedAndAlertsTheOwnerAfterTheThirdRetry() { // AC4
        Clinic c = clinic();
        String id = (String) create(c.token(), UUID.randomUUID().toString(), daily(List.of(Map.of("email", "acc@books.example", "channel", "email"))))
                .getBody().get("scheduleId");
        due(c.t().id(), id);
        EmailSender down = (to, subject, body) -> {
            throw new IllegalStateException("provider down");
        };
        for (int attempt = 1; attempt <= 4; attempt++) {
            job.runOnce(down);
            Map<String, Object> d = su().queryForMap("SELECT status, attempts, alerted_at FROM report_deliveries WHERE schedule_id = ?::uuid", id);
            assertThat(d.get("attempts")).isEqualTo(attempt);
            if (attempt < 4) {
                assertThat(d.get("status")).isEqualTo("pending");
                assertThat(d.get("alerted_at")).isNull();
                Map<String, Object> last = (Map<String, Object>) list(c.token()).get(0).get("lastRun");
                assertThat(last).containsEntry("status", "pending").containsEntry("failedDeliveries", 0);
                su().update("UPDATE report_deliveries SET next_attempt_at = now() - interval '1 second' WHERE schedule_id = ?::uuid", id); // the retry is due
            } else {
                assertThat(d.get("status")).isEqualTo("failed");
                assertThat(d.get("alerted_at")).isNotNull();
            }
        }
        Map<String, Object> last = (Map<String, Object>) list(c.token()).get(0).get("lastRun");
        assertThat(last).containsEntry("status", "failed").containsEntry("failedDeliveries", 1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'report_schedule.delivery_failed' AND entity_id = ?::uuid",
                Integer.class, c.t().id(), id)).isEqualTo(1);
        job.runOnce(down); // no fifth try
        assertThat(su().queryForObject("SELECT attempts FROM report_deliveries WHERE schedule_id = ?::uuid", Integer.class, id)).isEqualTo(4);
    }
}
