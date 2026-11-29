package com.nabd.hms.patient.privacy;

import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.patient.internal.privacy.ErasureJob;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLT-048 independent QA probes (not the engineer's tests): idempotency, the worker boundary, an atomic final step, the erased patient
 * seen through the API, merged duplicates, an undeclared table, the notice phone left in whatsapp_messages, an undelivered notice,
 * PHI left in audit rows, and the migration applied twice. A test marked @Disabled reproduces an open defect (see docs/sprints/S28/PLT-048-qa.md).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Plt048QaApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(4_850_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired ErasureJob job;
    @Autowired OutboxDispatcher outbox;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9190" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")),
                "qa-erase-" + u + "@a.com", phone(), false);
        template(t.id(), "erasure_notice", 1);
        template(t.id(), "erasure_on_hold", 0);
        template(t.id(), "erasure_completed", 2);
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    private void template(UUID t, String name, int params) {
        String body = "Hello" + java.util.stream.IntStream.rangeClosed(1, params).mapToObj(i -> " {{" + i + "}}").collect(java.util.stream.Collectors.joining());
        inTenantTx(t, () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', ?, ?, 'approved')""", t, name, "m_" + UUID.randomUUID(), body, params));
    }

    private UUID patient(UUID t, String name, String phone) {
        UUID id = inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender, email, address) VALUES (?,?,?,'1990-05-17','other','a@b.test','1 Test Street') RETURNING id",
                UUID.class, t, name, phone));
        su.update("INSERT INTO patient_registry_summary (tenant_id, patient_id, name_search, mrn, phone_last10, change_seq) "
                + "SELECT tenant_id, id, lower(name), mrn, right(regexp_replace(phone, '\\D', '', 'g'), 10), nextval('patient_registry_change_seq') FROM patients WHERE id = ?", id);
        return id;
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private String erasureRequest(Clinic c, UUID patient) {
        ResponseEntity<Map> r = exchange("/v1/privacy/requests", HttpMethod.POST,
                authedJsonBodyWithHeader(c.token(), "X-Unused", null, Map.of("patientId", patient.toString(), "type", "erasure", "details", "Please erase me")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("requestId");
    }

    private ResponseEntity<Map> approve(String token, String id, String stepUp, Map<String, Object> body) {
        return exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private Instant approveOk(Clinic c, String id) throws Exception {
        ResponseEntity<Map> r = approve(c.token(), id, stepUp(c.token(), "erasure-approve:" + id), Map.of("note", "Verified at the desk"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return Instant.parse((String) r.getBody().get("scheduledFor"));
    }

    private Map<String, Object> row(String requestId) {
        return su.queryForMap("SELECT * FROM dsr_requests WHERE id = ?::uuid", requestId);
    }

    private Map<String, Object> patientRow(UUID p) {
        return su.queryForMap("SELECT * FROM patients WHERE id = ?", p);
    }

    private int count(String sql, Object... args) {
        return su.queryForObject(sql, Integer.class, args);
    }

    private String json(Object o) {
        return objectMapper.writeValueAsString(o);
    }

    // ---------------------------------------------------------------- approval: key, replay

    @Test
    void approvalNeedsAnIdempotencyKey_andAReplayWithTheSameKeyDoesItOnce() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Qa Replay Patient", phone());
        String id = erasureRequest(c, p);
        String stepUp = stepUp(c.token(), "erasure-approve:" + id);

        HttpHeaders noKey = new HttpHeaders();
        noKey.setContentType(MediaType.APPLICATION_JSON);
        noKey.setBearerAuth(c.token());
        noKey.set("X-Step-Up-Token", stepUp);
        ResponseEntity<Map> refused = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST, new HttpEntity<>(json(Map.of()), noKey), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(row(id)).containsEntry("status", "received");

        HttpHeaders keyed = new HttpHeaders();
        keyed.setContentType(MediaType.APPLICATION_JSON);
        keyed.setBearerAuth(c.token());
        keyed.set("X-Step-Up-Token", stepUp);
        keyed.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Map> first = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST, new HttpEntity<>(json(Map.of()), keyed), Map.class);
        ResponseEntity<Map> again = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST, new HttpEntity<>(json(Map.of()), keyed), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getStatusCode()).as("same key, same answer, not INVALID_STATE").isEqualTo(HttpStatus.OK);
        assertThat(again.getBody()).containsEntry("scheduledFor", first.getBody().get("scheduledFor"));
        assertThat(count("SELECT count(*) FROM notification_requests WHERE purpose = 'erasure_notice' AND subject_id = ?::uuid", id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'dsr.erasure_approved' AND entity_id = ?::uuid", id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'patient.erasure.scheduled.v1' AND payload->>'requestId' = ?", id)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- the clock edge

    @Test
    void theWorkerDoesNothingOneMillisecondBeforeTheTime_andRunsAtTheTime() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Qa Edge Patient", phone());
        String id = erasureRequest(c, p);
        Instant at = approveOk(c, id);
        assertThat(job.runFor(c.id(), at.minusMillis(1))).isZero();
        assertThat(count("SELECT count(*) FROM erasure_steps WHERE request_id = ?::uuid", id)).isZero();
        assertThat(row(id)).containsEntry("status", "awaiting_notice");
        assertThat(job.runFor(c.id(), at)).isEqualTo(1);
        assertThat(row(id)).containsEntry("status", "completed");
        // execute_at is at least 48 h after approval in the stored row, whatever the API said
        assertThat(count("SELECT count(*) FROM dsr_requests WHERE id = ?::uuid AND erasure_execute_at >= erasure_approved_at + interval '48 hours'", id)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- atomic final step

    @Test
    void aFailureInTheFinalPatientStepRollsBackThatStep_keepsTheRequestInProgress_andTheRetryFinishes() throws Exception {
        Clinic c = clinic();
        String name = "Qa Atomic Patient";
        UUID p = patient(c.id(), name, phone());
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", c.id(), p));
        String id = erasureRequest(c, p);
        Instant at = approveOk(c, id);
        su.execute("CREATE OR REPLACE FUNCTION plt048_qa_fail() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'plt048 qa failure'; END $$");
        su.execute("CREATE TRIGGER plt048_qa_fail BEFORE UPDATE ON patients FOR EACH ROW WHEN (NEW.status = 'erased' AND OLD.name = 'Qa Atomic Patient') EXECUTE FUNCTION plt048_qa_fail()");
        try {
            assertThat(job.runFor(c.id(), at.plusSeconds(1))).isZero();
            assertThat(row(id)).containsEntry("status", "in_progress");
            assertThat(su.queryForMap("SELECT status, attempts FROM erasure_steps WHERE request_id = ?::uuid AND module = 'patient'", id)).containsEntry("status", "failed");
            // nothing from the final transaction survived: not the consent withdrawal, not the completion message or event, not the pseudonym
            assertThat(patientRow(p)).containsEntry("name", name).containsEntry("status", "active");
            assertThat(count("SELECT count(*) FROM consents WHERE patient_id = ? AND withdrawn_at IS NULL", p)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM notification_requests WHERE purpose = 'erasure_completed' AND subject_id = ?::uuid", id)).isZero();
            assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'patient.erasure.completed.v1' AND payload->>'requestId' = ?", id)).isZero();
            assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'dsr.erasure_completed' AND entity_id = ?::uuid", id)).isZero();
        } finally {
            su.execute("DROP TRIGGER IF EXISTS plt048_qa_fail ON patients");
        }
        assertThat(job.runFor(c.id(), at.plus(Duration.ofMinutes(30)))).isEqualTo(1);
        assertThat(row(id)).containsEntry("status", "completed");
        assertThat(patientRow(p)).containsEntry("status", "erased");
        // a second pass, and a second completion event, do not happen
        assertThat(job.runFor(c.id(), at.plus(Duration.ofHours(2)))).isZero();
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'patient.erasure.completed.v1' AND payload->>'requestId' = ?", id)).isEqualTo(1);
        // the pseudonym is a function of the id only, never of the name or phone
        assertThat((String) patientRow(p).get("pseudonymous_ref")).matches("ER-[0-9A-F]{10}");
    }

    // ---------------------------------------------------------------- legal hold scope

    @Test
    void aTenantWideHoldBlocksTheApproval_butAnotherClinicsHoldDoesNot() throws Exception {
        Clinic a = clinic();
        Clinic b = clinic();
        su.update("INSERT INTO legal_holds (tenant_id, scope, reason, placed_by) VALUES (?, 'tenant', 'qa other clinic hold', ?)", b.id(), b.owner().id());
        UUID p = patient(a.id(), "Qa Hold Patient", phone());
        String id = erasureRequest(a, p);
        assertThat(approve(a.token(), id, stepUp(a.token(), "erasure-approve:" + id), Map.of()).getStatusCode()).as("B's hold is not A's").isEqualTo(HttpStatus.OK);

        UUID q = patient(b.id(), "Qa Held Patient", phone());
        String idB = erasureRequest(b, q);
        ResponseEntity<Map> r = approve(b.token(), idB, stepUp(b.token(), "erasure-approve:" + idB), Map.of());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).containsEntry("code", "LEGAL_HOLD");
    }

    // ---------------------------------------------------------------- the erased patient through the API

    private Instant erase(Clinic c, UUID p) throws Exception {
        String id = erasureRequest(c, p);
        Instant at = approveOk(c, id);
        assertThat(job.runFor(c.id(), at.plusSeconds(1))).isEqualTo(1);
        return at;
    }

    @Disabled("PLT-048-D5 open (low): GET /v1/patients/{id} for an erased patient answers 200 with the stub (pseudonym, MRN, dob 1990-01-01); no name or phone, but the record is still served")
    @Test
    void getOfAnErasedPatientDoesNotHandOutARecordToStaff() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Qa Get Patient", phone());
        erase(c, p);
        ResponseEntity<Map> r = exchange("/v1/patients/" + p, HttpMethod.GET, authed(c.token()), Map.class);
        // either not found / gone, or an explicit erased marker without the DOB; a plain 200 with the registration card is the defect
        assertThat(r.getStatusCode().value()).as("GET /v1/patients/{erased} -> " + r.getStatusCode() + " " + r.getBody()).isIn(404, 410, 403, 409);
    }

    @Test
    void anErasedPatientCannotBeReIdentifiedByAnEdit() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Qa Patch Patient", phone());
        erase(c, p);
        String newPhone = phone();
        ResponseEntity<Map> r = exchange("/v1/patients/" + p, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("name", "Qa Reidentified", "phone", newPhone)), Map.class);
        Map<String, Object> after = patientRow(p);
        assertThat(after.get("name")).as("PATCH -> " + r.getStatusCode() + "; row now " + after.get("name") + " / " + after.get("phone")).isNotEqualTo("Qa Reidentified");
        assertThat(after.get("phone")).isNotEqualTo(newPhone);
        assertThat(r.getStatusCode().is2xxSuccessful()).isFalse();
    }

    @Disabled("PLT-048-D2 open: a patient row merged into the erased patient keeps the original name and phone (registry only matches id = the survivor)")
    @Test
    void aMergedDuplicateOfTheErasedPatientIsDeIdentifiedToo() throws Exception {
        Clinic c = clinic();
        String phone = phone();
        UUID survivor = patient(c.id(), "Qa Survivor Patient", phone());
        UUID dup = patient(c.id(), "Qa Duplicate Patient", phone);
        su.update("UPDATE patients SET status = 'merged', merged_into_id = ? WHERE id = ?", survivor, dup);
        erase(c, survivor);
        Map<String, Object> d = patientRow(dup);
        assertThat(d.get("name")).as("the merged duplicate keeps the name of the person who was erased").isNotEqualTo("Qa Duplicate Patient");
        assertThat(d.get("phone")).isNotEqualTo(phone);
    }

    // ---------------------------------------------------------------- fail closed

    @Disabled("PLT-048-D1 open: a table with a patient column no module declared (base: dispenses, lab_orders, lab_results, patient_branch_links, patient_policies, patient_reported_medicines) is skipped and the request still completes; it must fail closed (Plt047ExportRegistryTest is red on base so nothing guards it)")
    @Test
    void aTableWithAPatientColumnThatNoModuleDeclaredIsNotSilentlyLeftBehind() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Qa Undeclared Patient", phone());
        su.execute("CREATE TABLE plt048_qa_undeclared (id serial PRIMARY KEY, tenant_id uuid NOT NULL, patient_id uuid NOT NULL, free_text text)");
        try {
            su.update("INSERT INTO plt048_qa_undeclared (tenant_id, patient_id, free_text) VALUES (?, ?, 'Qa Undeclared Patient 9000')", c.id(), p);
            String id = erasureRequest(c, p);
            Instant at = approveOk(c, id);
            job.runFor(c.id(), at.plusSeconds(1));
            String status = (String) row(id).get("status");
            int left = count("SELECT count(*) FROM plt048_qa_undeclared WHERE patient_id = ?", p);
            assertThat(status.equals("completed") && left > 0)
                    .as("request is '" + status + "' with " + left + " undeclared row(s) still holding the patient's data: it must fail closed instead").isFalse();
        } finally {
            su.execute("DROP TABLE IF EXISTS plt048_qa_undeclared");
        }
    }

    // ---------------------------------------------------------------- the notice

    @Disabled("PLT-048-D4 open: notice, on-hold and completion messages leave whatsapp_messages.to_phone in clear text with patient_id NULL, outside the registry delete, until the 24 month purge")
    @Test
    void theNoticeAndConfirmationPhoneIsNotKeptInWhatsappMessagesAfterCompletion() throws Exception {
        Clinic c = clinic();
        String phone = phone();
        UUID p = patient(c.id(), "Qa Phone Patient", phone);
        String id = erasureRequest(c, p);
        Instant at = approveOk(c, id);
        outbox.poll();
        job.runFor(c.id(), at.plusSeconds(1));
        outbox.poll();
        int kept = count("SELECT count(*) FROM whatsapp_messages WHERE tenant_id = ? AND to_phone = ?", c.id(), phone);
        assertThat(kept).as("whatsapp_messages rows with the erased patient's number in clear text (patient_id NULL, purged only after 24 months)").isZero();
    }

    @Disabled("PLT-048-D3 open: the worker erases at +48h even when the notice notification was cancelled or blocked, so the patient may never have been told")
    @Test
    void aNoticeThatWasNeverSentDoesNotLetTheWorkerErase() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Qa Unnotified Patient", phone());
        String id = erasureRequest(c, p);
        Instant at = approveOk(c, id);
        su.update("UPDATE notification_requests SET status = 'cancelled' WHERE purpose = 'erasure_notice' AND subject_id = ?::uuid", id);
        assertThat(job.runFor(c.id(), at.plusSeconds(1))).as("the patient was never told, so nothing may run").isZero();
        assertThat(patientRow(p)).containsEntry("status", "active");
    }

    // ---------------------------------------------------------------- PHI in audit rows

    @Test
    void afterErasureNoAuditOrEventRowOfTheClinicStillCarriesTheNameOrNumber() throws Exception {
        Clinic c = clinic();
        String phone = phone();
        String name = "Zqxwv Qa Registered";
        ResponseEntity<Map> reg = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "phone", phone, "dob", "1988-02-03", "gender", "female")), Map.class);
        assertThat(reg.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID p = UUID.fromString((String) reg.getBody().get("id"));
        exchange("/v1/patients/" + p, HttpMethod.GET, authed(c.token()), Map.class);
        String id = erasureRequest(c, p);
        Instant at = approveOk(c, id);
        job.runFor(c.id(), at.plusSeconds(1));
        outbox.poll();
        String digits = phone.replace("+", "");
        String audit = su.queryForObject("SELECT coalesce(string_agg(coalesce(before::text,'') || ' ' || coalesce(after::text,''), ' '), '') FROM audit_log WHERE tenant_id = ?", String.class, c.id());
        String events = su.queryForObject("SELECT coalesce(string_agg(payload::text, ' '), '') FROM outbox_events WHERE tenant_id = ?", String.class, c.id());
        String steps = su.queryForObject("SELECT coalesce(string_agg(coalesce(last_error,''), ' '), '') FROM erasure_steps WHERE tenant_id = ?", String.class, c.id());
        String reads = su.queryForObject("SELECT coalesce(string_agg(t::text, ' '), '') FROM phi_read_log t WHERE tenant_id = ?", String.class, c.id());
        assertThat(audit).as("audit_log").doesNotContain("Zqxwv").doesNotContain(digits);
        assertThat(events).as("outbox_events").doesNotContain("Zqxwv").doesNotContain(digits);
        assertThat(steps).as("erasure_steps").doesNotContain("Zqxwv").doesNotContain(digits);
        assertThat(reads).as("phi_read_log").doesNotContain("Zqxwv").doesNotContain(digits);
    }

    // ---------------------------------------------------------------- the migration

    @Test
    void migrationV3890AppliesTwice() throws Exception {
        String sql = Files.readString(Path.of("../db/migrations/V3890__plt048_erasure.sql"));
        try (java.sql.Connection con = superuserConnection()) {
            con.setAutoCommit(false);
            try (java.sql.Statement st = con.createStatement()) {
                st.execute(sql);
            } finally {
                con.rollback();
            }
        }
        assertThat(count("SELECT count(*) FROM pg_constraint WHERE conname = 'dsr_requests_erasure_notice_48h'")).isEqualTo(1);
    }

    @Test
    void everyNewTableForcesRowLevelSecurity() {
        List<Map<String, Object>> t = su.queryForList("SELECT relname, relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname IN ('erasure_steps','erasure_retention_rules','legal_holds')");
        assertThat(t).hasSize(3);
        // erasure_retention_rules is global reference data (no tenant): only the two tenant tables must force RLS
        assertThat(t.stream().filter(m -> !"erasure_retention_rules".equals(m.get("relname")))).allSatisfy(m -> assertThat(m).containsEntry("relrowsecurity", true).containsEntry("relforcerowsecurity", true));
    }
}
