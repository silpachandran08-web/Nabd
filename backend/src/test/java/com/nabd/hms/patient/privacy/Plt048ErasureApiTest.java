package com.nabd.hms.patient.privacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.patient.internal.privacy.ErasureJob;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PLT-048: approval (permission, step-up that names the request, 48-hour notice stored with a CHECK), nothing runs early, the saga
 * (modules, a failing module keeps the request in_progress, retry after a back-off), the final transaction (what is erased, what is
 * retained and why), the legal hold, the search, and another clinic. The scheduled pass is switched off in ApiTestBase; the tests call
 * the worker with an injected "now".
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Plt048ErasureApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(4_800_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired ErasureJob job;
    @Autowired ClinicClock clock;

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
                "erase-" + u + "@a.com", phone(), false);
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
        // the registry reads a summary row (name, mrn, phone) that the app keeps up to date; the test seeds it so the registry search is exercised too
        su.update("INSERT INTO patient_registry_summary (tenant_id, patient_id, name_search, mrn, phone_last10, change_seq) "
                + "SELECT tenant_id, id, lower(name), mrn, right(regexp_replace(phone, '\\D', '', 'g'), 10), nextval('patient_registry_change_seq') FROM patients WHERE id = ?", id);
        return id;
    }

    /** The patient's data: messaging consent, a WhatsApp message, a waitlist row (all erased) and one signed visit with an invoice (retained). */
    private void data(Clinic c, UUID p, String marker) {
        inTenantTx(c.id(), () -> {
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'messaging')", c.id(), p);
            jdbc.update("INSERT INTO whatsapp_messages (tenant_id, patient_id, to_phone, template_name, language) VALUES (?,?,'+919000000000','reminder','en')", c.id(), p);
            jdbc.update("INSERT INTO waitlist_entries (tenant_id, doctor_id, patient_id) VALUES (?,?,?)", c.id(), c.owner().id(), p);
            UUID entry = jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number) "
                    + "VALUES (?,?,?,(SELECT id FROM departments WHERE is_default),current_date,1) RETURNING id", UUID.class, c.id(), p, c.owner().id());
            jdbc.update("INSERT INTO clinical_notes (tenant_id, queue_entry_id, patient_id, doctor_id, subjective, status, signed_at, signed_by) VALUES (?,?,?,?,?,'signed',now(),?)",
                    c.id(), entry, p, c.owner().id(), "NOTE-" + marker, c.owner().id());
            jdbc.update("INSERT INTO invoices (tenant_id, invoice_number, queue_entry_id, patient_id, doctor_id, subtotal, tax, total, created_by) VALUES (?,?,?,?,?,500,0,500,?)",
                    c.id(), "INV-" + marker, entry, p, c.owner().id(), c.owner().id());
            return null;
        });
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

    private ResponseEntity<Map> approveOk(Clinic c, String id) throws Exception {
        ResponseEntity<Map> r = approve(c.token(), id, stepUp(c.token(), "erasure-approve:" + id), Map.of("note", "Verified at the desk"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r;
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

    private ResponseEntity<Map> preview(String token, String id) {
        return exchange("/v1/privacy/requests/" + id + "/erasure-preview", HttpMethod.GET, authed(token), Map.class);
    }

    private List<Map<String, Object>> search(Clinic c, String q) {
        String enc = q.replace("+", "%2B");
        ResponseEntity<Map> r = exchange("/v1/patients?q=" + enc, HttpMethod.GET, authed(c.token()), Map.class);
        ResponseEntity<Map> reg = exchange("/v1/patients/registry?q=" + enc, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reg.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> both = new java.util.ArrayList<>((List<Map<String, Object>>) r.getBody().get("data"));
        both.addAll((List<Map<String, Object>>) reg.getBody().get("rows"));
        return both;
    }

    // ---------------------------------------------------------------- approval

    @Test
    void approvalSchedulesAtLeast48HoursAheadAndTellsThePatient_andNothingRunsEarly() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Asha Rao", phone());
        data(c, p, "A1");
        String id = erasureRequest(c, p);

        // the dry run reads and changes nothing
        Map<String, Object> dry = preview(c.token(), id).getBody();
        int before = count("SELECT count(*) FROM whatsapp_messages WHERE patient_id = ?", p);
        assertThat(dry).containsEntry("status", "received");
        assertThat(((List<Map<String, Object>>) dry.get("tables")).stream().filter(t -> "whatsapp_messages".equals(t.get("table"))).findFirst().orElseThrow())
                .containsEntry("action", "delete").containsEntry("rows", 1);
        assertThat(((List<Map<String, Object>>) dry.get("tables")).stream().filter(t -> "clinical_notes".equals(t.get("table"))).findFirst().orElseThrow())
                .containsEntry("action", "retain").containsEntry("dataClass", "clinical");
        assertThat(((List<Map<String, Object>>) dry.get("retention")).stream().filter(r -> "clinical".equals(r.get("dataClass"))).findFirst().orElseThrow()).containsEntry("years", 3);
        assertThat(count("SELECT count(*) FROM whatsapp_messages WHERE patient_id = ?", p)).isEqualTo(before);

        // step-up: missing, for another request, then right
        assertThat(approve(c.token(), id, null, Map.of()).getBody()).containsEntry("code", "STEP_UP_REQUIRED");
        assertThat(approve(c.token(), id, stepUp(c.token(), "erasure-approve:" + UUID.randomUUID()), Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(row(id)).containsEntry("status", "received");

        Instant t0 = Instant.now();
        Map<String, Object> ok = approveOk(c, id).getBody();
        Instant at = Instant.parse((String) ok.get("scheduledFor"));
        assertThat(Duration.between(t0, at)).isBetween(Duration.ofHours(48).minusSeconds(5), Duration.ofHours(48).plusMinutes(1));
        Map<String, Object> r = row(id);
        assertThat(r).containsEntry("status", "awaiting_notice").containsEntry("erasure_approved_by", c.owner().id());
        assertThat(((Timestamp) r.get("erasure_execute_at")).toInstant()).isEqualTo(at);
        assertThat(r.get("erasure_notice_at")).isNotNull().isEqualTo(r.get("erasure_approved_at"));

        // the notice: WhatsApp utility template, one value (the date), no name in the audit row or the event
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'erasure_notice' AND subject_id = ?::uuid", c.id(), id)).isEqualTo(1);
        String audit = su.queryForObject("SELECT after::text FROM audit_log WHERE action = 'dsr.erasure_approved' AND entity_id = ?::uuid", String.class, id);
        String event = su.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'patient.erasure.scheduled.v1' AND payload->>'requestId' = ?", String.class, id);
        assertThat(audit + event).doesNotContain("Asha").doesNotContain("Verified at the desk");
        Map<String, Object> payload = objectMapper.readValue(event, Map.class);
        assertThat(payload.keySet()).containsExactlyInAnyOrder("tenantId", "requestId", "executeAt", "version");
        assertThat(preview(c.token(), id).getBody()).containsEntry("status", "awaiting_notice");

        // approving again, or an access request, is not an approval
        assertThat(approve(c.token(), id, stepUp(c.token(), "erasure-approve:" + id), Map.of()).getBody()).containsEntry("code", "INVALID_STATE");

        // nothing runs before the 48 hours are over: not at +47h, not a request that was never approved
        String never = erasureRequest(c, patient(c.id(), "Never Approved", phone()));
        assertThat(job.runFor(c.id(), at.minus(Duration.ofHours(1)))).isZero();
        assertThat(job.runFor(c.id(), at.plus(Duration.ofDays(30))) ).isEqualTo(1);
        assertThat(row(never)).containsEntry("status", "received");
        assertThat(patientRow(p)).containsEntry("status", "erased");
    }

    @Test
    void theNoticePeriodIsAConstraintNotOnlyCode() {
        Clinic c = clinic();
        String id = erasureRequest(c, patient(c.id(), "Asha Rao", phone()));
        assertThatThrownBy(() -> su.update("UPDATE dsr_requests SET erasure_approved_at = now(), erasure_notice_at = now(), erasure_execute_at = now() + interval '47 hours' WHERE id = ?::uuid", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> su.update("UPDATE dsr_requests SET erasure_execute_at = now() + interval '3 days' WHERE id = ?::uuid", id)).as("no approval, no time")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void onlyTheOwnerWithApprovePermissionMayApprove_andAnAccessRequestIsNotErasure() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Asha Rao", phone());
        String id = erasureRequest(c, p);
        String u = UUID.randomUUID().toString().substring(0, 8);
        String viewer = loginAndGetAccessToken(seedStaff(c.t(), seedRole(c.id(), "Viewer " + u, false, new com.nabd.hms.common.ModuleGrant("compliance", true, false, false, false, false, false, false)),
                "erase-v-" + u + "@a.com", phone(), false));
        assertThat(approve(viewer, id, stepUp(viewer, "erasure-approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(preview(viewer, id).getStatusCode()).as("compliance:view may look").isEqualTo(HttpStatus.OK);
        assertThat(row(id)).containsEntry("status", "received");

        ResponseEntity<Map> access = exchange("/v1/privacy/requests", HttpMethod.POST,
                authedJsonBodyWithHeader(c.token(), "X-Unused", null, Map.of("patientId", p.toString(), "type", "access")), Map.class);
        String accessId = (String) access.getBody().get("requestId");
        assertThat(approve(c.token(), accessId, stepUp(c.token(), "erasure-approve:" + accessId), Map.of()).getBody()).containsEntry("code", "INVALID_STATE");
    }

    // ---------------------------------------------------------------- execution

    @Test
    void afterTheNoticeEverythingIsErasedOrRetainedAndThePatientIsTold_andStaffCannotFindThem() throws Exception {
        Clinic c = clinic();
        String phone = phone();
        UUID p = patient(c.id(), "Zorbinella Quimby", phone);
        data(c, p, "B1");
        String id = erasureRequest(c, p);
        Instant at = Instant.parse((String) approveOk(c, id).getBody().get("scheduledFor"));
        assertThat(search(c, "Zorbinella")).as("the list and the registry both find them before").hasSize(2);

        assertThat(job.runFor(c.id(), at.plusSeconds(1))).isEqualTo(1);

        Map<String, Object> r = row(id);
        assertThat(r).containsEntry("status", "completed").containsEntry("erasure_blocked_reason", null);
        assertThat(r.get("details")).isNull();
        assertThat(r.get("erasure_note")).isNull();
        // every module reported done
        assertThat(count("SELECT count(*) FROM erasure_steps WHERE request_id = ?::uuid AND status = 'done'", id)).isEqualTo(13);
        assertThat(count("SELECT count(*) FROM erasure_steps WHERE request_id = ?::uuid AND status <> 'done'", id)).isZero();

        // erased: messaging and waitlist data; de-identified: the patient row; withdrawn: consent
        assertThat(count("SELECT count(*) FROM whatsapp_messages WHERE patient_id = ?", p)).isZero();
        assertThat(count("SELECT count(*) FROM waitlist_entries WHERE patient_id = ?", p)).isZero();
        assertThat(count("SELECT count(*) FROM consents WHERE patient_id = ? AND withdrawn_at IS NULL", p)).isZero();
        Map<String, Object> pr = patientRow(p);
        String ref = (String) pr.get("pseudonymous_ref");
        assertThat(ref).startsWith("ER-").hasSize(13);
        assertThat(pr).containsEntry("name", ref).containsEntry("phone", "").containsEntry("status", "erased").containsEntry("restricted", true);
        assertThat(pr.get("email")).isNull();
        assertThat(pr.get("address")).isNull();
        assertThat(pr.get("erased_at")).isNotNull();
        assertThat(pr.get("dob").toString()).isEqualTo("1990-01-01");
        // retained, restricted: clinical and invoice records
        assertThat(count("SELECT count(*) FROM patient_registry_summary WHERE patient_id = ?", p)).as("the search row with name and phone is gone").isZero();
        assertThat(count("SELECT count(*) FROM clinical_notes WHERE patient_id = ?", p)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM invoices WHERE patient_id = ?", p)).isEqualTo(1);

        // AC5: staff search finds neither the name nor the number
        assertThat(search(c, "Zorbinella")).isEmpty();
        assertThat(search(c, phone)).isEmpty();
        assertThat(search(c, ref)).as("the pseudonymous reference is not a way back in either").isEmpty();

        // AC6: the confirmation says what was erased and what is kept, and for how long
        UUID note = su.queryForObject("SELECT id FROM notification_requests WHERE subject_type = 'dsr_request' AND subject_id = ?::uuid AND purpose = 'erasure_completed'", UUID.class, id);
        HttpHeaders h = new HttpHeaders();
        h.set("X-Internal-Token", INTERNAL_COMMS_TOKEN);
        List<String> params = (List<String>) exchange("/internal/v1/notification-requests/" + note, HttpMethod.GET, new HttpEntity<>(h), Map.class).getBody().get("params");
        assertThat(params.get(1)).contains("clinical records for 3 years").contains("invoices and tax records for the period the law requires");

        // no PHI in the audit row, the step notes or the event
        String all = su.queryForObject("SELECT coalesce(string_agg(after::text, ' '), '') FROM audit_log WHERE entity_id = ?::uuid", String.class, id)
                + su.queryForObject("SELECT coalesce(string_agg(note, ' '), '') FROM dsr_request_events WHERE request_id = ?::uuid", String.class, id)
                + su.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'patient.erasure.completed.v1' AND payload->>'requestId' = ?", String.class, id);
        assertThat(all).doesNotContain("Zorbinella").doesNotContain(phone).doesNotContain("Please erase me");
        Map<String, Object> done = objectMapper.readValue(su.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'patient.erasure.completed.v1' AND payload->>'requestId' = ?", String.class, id), Map.class);
        assertThat((List<String>) done.get("retainedClasses")).contains("clinical", "tax", "audit");
        assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'dsr.erasure_completed' AND entity_id = ?::uuid", id)).isEqualTo(1);

        // running it again changes nothing
        assertThat(job.runFor(c.id(), at.plusSeconds(120))).isZero();
    }

    @Test
    void aFailingModuleKeepsTheRequestInProgressWithTheStepVisible_andTheRetryFinishesIt() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Asha Rao", phone());
        data(c, p, "C1");
        String id = erasureRequest(c, p);
        Instant at = Instant.parse((String) approveOk(c, id).getBody().get("scheduledFor"));
        su.execute("CREATE OR REPLACE FUNCTION plt048_fail() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'plt048 test failure'; END $$");
        su.execute("CREATE TRIGGER plt048_fail BEFORE DELETE ON waitlist_entries FOR EACH ROW EXECUTE FUNCTION plt048_fail()");
        try {
            Instant now = at.plusSeconds(1);
            assertThat(job.runFor(c.id(), now)).isZero();
            assertThat(row(id)).containsEntry("status", "in_progress");
            Map<String, Object> failed = su.queryForMap("SELECT * FROM erasure_steps WHERE request_id = ?::uuid AND status = 'failed'", id);
            assertThat(failed).containsEntry("module", "queue").containsEntry("attempts", 1);
            assertThat((String) failed.get("last_error")).isNotBlank().doesNotContain("plt048 test failure").doesNotContain("Asha");
            assertThat(count("SELECT count(*) FROM erasure_steps WHERE request_id = ?::uuid AND status = 'done'", id)).as("the other modules are done, the patient module waits").isEqualTo(11);
            // nothing half-shown as erased: the patient is still whole
            assertThat(patientRow(p)).containsEntry("name", "Asha Rao").containsEntry("status", "active");
            assertThat(count("SELECT count(*) FROM consents WHERE patient_id = ? AND withdrawn_at IS NULL", p)).isEqualTo(1);
            List<Map<String, Object>> steps = (List<Map<String, Object>>) preview(c.token(), id).getBody().get("steps");
            assertThat(steps).anySatisfy(s -> assertThat(s).containsEntry("module", "queue").containsEntry("status", "failed"));

            // still failing, inside the back-off: it is not tried again yet
            assertThat(job.runFor(c.id(), now.plusSeconds(60))).isZero();
            assertThat(su.queryForObject("SELECT attempts FROM erasure_steps WHERE request_id = ?::uuid AND module = 'queue'", Integer.class, id)).isEqualTo(1);
        } finally {
            su.execute("DROP TRIGGER IF EXISTS plt048_fail ON waitlist_entries");
        }
        // fixed: the same steps run again (idempotent) after the back-off and the request completes
        assertThat(job.runFor(c.id(), at.plus(Duration.ofMinutes(20)))).isEqualTo(1);
        assertThat(row(id)).containsEntry("status", "completed");
        assertThat(count("SELECT count(*) FROM erasure_steps WHERE request_id = ?::uuid AND status = 'done'", id)).isEqualTo(13);
        assertThat(patientRow(p)).containsEntry("status", "erased");
    }

    // ---------------------------------------------------------------- legal hold

    @Test
    void aLegalHoldBlocksTheApproval_thePatientIsToldOnce_andNothingIsErased() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Asha Rao", phone());
        data(c, p, "D1");
        su.update("INSERT INTO legal_holds (tenant_id, scope, patient_id, reason, placed_by) VALUES (?, 'patient', ?, 'court order 12/2026', ?)", c.id(), p, c.owner().id());
        String id = erasureRequest(c, p);

        ResponseEntity<Map> r = approve(c.token(), id, stepUp(c.token(), "erasure-approve:" + id), Map.of());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).containsEntry("code", "LEGAL_HOLD");
        assertThat(r.getBody().toString()).doesNotContain("court order");
        assertThat(row(id)).containsEntry("status", "received").containsEntry("erasure_blocked_reason", "LEGAL_HOLD");
        assertThat(row(id).get("erasure_approved_at")).isNull();
        assertThat(row(id).get("erasure_hold_notified_at")).isNotNull();
        assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'dsr.erasure_blocked' AND entity_id = ?::uuid", id)).isEqualTo(1);

        // asked again: still refused, the patient is not told twice
        assertThat(approve(c.token(), id, stepUp(c.token(), "erasure-approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM notification_requests WHERE purpose = 'erasure_on_hold' AND subject_id = ?::uuid", id)).isEqualTo(1);
        assertThat(preview(c.token(), id).getBody()).containsEntry("blockedReason", "LEGAL_HOLD");
        assertThat(patientRow(p)).containsEntry("name", "Asha Rao");
    }

    @Test
    void aHoldPlacedAfterTheApprovalStopsTheWorker_andReleasingItLetsItFinish() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), "Asha Rao", phone());
        data(c, p, "E1");
        String id = erasureRequest(c, p);
        Instant at = Instant.parse((String) approveOk(c, id).getBody().get("scheduledFor"));
        UUID hold = su.queryForObject("INSERT INTO legal_holds (tenant_id, scope, patient_id, reason, placed_by) VALUES (?, 'patient', ?, 'audit in progress', ?) RETURNING id",
                UUID.class, c.id(), p, c.owner().id());

        assertThat(job.runFor(c.id(), at.plusSeconds(1))).isZero();
        assertThat(row(id)).containsEntry("status", "awaiting_notice").containsEntry("erasure_blocked_reason", "LEGAL_HOLD");
        assertThat(count("SELECT count(*) FROM erasure_steps WHERE request_id = ?::uuid", id)).isZero();
        assertThat(count("SELECT count(*) FROM whatsapp_messages WHERE patient_id = ?", p)).isEqualTo(1);
        assertThat(patientRow(p)).containsEntry("status", "active");
        assertThat(count("SELECT count(*) FROM notification_requests WHERE purpose = 'erasure_on_hold' AND subject_id = ?::uuid", id)).isEqualTo(1);

        su.update("UPDATE legal_holds SET released_at = now(), released_by = ? WHERE id = ?", c.owner().id(), hold);
        assertThat(job.runFor(c.id(), at.plusSeconds(120))).isEqualTo(1);
        assertThat(row(id)).containsEntry("status", "completed").containsEntry("erasure_blocked_reason", null);
        assertThat(patientRow(p)).containsEntry("status", "erased");
    }

    // ---------------------------------------------------------------- another clinic

    @Test
    void anotherClinicCannotSeeApproveOrExecuteTheRequest() throws Exception {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID p = patient(a.id(), "Asha Rao", phone());
        data(a, p, "F1");
        String id = erasureRequest(a, p);
        Instant at = Instant.parse((String) approveOk(a, id).getBody().get("scheduledFor"));

        assertThat(preview(b.token(), id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(approve(b.token(), id, stepUp(b.token(), "erasure-approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // B's worker pass at any time leaves A's request alone; A's own pass runs it
        assertThat(job.runFor(b.id(), at.plusSeconds(5))).isZero();
        assertThat(row(id)).containsEntry("status", "awaiting_notice");
        assertThat(job.runFor(a.id(), at.plusSeconds(5))).isEqualTo(1);

        assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM erasure_steps", Integer.class))).as("RLS: B sees none of A's steps").isZero();
        assertThat(inTenantTx(a.id(), () -> jdbc.queryForObject("SELECT count(*) FROM erasure_steps", Integer.class))).isEqualTo(13);
        assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM legal_holds", Integer.class))).isZero();
    }
}
