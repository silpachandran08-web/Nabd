package com.nabd.hms.qa;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A for CLN-013: permissions, tenant isolation, replay, validation, PHI in events/audit, boundaries. Cases R1-R10 in auto-w8-qa-a-testcases.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW8QaAReferralApiTest extends ApiTestBase {

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private static final String NAME = "Qaref Patient";
    private static final String REASON = "Exertional chest tightness";

    private record Ctx(SeededTenant tenant, UUID roleId, String token, String entryId, String patientId, SeededStaff doctor, SeededStaff cardiologist,
                       UUID cardiology, JdbcTemplate admin) {
    }

    private int n = 0;

    private Ctx seed(boolean cardiologistOnDuty) {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        int k = ++n;
        SeededStaff doc = seedStaff(tenant, roleId, "qa-gp" + k + "@a.com", "+91960008" + (1000 + k), false);
        SeededStaff cardio = seedStaff(tenant, roleId, "qa-cardio" + k + "@a.com", "+91960009" + (1000 + k), false);
        String token = loginAndGetAccessToken(doc);
        JdbcTemplate admin = new JdbcTemplate(superuserDataSource());
        UUID cardiology = UUID.randomUUID();
        admin.update("INSERT INTO departments (id, tenant_id, name) VALUES (?,?,'Cardiology')", cardiology, tenant.id());
        admin.update("UPDATE staff SET department_id = ? WHERE id = ?", cardiology, cardio.id());
        int dow = LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7;
        exchange("/v1/doctors/" + doc.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", dow, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        if (cardiologistOnDuty) {
            assertThat(exchange("/v1/doctors/" + cardio.id() + "/session/start", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        }
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", NAME, "phone", "+91999980" + (1000 + k), "dob", "1985-05-05", "gender", "female")), Map.class).getBody().get("id");
        String entryId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        return new Ctx(tenant, roleId, token, entryId, patientId, doc, cardio, cardiology, admin);
    }

    private ResponseEntity<Map> refer(Ctx c, String token, Map<String, Object> body) {
        return exchange("/v1/clinical/visits/" + c.entryId() + "/referrals", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private Map<String, Object> body(Ctx c, String when, String reason) {
        Map<String, Object> m = new HashMap<>();
        m.put("toDepartmentId", c.cardiology().toString());
        m.put("when", when);
        m.put("reason", reason);
        return m;
    }

    private String tokenFor(SeededTenant t, String label, ModuleGrant... grants) {
        UUID role = seedRole(t.id(), label, false, grants);
        return loginAndGetAccessToken(seedStaff(t, role, label.toLowerCase() + (++n) + "@a.com", "+91960007" + (2000 + n), false));
    }

    private int count(Ctx c, String sql, Object... args) {
        Object[] a = new Object[args.length + 1];
        a[0] = c.tenant().id();
        System.arraycopy(args, 0, a, 1, args.length);
        return c.admin().queryForObject(sql, Integer.class, a);
    }

    @Test
    void r1UnauthenticatedIs401() {
        Ctx c = seed(true);
        ResponseEntity<Map> r = exchange("/v1/clinical/visits/" + c.entryId() + "/referrals", HttpMethod.POST,
                jsonBody(body(c, "later", REASON)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/clinical/referrals/pending", HttpMethod.GET, null, Object.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void r2r3PermissionDenialIs403AndLeavesNothing() {
        Ctx c = seed(true);
        String viewOnly = tokenFor(c.tenant(), "ClinView", new ModuleGrant("clinical", true, false, false, false, false, false, false),
                new ModuleGrant("queue", true, false, false, false, false, false, false));
        assertThat(refer(c, viewOnly, body(c, "later", REASON)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a clinician with edit but who is neither the visit's doctor nor an approver
        String otherEdit = tokenFor(c.tenant(), "OtherEdit", new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("queue", true, false, false, false, false, false, false));
        ResponseEntity<Map> r = refer(c, otherEdit, body(c, "later", REASON));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // pending list needs queue:create; referral-in needs clinical:view
        String queueView = tokenFor(c.tenant(), "QueueViewOnly", new ModuleGrant("queue", true, false, false, false, false, false, false));
        assertThat(exchange("/v1/clinical/referrals/pending", HttpMethod.GET, authed(queueView), Object.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/clinical/visits/" + c.entryId() + "/referral-in", HttpMethod.GET, authed(queueView), Object.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(c, "SELECT count(*) FROM referrals WHERE tenant_id = ?")).isZero();
        assertThat(count(c, "SELECT count(*) FROM clinical_documents WHERE tenant_id = ?")).isZero();
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical.referral.created'")).isZero();
    }

    @Test
    void r4AnotherClinicCannotReadReferOrUseOurDepartment() {
        Ctx c = seed(true);
        assertThat(refer(c, c.token(), body(c, "today", REASON)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Ctx other = seed(true);
        // their token against our visit
        assertThat(refer(c, other.token(), body(c, "later", REASON)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/clinical/visits/" + c.entryId() + "/referral-in", HttpMethod.GET, authed(other.token()), Object.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // our department id used on their own visit
        assertThat(refer(other, other.token(), body(c, "later", REASON)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // later referral of ours must not show in their pending list
        assertThat(refer(c, c.token(), body(c, "later", REASON)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<?> theirs = exchange("/v1/clinical/referrals/pending", HttpMethod.GET, authed(other.token()), List.class).getBody();
        assertThat(theirs).isEmpty();
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM referrals WHERE tenant_id = ?", Integer.class, c.tenant().id()))).isZero();
    }

    @Test
    void r5ReplayWithTheSameKeyRunsOnceAndAReusedKeyWithAnotherBodyIs422() {
        Ctx c = seed(true);
        String key = UUID.randomUUID().toString();
        String path = "/v1/clinical/visits/" + c.entryId() + "/referrals";
        ResponseEntity<Map> a = exchange(path, HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body(c, "today", REASON)), Map.class);
        ResponseEntity<Map> b = exchange(path, HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body(c, "today", REASON)), Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("referralId")).isEqualTo(a.getBody().get("referralId"));
        assertThat(count(c, "SELECT count(*) FROM referrals WHERE tenant_id = ?")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM clinical_documents WHERE tenant_id = ? AND doc_type = 'referral'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND source = 'referral'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'clinical.referral.created.v1'")).isEqualTo(1);
        ResponseEntity<Map> reused = exchange(path, HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body(c, "later", "Different")), Map.class);
        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(count(c, "SELECT count(*) FROM referrals WHERE tenant_id = ?")).isEqualTo(1);
    }

    @Test
    void r6ValidationIs400NeverA500() {
        Ctx c = seed(true);
        Map<String, Object> m = body(c, "later", null);
        assertThat(refer(c, c.token(), m).getStatusCode()).as("reason null").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refer(c, c.token(), body(c, "later", "")).getStatusCode()).as("reason empty").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refer(c, c.token(), body(c, "later", "x".repeat(4001))).getStatusCode()).as("reason 4001").isEqualTo(HttpStatus.BAD_REQUEST);
        m = body(c, "later", REASON);
        m.put("urgency", "high");
        assertThat(refer(c, c.token(), m).getStatusCode()).as("urgency").isEqualTo(HttpStatus.BAD_REQUEST);
        m = body(c, null, REASON);
        assertThat(refer(c, c.token(), m).getStatusCode()).as("when null").isEqualTo(HttpStatus.BAD_REQUEST);
        m = body(c, "later", REASON);
        m.remove("toDepartmentId");
        assertThat(refer(c, c.token(), m).getStatusCode()).as("dept missing").isEqualTo(HttpStatus.BAD_REQUEST);
        m.put("toDepartmentId", "not-a-uuid");
        assertThat(refer(c, c.token(), m).getStatusCode()).as("dept bad uuid").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/clinical/visits/not-a-uuid/referrals", HttpMethod.POST, authedJsonBody(c.token(), body(c, "later", REASON)), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count(c, "SELECT count(*) FROM referrals WHERE tenant_id = ?")).isZero();
    }

    @Test
    void r6bLaterWithAnUnknownOrForeignDoctorIsRejectedNotStored() {
        Ctx c = seed(false);
        Ctx other = seed(false);
        for (UUID bogus : new UUID[]{UUID.randomUUID(), other.doctor().id()}) {
            Map<String, Object> m = body(c, "later", REASON);
            m.put("toDoctorId", bogus.toString());
            ResponseEntity<Map> r = refer(c, c.token(), m);
            assertThat(r.getStatusCode().value()).as("later + doctor %s -> %s", bogus, r.getBody()).isIn(400, 404, 409);
        }
        assertThat(count(c, "SELECT count(*) FROM referrals WHERE tenant_id = ? AND to_doctor_id IS NOT NULL")).as("no referral stored with a doctor outside the clinic").isZero();
    }

    @Test
    void r7NoPatientIdentityOrReasonInEventSubjectEventDataOrAudit() {
        Ctx c = seed(true);
        assertThat(refer(c, c.token(), body(c, "today", REASON)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(refer(c, c.token(), body(c, "later", REASON)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<String> envs = c.admin().queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'clinical.referral.created.v1'", String.class, c.tenant().id());
        assertThat(envs).hasSize(2);
        for (String e : envs) {
            assertThat(e).doesNotContain(c.patientId()).doesNotContain(NAME).doesNotContain("Exertional");
        }
        List<String> audits = c.admin().queryForList("SELECT coalesce(after::text,'') || coalesce(before::text,'') FROM audit_log WHERE tenant_id = ? AND action = 'clinical.referral.created'", String.class, c.tenant().id());
        assertThat(audits).hasSize(2);
        for (String a : audits) {
            assertThat(a).doesNotContain(NAME).doesNotContain("Exertional");
        }
    }

    @Test
    void r8BoundaryReasonOf4000CharsAcceptedAndWhitespaceStripped() {
        Ctx c = seed(false);
        ResponseEntity<Map> r = refer(c, c.token(), body(c, "later", "y".repeat(4000)));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> r2 = refer(c, c.token(), body(c, "later", "   padded reason   "));
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(c.admin().queryForObject("SELECT reason FROM referrals WHERE id = ?::uuid", String.class, r2.getBody().get("referralId"))).isEqualTo("padded reason");
        assertThat(c.admin().queryForObject("SELECT length(reason) FROM referrals WHERE id = ?::uuid", Integer.class, r.getBody().get("referralId"))).isEqualTo(4000);
    }

    @Test
    void r9TodayWithADoctorNotOnDutyIs409AndLeavesNothing() {
        Ctx c = seed(true);
        Map<String, Object> m = body(c, "today", REASON);
        m.put("toDoctorId", c.doctor().id().toString()); // the GP is not in Cardiology and has no duty row there
        ResponseEntity<Map> r = refer(c, c.token(), m);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("NO_DOCTOR_ON_DUTY");
        assertThat(count(c, "SELECT count(*) FROM referrals WHERE tenant_id = ?")).isZero();
        assertThat(count(c, "SELECT count(*) FROM clinical_documents WHERE tenant_id = ?")).isZero();
    }

    @Test
    void r10ReferralInOnAnUnknownVisitIs404() {
        Ctx c = seed(true);
        assertThat(exchange("/v1/clinical/visits/" + UUID.randomUUID() + "/referral-in", HttpMethod.GET, authed(c.token()), Object.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
