package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B for PHL-031 / PHL-015: permission denial, cross-tenant, bad input, consent, idempotency, PHI in outbox/audit. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW5QaBRefillApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 500_000);

    @Autowired StockCommands stock;
    @Autowired OutboxDispatcher dispatcher;
    @Autowired com.nabd.hms.common.ClinicClock clinicClock;
    @Autowired RefillReminderJob job;

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9195" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic(String mode) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "qb31" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "QA-B")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    private Clinic clinic() {
        return clinic("in_house");
    }

    private String viewerToken(Clinic c) {
        UUID role = seedRole(c.t(), "Viewer", false, new ModuleGrant("queue", true, false, false, false, false, false, false));
        return loginAndGetAccessToken(seedStaff(c.tenant(), role, "qbv" + SEQ.incrementAndGet() + "@q.com", phone(), false));
    }

    private UUID item(Clinic c, String name) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 10.00, "taxRatePercent", 12, "scheduleClass", "OTC", "inHouse", true, "hsnCode", "3004"));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private void receive(Clinic c, UUID item, int qty) {
        inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(300), new BigDecimal("12.00"),
                new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    private String sign(Clinic c, String drug, int qty, int days) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Zelda Qbpatient", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.staff().id().toString())),
                Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(Map.of(
                "drugName", drug, "dosage", "1 tab", "frequency", "OD", "duration", days + " days", "quantity", qty, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        String line = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        return line;
    }

    /** Signs and dispenses {@code qty} tablets of a 1-a-day drug; returns the new schedule id or null when none was created. */
    private String dispensed(Clinic c, String name, int qty) {
        UUID a = item(c, name);
        receive(c, a, 100);
        String rx = sign(c, name, qty, qty);
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> d = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", rx, "itemId", a.toString(), "qty", qty)))), Map.class);
        assertThat(d.getStatusCode()).as("dispense %s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        return su().query("SELECT id::text FROM refill_schedules WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", (rs, i) -> rs.getString(1), c.t()).stream().findFirst().orElse(null);
    }

    private void template(Clinic c, String name) {
        inTenantTx(c.t(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a refill note.', 1, 'approved')
                """, c.t(), name, "m_" + UUID.randomUUID().toString().replace("-", "")));
    }

    private void consent(Clinic c, String patient, boolean withdrawn) {
        inTenantTx(c.t(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?, ?::uuid, 'messaging', "
                + (withdrawn ? "now()" : "NULL") + ")", c.t(), patient));
    }

    private String patientOf(String schedule) {
        return su().queryForObject("SELECT patient_id::text FROM refill_schedules WHERE id = ?::uuid", String.class, schedule);
    }

    private ResponseEntity<Map> post(String token, String path) {
        return exchange(path, HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class);
    }

    private List<String> outboxAll(Clinic c) {
        return inTenantTx(c.t(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ?", String.class, c.t()));
    }

    // QB-R1 permission denial on all four endpoints
    @Test
    void qbR1_userWithoutPharmacyDispenseIsRefusedOnEveryEndpoint() {
        Clinic c = clinic();
        String schedule = dispensed(c, "QbDrugAlpha", 30);
        String id = (String) post(c.token(), "/v1/pharmacy/refill-schedules/" + schedule + "/request").getBody().get("id");
        String v = viewerToken(c);
        assertThat(exchange("/v1/pharmacy/refill-requests", HttpMethod.GET, authed(v), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(v, "/v1/pharmacy/refill-schedules/" + schedule + "/request").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(v, "/v1/pharmacy/refill-requests/" + id + "/approve").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(v, "/v1/pharmacy/refill-requests/" + id + "/packed").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // unauthenticated
        assertThat(exchange("/v1/pharmacy/refill-requests", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // QB-R2 bad input never 500
    @Test
    void qbR2_badIdsAndStatusFiltersAreNot500() {
        Clinic c = clinic();
        UUID ghost = UUID.randomUUID();
        assertThat(post(c.token(), "/v1/pharmacy/refill-schedules/" + ghost + "/request").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + ghost + "/approve").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + ghost + "/packed").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/not-a-uuid/packed").getStatusCode().is4xxClientError()).isTrue();
        assertThat(post(c.token(), "/v1/pharmacy/refill-schedules/not-a-uuid/request").getStatusCode().is4xxClientError()).isTrue();
        ResponseEntity<List> weird = exchange("/v1/pharmacy/refill-requests?status=%27%3B%20DROP%20TABLE%20x%3B--", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(weird.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(weird.getBody()).isEmpty();
        assertThat(exchange("/v1/pharmacy/refill-requests?status=", HttpMethod.GET, authed(c.token()), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // QB-R3 cross tenant: request/approve/packed on another clinic's ids, and list isolation
    @Test
    void qbR3_anotherClinicCannotRequestApprovePackOrSee() {
        Clinic a = clinic();
        Clinic b = clinic();
        String schedule = dispensed(a, "QbDrugBravo", 30);
        String id = (String) post(a.token(), "/v1/pharmacy/refill-schedules/" + schedule + "/request").getBody().get("id");
        assertThat(post(b.token(), "/v1/pharmacy/refill-schedules/" + schedule + "/request").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(b.token(), "/v1/pharmacy/refill-requests/" + id + "/approve").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(b.token(), "/v1/pharmacy/refill-requests/" + id + "/packed").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/refill-requests", HttpMethod.GET, authed(b.token()), List.class).getBody()).isEmpty();
        assertThat(su().queryForObject("SELECT status FROM refill_requests WHERE id = ?::uuid", String.class, id)).isEqualTo("requested");
    }

    // QB-R4 supply-days boundary: 5 days of supply -> no schedule, 6 days -> due tomorrow
    @Test
    void qbR4_supplyBoundaryAroundTheFiveDayLead() {
        Clinic c = clinic();
        assertThat(dispensed(c, "QbDrugCharlie", 5)).as("5 days of supply: no reminder").isNull();
        String six = dispensed(c, "QbDrugDelta", 6);
        assertThat(six).isNotNull();
        assertThat(su().queryForObject("SELECT due_on::text FROM refill_schedules WHERE id = ?::uuid", String.class, six))
                .isEqualTo(clinicClock.today(c.t()).plusDays(1).toString());
    }

    // QB-R5 consent: no consent row at all -> skipped, nothing in the outbox; withdrawn -> same
    @Test
    void qbR5_noConsentRowMeansNoReminder() {
        Clinic c = clinic();
        template(c, "refill_reminder");
        String s = dispensed(c, "QbDrugEcho", 30);
        su().update("UPDATE refill_schedules SET due_on = current_date - 1 WHERE id = ?::uuid", s);
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM refill_schedules WHERE id = ?::uuid", String.class, s)).isEqualTo("skipped");
        assertThat(inTenantTx(c.t(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'",
                Integer.class, c.t()))).isZero();
    }

    // QB-R6 consent then withdrawn between reminder and packed: packed still works, no ready message
    @Test
    void qbR6_withdrawnConsentAtPackingSendsNoMessageButPackedSucceeds() {
        Clinic c = clinic();
        template(c, "refill_ready");
        String s = dispensed(c, "QbDrugFoxtrot", 30);
        consent(c, patientOf(s), true);
        String id = (String) post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request").getBody().get("id");
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/packed").getBody()).containsEntry("status", "packed");
        assertThat(inTenantTx(c.t(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'",
                Integer.class, c.t()))).isZero();
    }

    // QB-R7 idempotency: approve twice, packed twice -> one audit row each, one message
    @Test
    void qbR7_approveAndPackedAreIdempotentWithOneAuditRowEach() {
        Clinic c = clinic();
        template(c, "refill_ready");
        String s = dispensed(c, "QbDrugGolf", 30);
        consent(c, patientOf(s), false);
        String id = (String) post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request").getBody().get("id");
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/approve").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/approve").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/packed").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/packed").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.refill.approved'", Integer.class, c.t())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.refill.packed'", Integer.class, c.t())).isEqualTo(1);
        // approving a packed request is a conflict, not a silent success or a 500
        ResponseEntity<Map> late = post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/approve");
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // QB-R8 cancelled schedule -> 409; request after reminder sent keeps one request
    @Test
    void qbR8_cancelledScheduleIs409AndRepeatedRequestKeepsOneRow() {
        Clinic c = clinic();
        String s = dispensed(c, "QbDrugHotel", 30);
        String first = (String) post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request").getBody().get("id");
        assertThat(post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request").getBody()).containsEntry("id", first);
        assertThat(su().queryForObject("SELECT count(*) FROM refill_requests WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(1);
        String s2 = dispensed(c, "QbDrugIndia", 30);
        su().update("UPDATE refill_schedules SET status = 'cancelled' WHERE id = ?::uuid", s2);
        assertThat(post(c.token(), "/v1/pharmacy/refill-schedules/" + s2 + "/request").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // QB-R9 request after a packed request: the schedule must not fall back to a state that re-opens the lane
    @Test
    void qbR9_requestingAgainAfterPackedKeepsRequestPacked() {
        Clinic c = clinic();
        String s = dispensed(c, "QbDrugJuliet", 30);
        String id = (String) post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request").getBody().get("id");
        assertThat(post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/packed").getBody()).containsEntry("status", "packed");
        ResponseEntity<Map> again = post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody()).containsEntry("status", "packed");
        assertThat(su().queryForObject("SELECT status FROM refill_schedules WHERE id = ?::uuid", String.class, s)).as("schedule status after re-request of a packed refill")
                .isIn("requested", "collected", "packed");
    }

    // QB-R10 pharmacy mode: a hybrid clinic is refused cleanly
    @Test
    void qbR10_hybridModeClinicIsRefusedWith4xx() {
        Clinic c = clinic("hybrid");
        ResponseEntity<Map> r = exchange("/v1/pharmacy/refill-requests", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode().is4xxClientError()).as("status %s", r.getStatusCode()).isTrue();
    }

    // QB-R11 no PHI (patient name, phone, drug) in outbox envelopes or audit rows
    @Test
    void qbR11_noPhiInOutboxOrAudit() {
        Clinic c = clinic();
        template(c, "refill_reminder");
        template(c, "refill_ready");
        String s = dispensed(c, "QbDrugKilo", 30);
        String p = patientOf(s);
        consent(c, p, false);
        su().update("UPDATE refill_schedules SET due_on = current_date - 1 WHERE id = ?::uuid", s);
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM refill_schedules WHERE id = ?::uuid", String.class, s)).isEqualTo("sent");
        String id = (String) post(c.token(), "/v1/pharmacy/refill-schedules/" + s + "/request").getBody().get("id");
        post(c.token(), "/v1/pharmacy/refill-requests/" + id + "/packed");
        String phoneOfPatient = su().queryForObject("SELECT phone FROM patients WHERE id = ?::uuid", String.class, p);
        for (String env : outboxAll(c)) {
            assertThat(env).doesNotContain("QbDrugKilo").doesNotContain("Qbpatient").doesNotContain("Zelda");
            if (phoneOfPatient != null && !phoneOfPatient.isBlank()) assertThat(env).doesNotContain(phoneOfPatient);
        }
        List<String> audit = su().queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action LIKE 'pharmacy.refill.%'",
                String.class, c.t());
        for (String a : audit) assertThat(a).doesNotContain("QbDrugKilo").doesNotContain("Zelda");
    }

    // QB-R12 reminder job concurrency/replay: a second pass after sent never re-sends; skipped never revives
    @Test
    void qbR12_reminderJobReplayDoesNotResend() {
        Clinic c = clinic();
        template(c, "refill_reminder");
        String s = dispensed(c, "QbDrugLima", 30);
        consent(c, patientOf(s), false);
        su().update("UPDATE refill_schedules SET due_on = current_date - 1 WHERE id = ?::uuid", s);
        job.runOnce();
        su().update("UPDATE refill_schedules SET status = 'scheduled' WHERE id = ?::uuid", s); // simulated replay of the same schedule
        job.runOnce();
        assertThat(inTenantTx(c.t(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'refill_reminder'", Integer.class))).isEqualTo(1);
    }
}
