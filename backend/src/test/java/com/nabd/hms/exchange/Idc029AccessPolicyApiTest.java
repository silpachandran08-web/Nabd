package com.nabd.hms.exchange;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-029: facility visibility modes, department overrides, care team, floor rule, step-up/audit/versioning and the simulator. */
class Idc029AccessPolicyApiTest extends ApiTestBase {

    // CLN-005: notes need a registered clinician; every staff member seeded here is one.
    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    @Autowired
    JwtEncoder encoder;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());
    private int dobSeq = 0;

    private record World(SeededTenant tenant, String admin, SeededStaff adminStaff, SeededStaff ortho, SeededStaff cardio,
                         String orthoToken, String cardioToken, UUID orthoDept, UUID cardioDept) {
    }

    private World world() {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff admin = seedStaff(t, role, "adm@a.com", "+919830000001", false);
        // doctors hold clinical access but not setup:edit, so they are not owners (an owner may add anyone to a care team)
        UUID doctorRole = seedRole(t.id(), "Doctor", false, new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false), new ModuleGrant("queue", true, false, false, false, false, false, false));
        SeededStaff ortho = seedStaff(t, doctorRole, "ort@a.com", "+919830000002", false);
        SeededStaff cardio = seedStaff(t, doctorRole, "car@a.com", "+919830000003", false);
        String adminToken = loginAndGetAccessToken(admin);
        UUID od = dept(adminToken, "Orthopaedics");
        UUID cd = dept(adminToken, "Cardiology");
        su.update("UPDATE staff SET department_id = ? WHERE id = ?", od, ortho.id());
        su.update("UPDATE staff SET department_id = ? WHERE id = ?", cd, cardio.id());
        ResponseEntity<List> edge = exchange("/v1/departments/transfers", HttpMethod.POST, authedJsonBody(adminToken, Map.of(
                "edges", List.of(Map.of("fromDepartmentId", od.toString(), "toDepartmentId", cd.toString())))), List.class);
        assertThat(edge.getStatusCode()).isEqualTo(HttpStatus.OK);
        return new World(t, adminToken, admin, ortho, cardio, loginAndGetAccessToken(ortho), loginAndGetAccessToken(cardio), od, cd);
    }

    private UUID dept(String token, String name) {
        return UUID.fromString((String) exchange("/v1/departments", HttpMethod.POST, authedJsonBody(token, Map.of("name", name, "active", true)), Map.class).getBody().get("id"));
    }

    private String patient(String token, String name) {
        String dob = java.time.LocalDate.of(1980, 1, 1).plusDays(dobSeq++).toString();
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", "+9199" + String.format("%08d", 40000000 + dobSeq), "dob", dob, "gender", "female")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        return (String) r.getBody().get("id");
    }

    /** A visit with a written note, checked in to the given doctor's department. */
    private String visit(String token, String patientId, UUID doctor) {
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctor.toString())), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        String q = (String) r.getBody().get("id");
        exchange("/v1/clinical/notes/" + q, HttpMethod.PATCH, authedJsonBody(token, Map.of("assessment", "A", "diagnosis", "D")), Map.class);
        return q;
    }

    private void toConsult(String token, String q) {
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult")) {
            exchange("/v1/queue/" + q + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", s)), Map.class);
        }
    }

    private HttpStatus timeline(String token, String patientId) {
        return (HttpStatus) exchange("/v1/clinical/patients/" + patientId + "/timeline", HttpMethod.GET, authed(token), Map.class).getStatusCode();
    }

    private HttpStatus note(String token, String q) {
        return (HttpStatus) exchange("/v1/clinical/notes/" + q, HttpMethod.GET, authed(token), Map.class).getStatusCode();
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .id(UUID.randomUUID().toString()).subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid"))
                .claim("tenantId", c.get("tenantId")).claim("target", "access-policy");
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> put(String path, String token, String stepUp, String ifMatch, Object body) {
        org.springframework.http.HttpEntity<String> base = stepUp == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body);
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.putAll(base.getHeaders());
        if (ifMatch != null) {
            h.set("If-Match", "\"" + ifMatch + "\"");
        }
        return exchange(path, HttpMethod.PUT, new org.springframework.http.HttpEntity<>(base.getBody(), h), Map.class);
    }

    private ResponseEntity<Map> setMode(World w, String mode, String ifMatch) throws Exception {
        return put("/v1/settings/privacy/access-policy", w.admin(), stepUp(w.admin()), ifMatch, Map.of("visibilityMode", mode,
                "doctorOwnPatientsDefault", true, "breakGlassRoles", List.of("owner"), "breakGlassMinutes", 30,
                "exchangeApproverFallback", "owner", "approvalSlaMinutes", 1440));
    }

    private long version(World w) {
        return ((Number) ((Map) exchange("/v1/settings/privacy/access-policy", HttpMethod.GET, authed(w.admin()), Map.class).getBody().get("policy")).get("policyVersion")).longValue();
    }

    private Map<String, Object> simulate(World w, UUID staff, String patientId) {
        ResponseEntity<Map> r = exchange("/v1/settings/privacy/simulate", HttpMethod.POST, authedJsonBody(w.admin(), Map.of(
                "staffId", staff.toString(), "patientId", patientId)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    // AC1
    @Test
    void sameDeptPlusReferred_deniesOtherDepartment_thenAnOrthoToCardioTransferOpensThatEncounterOnly() {
        World w = world();
        String p = patient(w.admin(), "Pat One");
        String q1 = visit(w.admin(), p, w.ortho().id());
        toConsult(w.admin(), q1);
        UUID orthoOnlyDoctor = w.ortho().id();
        String q2 = visit(w.admin(), p, orthoOnlyDoctor); // second ortho encounter on the same patient
        assertThat(timeline(w.cardioToken(), p)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(note(w.cardioToken(), q1)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(timeline(w.orthoToken(), p)).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> tr = exchange("/v1/queue/" + q1 + "/transfer", HttpMethod.POST, authedJsonBody(w.admin(), Map.of(
                "toDepartmentId", w.cardioDept().toString(), "doctorId", w.cardio().id().toString(), "reason", "other", "reasonNote", "cardiac")), Map.class);
        assertThat(tr.getStatusCode()).as("%s", tr.getBody()).isEqualTo(HttpStatus.OK);

        assertThat(note(w.cardioToken(), q1)).isEqualTo(HttpStatus.OK);
        assertThat(note(w.cardioToken(), q2)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // AC2 + care-team endpoint
    @Test
    void careTeamOnly_onlyExplicitOrDerivedMembersRead() throws Exception {
        World w = world();
        String p = patient(w.admin(), "Pat Two");
        String q = visit(w.admin(), p, w.ortho().id());
        assertThat(setMode(w, "CARE_TEAM_ONLY", "0").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(timeline(w.orthoToken(), p)).as("treating doctor is derived care team").isEqualTo(HttpStatus.OK);
        assertThat(timeline(w.cardioToken(), p)).isEqualTo(HttpStatus.NOT_FOUND);

        // a stranger cannot add themselves; the treating doctor can add the cardiologist
        assertThat(exchange("/v1/clinical/encounters/" + q + "/care-team", HttpMethod.POST, authedJsonBody(w.cardioToken(), Map.of(
                "staffId", w.cardio().id().toString(), "role", "consultant")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(timeline(w.cardioToken(), p)).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> add = exchange("/v1/clinical/encounters/" + q + "/care-team", HttpMethod.POST, authedJsonBody(w.orthoToken(), Map.of(
                "staffId", w.cardio().id().toString(), "role", "consultant")), Map.class);
        assertThat(add.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(timeline(w.cardioToken(), p)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void departmentCells_denyAndAllow() throws Exception {
        World w = world();
        String p = patient(w.admin(), "Pat Three");
        visit(w.admin(), p, w.ortho().id());
        Map<String, String> cell = Map.of("viewerDepartmentId", w.cardioDept().toString(), "sourceDepartmentId", w.orthoDept().toString(), "effect", "allow");
        assertThat(put("/v1/settings/privacy/department-visibility", w.admin(), stepUp(w.admin()), "0", Map.of("cells", List.of(cell))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(timeline(w.cardioToken(), p)).as("allow cell opens ortho to cardio").isEqualTo(HttpStatus.OK);
        Map<String, String> deny = Map.of("viewerDepartmentId", w.orthoDept().toString(), "sourceDepartmentId", w.cardioDept().toString(), "effect", "deny");
        String p2 = patient(w.admin(), "Pat Four");
        visit(w.admin(), p2, w.cardio().id());
        assertThat(timeline(w.orthoToken(), p2)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(put("/v1/settings/privacy/department-visibility", w.admin(), stepUp(w.admin()), "1", Map.of("cells", List.of(deny))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(setMode(w, "ALL_DEPARTMENTS", "2").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(timeline(w.orthoToken(), p2)).as("deny cell beats ALL_DEPARTMENTS").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(timeline(w.cardioToken(), p)).as("cells are replaced as a whole, so the allow is gone but ALL_DEPARTMENTS opens it").isEqualTo(HttpStatus.OK);
    }

    // AC3
    @Test
    void floorRule_sensitiveCategoryCannotBeVisibleToAll() throws Exception {
        World w = world();
        ResponseEntity<Map> r = put("/v1/settings/privacy/sensitive-categories", w.admin(), stepUp(w.admin()), "0",
                Map.of("rules", List.of(Map.of("category", "mental_health", "departmentIds", List.of(), "viewers", "all"))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat((String) r.getBody().get("type")).endsWith("floor-rule");
        assertThat(version(w)).as("nothing applied").isZero();
        ResponseEntity<Map> ok = put("/v1/settings/privacy/sensitive-categories", w.admin(), stepUp(w.admin()), "0",
                Map.of("rules", List.of(Map.of("category", "mental_health", "departmentIds", List.of(w.orthoDept().toString()), "viewers", "care_team"))));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // AC4
    @Test
    void change_needsOneUseStepUp_isAuditedWithBeforeAfter_versioned_andEventPublished() throws Exception {
        World w = world();
        assertThat(setNoStepUp(w).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String su1 = stepUp(w.admin());
        Map<String, Object> body = Map.of("visibilityMode", "CARE_TEAM_ONLY", "doctorOwnPatientsDefault", true, "breakGlassRoles", List.of("owner"),
                "breakGlassMinutes", 30, "exchangeApproverFallback", "owner", "approvalSlaMinutes", 1440);
        assertThat(put("/v1/settings/privacy/access-policy", w.admin(), su1, "0", body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(version(w)).isEqualTo(1);
        assertThat(put("/v1/settings/privacy/access-policy", w.admin(), su1, "1", body).getStatusCode()).as("step-up reuse").isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> stale = put("/v1/settings/privacy/access-policy", w.admin(), stepUp(w.admin()), "0", body);
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
        assertThat((String) stale.getBody().get("type")).endsWith("version-mismatch");

        String audit = su.queryForObject("SELECT before::text || '|' || after::text FROM audit_log WHERE tenant_id = ? AND action = 'organization.access_policy.changed'", String.class, w.tenant().id());
        assertThat(audit).contains("SAME_DEPT_PLUS_REFERRED").contains("CARE_TEAM_ONLY");
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'organization.access_policy.changed.v1'",
                Integer.class, w.tenant().id())).isEqualTo(1);
        // a role without setup:edit cannot read or change it
        UUID none = seedRole(w.tenant().id(), "Nurse", false, new ModuleGrant("queue", true, false, false, false, false, false, false));
        String nurse = loginAndGetAccessToken(seedStaff(w.tenant(), none, "nur@a.com", "+919830000009", false));
        assertThat(exchange("/v1/settings/privacy/access-policy", HttpMethod.GET, authed(nurse), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    private ResponseEntity<Map> setNoStepUp(World w) {
        return put("/v1/settings/privacy/access-policy", w.admin(), null, "0", Map.of("visibilityMode", "CARE_TEAM_ONLY", "doctorOwnPatientsDefault", true,
                "breakGlassRoles", List.of("owner"), "breakGlassMinutes", 30, "exchangeApproverFallback", "owner", "approvalSlaMinutes", 1440));
    }

    // AC5 (+ next request sees the change with no cache flush)
    @Test
    void simulator_returnsDecisionAndPolicyUnderOneSecond_andTracksThePolicyImmediately() throws Exception {
        World w = world();
        String p = patient(w.admin(), "Pat Five");
        visit(w.admin(), p, w.ortho().id());
        simulate(w, w.cardio().id(), p); // warm-up: the first call loads Cedar
        long t0 = System.nanoTime();
        Map<String, Object> deny = simulate(w, w.cardio().id(), p);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ms).as("simulator latency").isLessThan(1000);
        assertThat(deny.get("decision")).isEqualTo("Deny");
        assertThat((List<String>) deny.get("determiningPolicies")).contains("visibility-same-dept");
        assertThat((String) deny.get("explanation")).isNotBlank();
        assertThat(simulate(w, w.ortho().id(), p).get("decision")).isEqualTo("Permit");
        assertThat(setMode(w, "ALL_DEPARTMENTS", "0").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(simulate(w, w.cardio().id(), p).get("decision")).as("next request, no flush").isEqualTo("Permit");
    }

    // RLS: all four tables, cross tenant
    @Test
    void fourTables_areTenantIsolated() {
        World a = world();
        World b = world();
        UUID enc = UUID.randomUUID();
        inTenantTx(a.tenant().id(), () -> {
            jdbc.update("INSERT INTO facility_access_policies (tenant_id) VALUES (?)", a.tenant().id());
            jdbc.update("INSERT INTO department_visibility_overrides (tenant_id, viewer_department_id, source_department_id, effect) VALUES (?,?,?, 'deny')",
                    a.tenant().id(), a.cardioDept(), a.orthoDept());
            jdbc.update("INSERT INTO sensitive_category_rules (tenant_id, category, viewers, department_ids) VALUES (?, 'hiv_sti', 'care_team', '{}')", a.tenant().id());
        });
        su.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?, 'X', '+919000000077', '1991-01-01', 'other')", enc, a.tenant().id());
        su.update("INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) VALUES (?,?,?,?,?, DATE '2026-01-05', 1, 'completed')",
                enc, a.tenant().id(), enc, a.ortho().id(), a.orthoDept());
        inTenantTx(a.tenant().id(), () -> jdbc.update("INSERT INTO care_team_members (tenant_id, encounter_id, staff_id, role, added_by) VALUES (?,?,?,?,?)",
                a.tenant().id(), enc, a.cardio().id(), "consultant", a.ortho().id()));
        for (String table : List.of("facility_access_policies", "department_visibility_overrides", "sensitive_category_rules", "care_team_members")) {
            assertThat(inTenantTx(a.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))).as("own " + table).isEqualTo(1);
            assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))).as("other " + table).isZero();
        }
        // WITH CHECK: tenant B cannot write a row for tenant A
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> inTenantTx(b.tenant().id(), () ->
                jdbc.update("INSERT INTO sensitive_category_rules (tenant_id, category, viewers, department_ids) VALUES (?, 'genetic', 'care_team', '{}')", a.tenant().id())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
}
