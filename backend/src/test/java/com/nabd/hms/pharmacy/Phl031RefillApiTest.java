package com.nabd.hms.pharmacy;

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

/** PHL-031: refill reminders, refill requests, the restricted-class approval gate and the packed message. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl031RefillApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;
    @Autowired
    private com.nabd.hms.common.ClinicClock clinicClock;
    @Autowired
    private RefillReminderJob job;
    @Autowired
    private RefillTapListener tap;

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

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p31" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-031 test")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    private UUID item(Clinic c, String name) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 10.00, "taxRatePercent", 12, "scheduleClass", "OTC",
                "inHouse", true, "hsnCode", "3004"));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private void receive(Clinic c, UUID item, int qty) {
        inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(300),
                new BigDecimal("12.00"), new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    /** A signed Rx for one drug: qty tablets, "1 tab BD x days"; refills are set on the draft line (the class rules that allow them are CLN-024's). Returns the line id. */
    private String sign(Clinic c, String drug, int qty, int days, int refills) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Balance Patient", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(Map.of(
                "drugName", drug, "dosage", "1 tab", "frequency", "OD", "duration", days + " days", "quantity", qty, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        String line = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // a signed line is immutable and sign() only takes refills the drug class allows (CLN-024), so set them past the guard on this one connection
        su().execute((java.sql.Connection con) -> {
            try (java.sql.Statement st = con.createStatement()) {
                st.execute("SET session_replication_role = replica");
                st.executeUpdate("UPDATE prescription_items SET refills_allowed = " + refills + " WHERE id = '" + line + "'::uuid");
                st.execute("SET session_replication_role = DEFAULT");
            }
            return null;
        });
        for (int i = 0; i < 5; i++) dispatcher.poll(); // clinical.rx.signed.v1 -> the worklist entry, which reads the refills just set
        return line;
    }

    private String entryId(Clinic c) {
        return su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
    }

    private ResponseEntity<Map> claim(Clinic c, String entry) {
        return exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class);
    }

    private ResponseEntity<Map> dispense(Clinic c, String entry, String rxItem, UUID item, int qty) {
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", qty)))), Map.class);
    }

    private Map<String, Object> worklistEntry(Clinic c, String entry) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/worklist?status=new,in_progress,partially_dispensed,dispensed,expired", HttpMethod.GET, authed(c.token()), Map.class);
        return ((List<Map<String, Object>>) r.getBody().get("items")).stream().filter(e -> entry.equals(e.get("id"))).findFirst().orElseThrow();
    }

    private static String type(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    // ---------------- helpers ----------------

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

    /** One signed-and-dispensed prescription of 30 tablets at 1 a day; returns the refill schedule id. */
    private String dispensed30(Clinic c, String name) {
        UUID a = item(c, name);
        receive(c, a, 100);
        String rx = sign(c, name, 30, 30, 0);
        String entry = entryId(c);
        assertThat(claim(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dispense(c, entry, rx, a, 30).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return su().queryForObject("SELECT id::text FROM refill_schedules WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
    }

    private String patientOf(String schedule) {
        return su().queryForObject("SELECT patient_id::text FROM refill_schedules WHERE id = ?::uuid", String.class, schedule);
    }

    private ResponseEntity<Map> post(Clinic c, String path) {
        return exchange(path, HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class);
    }

    private List<String> outbox(Clinic c, String like) {
        return inTenantTx(c.t(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1' "
                + "AND envelope::text LIKE ?", String.class, c.t(), like));
    }

    // ---------------- AC1: due date = dispense date + days of supply - 5 ----------------

    @Test
    void ac1_thirtyTabletsAtOneADayScheduleTheReminderTwentyFiveDaysOut() {
        Clinic c = clinic();
        String schedule = dispensed30(c, "Refill alpha");
        Map<String, Object> row = su().queryForMap("SELECT due_on, self_serve, status FROM refill_schedules WHERE id = ?::uuid", schedule);
        assertThat(row.get("due_on").toString()).isEqualTo(clinicClock.today(c.t()).plusDays(25).toString());
        assertThat(row).containsEntry("self_serve", true).containsEntry("status", "scheduled");
    }

    // ---------------- reminder job: wording by class, opt-out, no drug name ----------------

    @Test
    void reminderIsSentOnceInTheRightWordingAndNeverNamesTheDrug() {
        Clinic c = clinic();
        template(c, "refill_reminder");
        template(c, "refill_visit_reminder");
        String selfServe = dispensed30(c, "Refill bravo");
        consent(c, patientOf(selfServe), false);
        su().update("UPDATE refill_schedules SET due_on = current_date - 1 WHERE id = ?::uuid", selfServe);
        String restricted = dispensed30(c, "Refill charlie");
        consent(c, patientOf(restricted), false);
        su().update("UPDATE refill_schedules SET due_on = current_date - 1, self_serve = false WHERE id = ?::uuid", restricted);

        assertThat(job.runOnce()).isEqualTo(2);
        assertThat(job.runOnce()).as("each schedule is reminded once").isZero();
        assertThat(outbox(c, "%refill_reminder%")).hasSize(1);
        assertThat(outbox(c, "%refill_visit_reminder%")).hasSize(1);
        assertThat(outbox(c, "%Refill bravo%")).isEmpty();
        assertThat(outbox(c, "%Balance Patient%")).isEmpty();
        assertThat(su().queryForObject("SELECT count(*) FROM refill_schedules WHERE tenant_id = ? AND status = 'sent'", Integer.class, c.t())).isEqualTo(2);
        List<String> due = inTenantTx(c.t(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'pharmacy.refill.due.v1'",
                String.class, c.t()));
        assertThat(due).hasSize(2);
    }

    @Test
    void anOptedOutPatientIsNotRemindedAndTheSkipIsRecorded() {
        Clinic c = clinic();
        template(c, "refill_reminder");
        String schedule = dispensed30(c, "Refill delta");
        consent(c, patientOf(schedule), true);
        su().update("UPDATE refill_schedules SET due_on = current_date - 1 WHERE id = ?::uuid", schedule);
        assertThat(job.runOnce()).isZero();
        assertThat(su().queryForObject("SELECT status FROM refill_schedules WHERE id = ?::uuid", String.class, schedule)).isEqualTo("skipped");
        assertThat(outbox(c, "%refill_reminder%")).isEmpty();
    }

    // ---------------- AC2 + AC4: request lane, approval gate for restricted classes, packed message ----------------

    @Test
    void aSelfServeRequestAppearsInTheLaneAndPackingSendsReadyForPickupOnce() {
        Clinic c = clinic();
        template(c, "refill_ready");
        String schedule = dispensed30(c, "Refill echo");
        consent(c, patientOf(schedule), false);
        ResponseEntity<Map> req = post(c, "/v1/pharmacy/refill-schedules/" + schedule + "/request");
        assertThat(req.getStatusCode()).isEqualTo(HttpStatus.OK);
        String id = (String) req.getBody().get("id");
        assertThat(post(c, "/v1/pharmacy/refill-schedules/" + schedule + "/request").getBody()).containsEntry("id", id);
        ResponseEntity<List> lane = exchange("/v1/pharmacy/refill-requests?status=requested", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(lane.getBody()).hasSize(1);

        assertThat(post(c, "/v1/pharmacy/refill-requests/" + id + "/packed").getBody()).containsEntry("status", "packed");
        assertThat(post(c, "/v1/pharmacy/refill-requests/" + id + "/packed").getStatusCode()).as("idempotent").isEqualTo(HttpStatus.OK);
        assertThat(outbox(c, "%refill_ready%")).hasSize(1);
        assertThat(outbox(c, "%Refill echo%")).isEmpty();
    }

    @Test
    void aRestrictedClassNeedsApprovalBeforePackedAndAnotherClinicSeesNothing() {
        Clinic c = clinic();
        String schedule = dispensed30(c, "Refill foxtrot");
        su().update("UPDATE refill_schedules SET self_serve = false WHERE id = ?::uuid", schedule);
        String id = (String) post(c, "/v1/pharmacy/refill-schedules/" + schedule + "/request").getBody().get("id");
        ResponseEntity<Map> early = post(c, "/v1/pharmacy/refill-requests/" + id + "/packed");
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(early.getBody().get("type"))).endsWith("approval-required");

        Clinic other = clinic();
        assertThat(post(other, "/v1/pharmacy/refill-requests/" + id + "/approve").getStatusCode()).as("another clinic").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/refill-requests", HttpMethod.GET, authed(other.token()), List.class).getBody()).isEmpty();

        assertThat(post(c, "/v1/pharmacy/refill-requests/" + id + "/approve").getBody()).containsEntry("status", "approved");
        assertThat(post(c, "/v1/pharmacy/refill-requests/" + id + "/packed").getBody()).containsEntry("status", "packed");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('pharmacy.refill.approved', 'pharmacy.refill.packed')", Integer.class, c.t()))
                .isEqualTo(2);
    }

    // ---------------- PHL-015: the WhatsApp "Refill please" tap ----------------

    private void tap(Clinic c, String patient, String payload) {
        inTenantTx(c.t(), () -> tap.onButton(UUID.fromString(patient), payload));
    }

    private int requests(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM refill_requests WHERE tenant_id = ?", Integer.class, c.t());
    }

    @Test
    void theRefillPleaseTapOnARemindedSelfServeScheduleOpensOneRequestWithThePatientName() {
        Clinic c = clinic();
        String schedule = dispensed30(c, "Refill golf");
        String patient = patientOf(schedule);
        tap(c, patient, "REFILL_PLEASE");
        assertThat(requests(c)).as("no reminder sent yet: nothing to refill").isZero();

        su().update("UPDATE refill_schedules SET status = 'sent', sent_at = now() WHERE id = ?::uuid", schedule);
        tap(c, patient, "OTHER_BUTTON");
        assertThat(requests(c)).as("another button is not ours").isZero();
        tap(c, patient, " refill-please ");
        tap(c, patient, "REFILL_PLEASE");
        assertThat(requests(c)).as("tapped twice, one request").isEqualTo(1);
        List<Map<String, Object>> lane = exchange("/v1/pharmacy/refill-requests?status=requested", HttpMethod.GET, authed(c.token()), List.class).getBody();
        assertThat(lane).hasSize(1);
        assertThat(lane.get(0)).containsEntry("patientName", "Balance Patient").containsEntry("scheduleId", schedule);
    }

    @Test
    void aRestrictedClassHasNoTapAndAnotherClinicsTapChangesNothing() {
        Clinic c = clinic();
        String restricted = dispensed30(c, "Refill hotel");
        su().update("UPDATE refill_schedules SET status = 'sent', sent_at = now(), self_serve = false WHERE id = ?::uuid", restricted);
        tap(c, patientOf(restricted), "REFILL_PLEASE");
        assertThat(requests(c)).isZero();

        String selfServe = dispensed30(c, "Refill india");
        su().update("UPDATE refill_schedules SET status = 'sent', sent_at = now() WHERE id = ?::uuid", selfServe);
        Clinic other = clinic();
        tap(other, patientOf(selfServe), "REFILL_PLEASE"); // a patient id from clinic c, bound to clinic other
        assertThat(requests(c) + requests(other)).isZero();
    }
}
