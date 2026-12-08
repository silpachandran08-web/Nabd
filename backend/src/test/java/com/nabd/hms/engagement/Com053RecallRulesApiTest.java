package com.nabd.hms.engagement;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-053: recall rules per treatment, chronic register and vaccine dose; the nightly job turns triggers into recall orders. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Com053RecallRulesApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);

    @Autowired
    RecallRuleJob job;
    @Autowired
    ClinicClock clock;
    @Autowired
    RecallDueService due;

    private record Clinic(SeededTenant t, SeededStaff admin, String owner, String desk) {
    }

    private Clinic clinic(String... specialties) {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata', specialties = ? WHERE id = ?", specialties, t.id());
        SeededStaff admin = seedStaff(t, seedFullAccessRole(t.id()), "rr" + SEQ.incrementAndGet() + "@q.com", "+9194" + String.format("%08d", SEQ.incrementAndGet()), false);
        UUID deskRole = seedRole(t.id(), "RrDesk", false, fullGrant("queue"), fullGrant("patients"));
        String desk = loginAndGetAccessToken(seedStaff(t, deskRole, "rr" + SEQ.incrementAndGet() + "@q.com", "+9194" + String.format("%08d", SEQ.incrementAndGet()), false));
        return new Clinic(t, admin, loginAndGetAccessToken(admin), desk);
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private List<Map> rules(String token) {
        ResponseEntity<List> r = exchange("/v1/setup/recall-rules", HttpMethod.GET, authed(token), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private Map rule(String token, String name) {
        return rules(token).stream().filter(m -> name.equals(m.get("name"))).findFirst().orElseThrow();
    }

    private ResponseEntity<Map> send(String token, HttpMethod m, String path, Map<String, ?> body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        if (m == HttpMethod.POST) h.set("Idempotency-Key", UUID.randomUUID().toString());
        try {
            return exchange(path, m, new HttpEntity<>(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body), h), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID patient(Clinic c) {
        String id = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.desk(), Map.of("name", "Rr Patient " + Integer.toString(SEQ.incrementAndGet(), 36),
                "phone", "+9195" + String.format("%08d", SEQ.incrementAndGet()), "dob", LocalDate.of(1980, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        return UUID.fromString(id);
    }

    private UUID paidInvoice(Clinic c, UUID patientId, String chargeCode) {
        UUID inv = su().queryForObject("INSERT INTO invoices (tenant_id, patient_id, subtotal, tax, total, paid, status, created_by) VALUES (?,?,100,0,100,100,'paid',?) RETURNING id",
                UUID.class, c.t().id(), patientId, c.admin().id());
        su().update("INSERT INTO invoice_line_items (tenant_id, invoice_id, charge_code, charge_name, category, quantity, unit_price, line_total) VALUES (?,?,?,?,?,1,100,100)",
                c.t().id(), inv, chargeCode, chargeCode, "procedure");
        return inv;
    }

    private List<Map<String, Object>> orders(Clinic c, UUID patientId) {
        return su().queryForList("SELECT id, source, status, due_date, reason_code, rule_id, source_ref FROM recall_orders WHERE tenant_id = ? AND patient_id = ? ORDER BY created_at", c.t().id(), patientId);
    }

    @Test
    void aDentalClinicStartsWithTheStarterRulesAndCanEditThem() {
        Clinic c = clinic("Dental");
        List<Map> list = rules(c.owner());
        assertThat(list).extracting(m -> m.get("name")).contains("Scaling and polishing recall", "Root canal review", "Orthodontic adjustment", "Chronic register review", "Vaccine dose due");
        assertThat(list).extracting(m -> m.get("name")).doesNotContain("Acne review"); // another specialty's rule is not seeded
        Map scaling = rule(c.owner(), "Scaling and polishing recall");
        assertThat(scaling).containsEntry("intervalDays", 183).containsEntry("callbackAfterDays", 7).containsEntry("maxMessages", 2).containsEntry("active", true).containsEntry("purpose", "recall_due");
        assertThat(rule(c.owner(), "Root canal review")).containsEntry("intervalDays", 7);
        assertThat(rule(c.owner(), "Orthodontic adjustment")).containsEntry("intervalDays", 28);
        assertThat(rules(c.owner())).hasSameSizeAs(list); // reading again does not seed again

        ResponseEntity<Map> p = send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + scaling.get("id"), Map.of("intervalDays", 90));
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(p.getBody()).containsEntry("intervalDays", 90).containsEntry("name", "Scaling and polishing recall").containsEntry("maxMessages", 2); // partial: the rest is untouched
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'recall_rule.updated' AND entity_id = ?::uuid", Integer.class, c.t().id(), scaling.get("id").toString())).isEqualTo(1);
    }

    @Test
    void permissionsAndValidation() {
        Clinic c = clinic("Dental");
        assertThat(exchange("/v1/setup/recall-rules", HttpMethod.GET, authed(c.desk()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(send(c.desk(), HttpMethod.POST, "/v1/setup/recall-rules", Map.of("name", "x", "trigger", Map.of("type", "charge", "chargeCode", "X"), "intervalDays", 5)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        Map<String, Object> ok = Map.of("name", "Fluoride", "trigger", Map.of("type", "charge", "chargeCode", "Fluoride"), "intervalDays", 120);
        ResponseEntity<Map> made = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", ok);
        assertThat(made.getStatusCode()).as("%s", made.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(made.getBody()).containsEntry("active", true).containsEntry("callbackAfterDays", 7).containsEntry("maxMessages", 2);
        assertThat(((Map) made.getBody().get("trigger"))).containsEntry("type", "charge").containsEntry("chargeCode", "Fluoride");

        for (Map<String, Object> bad : List.of(
                Map.<String, Object>of("name", "a", "trigger", Map.of("type", "specialty_default"), "intervalDays", 5),   // no engine behind it
                Map.<String, Object>of("name", "a", "trigger", Map.of("type", "nonsense"), "intervalDays", 5),
                Map.<String, Object>of("name", "a", "trigger", Map.of("type", "charge"), "intervalDays", 5),               // no code
                Map.<String, Object>of("name", "a", "trigger", Map.of("type", "charge", "chargeCode", "X")),               // no interval
                Map.<String, Object>of("name", "a", "trigger", Map.of("type", "charge", "chargeCode", "X"), "intervalDays", 731),
                Map.<String, Object>of("name", "a", "trigger", Map.of("type", "charge", "chargeCode", "X"), "intervalDays", 5, "purpose", "review_request"))) { // promotional
            ResponseEntity<Map> r = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", bad);
            assertThat(r.getStatusCode().value()).as("%s", bad).isEqualTo(422);
            assertThat(r.getBody()).containsEntry("code", "INVALID_TRIGGER");
        }
        assertThat(send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + made.getBody().get("id"), Map.of("purpose", "review_request")).getStatusCode().value()).isEqualTo(422);

        // another clinic cannot see or change this clinic's rule
        Clinic other = clinic("Dental");
        assertThat(send(other.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + made.getBody().get("id"), Map.of("active", false)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rules(other.owner())).extracting(m -> m.get("name")).doesNotContain("Fluoride");
    }

    @Test
    void aBilledScalingChargeMakesOneRecallSixMonthsOutAndTheNightlyJobIsIdempotent() {
        Clinic c = clinic("Dental");
        rules(c.owner()); // seeds the starter rules
        UUID p = patient(c);
        UUID inv = paidInvoice(c, p, "Scaling");
        paidInvoice(c, patient(c), "Consultation"); // another charge: nothing

        job.runOnce();
        job.runOnce(); // a second night adds nothing (dedupe per patient + rule + source)

        List<Map<String, Object>> made = orders(c, p);
        assertThat(made).hasSize(1);
        LocalDate invoiceDay = su().queryForObject("SELECT (created_at AT TIME ZONE 'Asia/Kolkata')::date FROM invoices WHERE id = ?", LocalDate.class, inv);
        assertThat(made.get(0)).containsEntry("source", "rule").containsEntry("status", "pending").containsEntry("source_ref", inv.toString());
        assertThat(((java.sql.Date) made.get(0).get("due_date")).toLocalDate()).isEqualTo(invoiceDay.plusDays(183));
        assertThat(made.get(0).get("rule_id")).isEqualTo(UUID.fromString((String) rule(c.owner(), "Scaling and polishing recall").get("id")));
        assertThat(su().queryForObject("SELECT count(*) FROM recall_orders WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'engagement.recall.created.v1' AND aggregate_id = ?::uuid",
                Integer.class, c.t().id(), made.get(0).get("id").toString())).isEqualTo(1);
    }

    @Test
    void aChargeBilledBeforeTheRuleExistedMakesNoRecall() {
        Clinic c = clinic("Dental");
        UUID p = patient(c);
        paidInvoice(c, p, "Scaling");
        rules(c.owner()); // the rule is created after the invoice: no retroactive recall
        job.runOnce();
        assertThat(orders(c, p)).isEmpty();
    }

    @Test
    void anActiveConditionWithAReviewDateMakesARegisterRecallThatFollowsTheRegister() {
        Clinic c = clinic("General");
        rules(c.owner());
        UUID p = patient(c);
        LocalDate review = clock.clinicDate(c.t().id()).plusDays(7);
        UUID cond = su().queryForObject("INSERT INTO chronic_conditions (tenant_id, patient_id, condition, review_due_date, recorded_by) VALUES (?,?,'Hypertension',?,?) RETURNING id",
                UUID.class, c.t().id(), p, review, c.admin().id());

        job.runOnce();
        List<Map<String, Object>> made = orders(c, p);
        assertThat(made).hasSize(1);
        assertThat(made.get(0)).containsEntry("source", "register").containsEntry("source_ref", cond.toString()).containsEntry("status", "pending");
        assertThat(((java.sql.Date) made.get(0).get("due_date")).toLocalDate()).isEqualTo(review);

        su().update("UPDATE chronic_conditions SET review_due_date = ? WHERE id = ?", review.plusDays(90), cond); // the next review is set
        job.runOnce();
        made = orders(c, p);
        assertThat(made).hasSize(1);
        assertThat(((java.sql.Date) made.get(0).get("due_date")).toLocalDate()).isEqualTo(review.plusDays(90));

        su().update("UPDATE chronic_conditions SET status = 'resolved' WHERE id = ?", cond);
        job.runOnce();
        assertThat(orders(c, p).get(0)).containsEntry("status", "cancelled");
    }

    @Test
    void anOpenVaccineDoseMakesAVaccineRecallUntilItIsGiven() {
        Clinic c = clinic("Paediatrics");
        rules(c.owner());
        UUID p = patient(c);
        LocalDate due = clock.clinicDate(c.t().id()).plusDays(3);
        su().update("INSERT INTO child_vaccine_doses (tenant_id, patient_id, dose_code, schedule_version, due_on, status) VALUES (?,?,'MMR-2',1,?,'due')", c.t().id(), p, due);

        job.runOnce();
        job.runOnce();
        List<Map<String, Object>> made = orders(c, p);
        assertThat(made).hasSize(1);
        assertThat(made.get(0)).containsEntry("source", "vaccine").containsEntry("source_ref", "MMR-2").containsEntry("reason_code", "mmr-2");
        assertThat(((java.sql.Date) made.get(0).get("due_date")).toLocalDate()).isEqualTo(due);

        su().update("UPDATE child_vaccine_doses SET status = 'skipped', skip_reason = 'declined' WHERE tenant_id = ? AND patient_id = ?", c.t().id(), p);
        job.runOnce();
        assertThat(orders(c, p).get(0)).containsEntry("status", "cancelled");
    }

    @Test
    void aDeactivatedRuleMakesNoNewRecallsAndLeavesPendingOnesAlone() {
        Clinic c = clinic("Dental");
        Map scaling = rule(c.owner(), "Scaling and polishing recall");
        UUID first = patient(c);
        paidInvoice(c, first, "Scaling");
        job.runOnce();
        assertThat(orders(c, first)).hasSize(1);

        ResponseEntity<Map> off = send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + scaling.get("id"), Map.of("active", false));
        assertThat(off.getBody()).containsEntry("active", false);
        UUID second = patient(c);
        paidInvoice(c, second, "Scaling");
        job.runOnce();

        assertThat(orders(c, second)).isEmpty();
        assertThat(orders(c, first)).hasSize(1);
        assertThat(orders(c, first).get(0)).containsEntry("status", "pending");
    }

    @Test
    void aChildProfileOnlyEverGetsTheCarePurposeRecall() {
        // the purpose column cannot hold a promotional purpose, so no rule (for an adult or a child) can make a promotional recall
        Clinic c = clinic("Paediatrics");
        rules(c.owner());
        assertThat(su().queryForList("SELECT DISTINCT purpose FROM recall_rules WHERE tenant_id = ?", String.class, c.t().id())).containsExactly("recall_due");
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> su().update("UPDATE recall_rules SET purpose = 'review_request' WHERE tenant_id = ?", c.t().id()));
    }

    /** AC4: a minor's vaccine recall reaches the guardian (an own, consented request about the child), not only the child's record. */
    @Test
    void aMinorsVaccineRecallIsDeliveredToTheGuardianChosenForRecalls() {
        Clinic c = clinic("Paediatrics");
        rules(c.owner());
        UUID tid = c.t().id();
        su().update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, 'recall_due', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, you are due for a follow-up visit. Reply to book.', 1, 'approved')",
                tid, "m_" + UUID.randomUUID().toString().replace("-", ""));
        UUID guardian = su().queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1985-01-01','female') RETURNING id", UUID.class,
                tid, "Rr Guardian", "+9196" + String.format("%08d", SEQ.incrementAndGet()));
        UUID child = su().queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender, guardian_id) VALUES (?,?,?,?,'male',?) RETURNING id", UUID.class,
                tid, "Rr Child", "+9197" + String.format("%08d", SEQ.incrementAndGet()), java.sql.Date.valueOf(clock.clinicDate(tid).minusYears(3)), guardian);
        su().update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'data_processing'),(?,?,'messaging'),(?,?,'data_processing'),(?,?,'messaging')",
                tid, guardian, tid, guardian, tid, child, tid, child);
        su().update("INSERT INTO patient_notification_preferences (tenant_id, patient_id, caregiver_recipients) VALUES (?,?,?::jsonb)", tid, child,
                "[{\"personRef\":\"" + guardian + "\",\"categories\":[\"recalls\"]}]");
        su().update("INSERT INTO child_vaccine_doses (tenant_id, patient_id, dose_code, schedule_version, due_on, status) VALUES (?,?,'MMR-2',1,?,'due')",
                tid, child, clock.clinicDate(tid).plusDays(2));

        job.runOnce();
        assertThat(orders(c, child)).hasSize(1);
        inTenantTx(tid, () -> due.run(tid));

        List<Map<String, Object>> reqs = su().queryForList("SELECT recipient_patient_id, about_patient_id, status FROM notification_requests WHERE tenant_id = ? AND purpose = 'recall_due'", tid);
        assertThat(reqs).anySatisfy(r -> {
            assertThat(r).containsEntry("recipient_patient_id", guardian).containsEntry("about_patient_id", child).containsEntry("status", "requested");
        });
    }
}
