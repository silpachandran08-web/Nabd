package com.nabd.hms.exchange;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** S29 QA t3, IDC-029: policy really denies outside doctors on every clinical read, step-up and If-Match are enforced, input is validated. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaIdc029ApiTest extends ApiTestBase {

    private static final String MARK = "S29QAMARKER";

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    @Autowired JwtEncoder encoder;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());
    private int seq = 0;

    private record World(SeededTenant tenant, String admin, SeededStaff ortho, SeededStaff cardio, String orthoToken, String cardioToken, UUID orthoDept, UUID cardioDept) {
    }

    private static String tag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private World world() {
        SeededTenant t = seedTenant();
        SeededStaff admin = seedStaff(t, seedFullAccessRole(t.id()), "adm" + tag() + "@a.com", "+9198" + (30000000 + (int) (Math.random() * 8000000)), false);
        UUID doctorRole = seedRole(t.id(), "Doctor", false, new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false), new ModuleGrant("queue", true, false, false, false, false, false, false));
        SeededStaff ortho = seedStaff(t, doctorRole, "ort" + tag() + "@a.com", "+9198" + (40000000 + (int) (Math.random() * 8000000)), false);
        SeededStaff cardio = seedStaff(t, doctorRole, "car" + tag() + "@a.com", "+9198" + (50000000 + (int) (Math.random() * 8000000)), false);
        String at = loginAndGetAccessToken(admin);
        UUID od = dept(at, "Ortho" + tag());
        UUID cd = dept(at, "Cardio" + tag());
        su.update("UPDATE staff SET department_id = ? WHERE id = ?", od, ortho.id());
        su.update("UPDATE staff SET department_id = ? WHERE id = ?", cd, cardio.id());
        return new World(t, at, ortho, cardio, loginAndGetAccessToken(ortho), loginAndGetAccessToken(cardio), od, cd);
    }

    private UUID dept(String token, String name) {
        return UUID.fromString((String) exchange("/v1/departments", HttpMethod.POST, authedJsonBody(token, Map.of("name", name, "active", true)), Map.class).getBody().get("id"));
    }

    private String patient(String token) {
        String dob = LocalDate.of(1960, 1, 1).plusDays(seq++ * 7L + (long) (Math.random() * 6)).toString();
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Pat " + tag(),
                "phone", "+9199" + (60000000 + (int) (Math.random() * 9000000)), "dob", dob, "gender", "female")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        return (String) r.getBody().get("id");
    }

    private String visit(String token, String patientId, UUID doctor) {
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patientId, "doctorId", doctor.toString())), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        String q = (String) r.getBody().get("id");
        exchange("/v1/clinical/notes/" + q, HttpMethod.PATCH, authedJsonBody(token, Map.of("assessment", MARK, "diagnosis", MARK)), Map.class);
        return q;
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .id(UUID.randomUUID().toString()).subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid"))
                .claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> put(String path, String token, String stepUp, String ifMatch, Object body) {
        HttpEntity<String> base = stepUp == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body);
        HttpHeaders h = new HttpHeaders();
        h.putAll(base.getHeaders());
        if (ifMatch != null) {
            h.set("If-Match", "\"" + ifMatch + "\"");
        }
        return exchange(path, HttpMethod.PUT, new HttpEntity<>(base.getBody(), h), Map.class);
    }

    private Map<String, Object> policy(String mode) {
        return Map.of("visibilityMode", mode, "doctorOwnPatientsDefault", true, "breakGlassRoles", List.of("owner"), "breakGlassMinutes", 30,
                "exchangeApproverFallback", "owner", "approvalSlaMinutes", 1440);
    }

    private long version(World w) {
        return ((Number) ((Map) exchange("/v1/settings/privacy/access-policy", HttpMethod.GET, authed(w.admin()), Map.class).getBody().get("policy")).get("policyVersion")).longValue();
    }

    private String mode(World w) {
        return (String) ((Map) exchange("/v1/settings/privacy/access-policy", HttpMethod.GET, authed(w.admin()), Map.class).getBody().get("policy")).get("visibilityMode");
    }

    // T3-029-05: a missing If-Match must not be a silent last-write-wins
    @Test
    void putWithoutIfMatchIsRefused() throws Exception {
        World w = world();
        ResponseEntity<Map> r = put("/v1/settings/privacy/access-policy", w.admin(), stepUp(w.admin(), "access-policy"), null, policy("CARE_TEAM_ONLY"));
        assertThat(r.getStatusCode().value()).as("PUT without If-Match -> " + r.getBody()).isIn(400, 412, 428);
        assertThat(version(w)).as("nothing applied").isZero();
    }

    // T3-029-06 / 07: step-up wrong target, garbage, missing; stale If-Match leaves nothing applied
    @Test
    void stepUpMustBeTheRightTargetAndRealAndTheStaleVersionAppliesNothing() throws Exception {
        World w = world();
        String path = "/v1/settings/privacy/access-policy";
        assertThat(put(path, w.admin(), stepUp(w.admin(), "offboarding"), "0", policy("CARE_TEAM_ONLY")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(path, w.admin(), "not.a.jwt", "0", policy("CARE_TEAM_ONLY")).getStatusCode().is4xxClientError()).isTrue();
        assertThat(put(path, w.admin(), null, "0", policy("CARE_TEAM_ONLY")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a step-up minted for another staff member is not accepted
        World other = world();
        assertThat(put(path, w.admin(), stepUp(other.admin(), "access-policy"), "0", policy("CARE_TEAM_ONLY")).getStatusCode().is4xxClientError()).isTrue();
        assertThat(version(w)).isZero();
        assertThat(mode(w)).isEqualTo("SAME_DEPT_PLUS_REFERRED");
        assertThat(put(path, w.admin(), stepUp(w.admin(), "access-policy"), "7", policy("CARE_TEAM_ONLY")).getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
        assertThat(version(w)).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'organization.access_policy.changed'", Integer.class, w.tenant().id())).isZero();
    }

    // T3-029-08: invalid values are 4xx and never applied
    @Test
    void invalidPolicyValuesAreRefused() throws Exception {
        World w = world();
        String path = "/v1/settings/privacy/access-policy";
        List<Map<String, Object>> bad = new ArrayList<>();
        bad.add(policy("EVERYTHING"));
        bad.add(Map.of("visibilityMode", "CARE_TEAM_ONLY", "doctorOwnPatientsDefault", true, "breakGlassRoles", List.of("owner"), "breakGlassMinutes", -5,
                "exchangeApproverFallback", "owner", "approvalSlaMinutes", 1440));
        bad.add(Map.of("visibilityMode", "CARE_TEAM_ONLY", "doctorOwnPatientsDefault", true, "breakGlassRoles", List.of("owner"), "breakGlassMinutes", 30,
                "exchangeApproverFallback", "owner", "approvalSlaMinutes", 0));
        bad.add(Map.of("visibilityMode", "CARE_TEAM_ONLY", "doctorOwnPatientsDefault", true, "breakGlassRoles", List.of("owner"), "breakGlassMinutes", 99999999,
                "exchangeApproverFallback", "owner", "approvalSlaMinutes", 1440));
        for (Map<String, Object> b : bad) {
            ResponseEntity<Map> r = put(path, w.admin(), stepUp(w.admin(), "access-policy"), "0", b);
            assertThat(r.getStatusCode().is4xxClientError()).as(b + " -> " + r.getStatusCode() + " " + r.getBody()).isTrue();
        }
        assertThat(version(w)).isZero();
        // a department-visibility cell naming another tenant's department is refused
        World other = world();
        ResponseEntity<Map> cell = put("/v1/settings/privacy/department-visibility", w.admin(), stepUp(w.admin(), "access-policy"), "0", Map.of("cells", List.of(
                Map.of("viewerDepartmentId", other.cardioDept().toString(), "sourceDepartmentId", w.orthoDept().toString(), "effect", "allow"))));
        assertThat(cell.getStatusCode().is4xxClientError()).as("foreign department cell -> " + cell.getBody()).isTrue();
    }

    // T3-029-09: a doctor without setup:edit cannot read, change or simulate
    @Test
    void doctorWithoutSetupEditIsRefusedEverywhere() throws Exception {
        World w = world();
        String p = patient(w.admin());
        for (String path : List.of("/v1/settings/privacy/access-policy")) {
            assertThat(exchange(path, HttpMethod.GET, authed(w.orthoToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(put("/v1/settings/privacy/access-policy", w.orthoToken(), stepUp(w.orthoToken(), "access-policy"), "0", policy("ALL_DEPARTMENTS")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put("/v1/settings/privacy/department-visibility", w.orthoToken(), stepUp(w.orthoToken(), "access-policy"), "0", Map.of("cells", List.of())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put("/v1/settings/privacy/sensitive-categories", w.orthoToken(), stepUp(w.orthoToken(), "access-policy"), "0", Map.of("rules", List.of())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/settings/privacy/simulate", HttpMethod.POST, authedJsonBody(w.orthoToken(), Map.of("staffId", w.cardio().id().toString(), "patientId", p)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(version(w)).isZero();
    }

    // T3-029-01..04: under CARE_TEAM_ONLY and SAME_DEPT an outside doctor reads none of the patient's clinical data
    @Test
    void outsideDoctorIsDeniedOnEveryClinicalRead_underBothStrictModes() throws Exception {
        World w = world();
        String p = patient(w.admin());
        String q = visit(w.admin(), p, w.ortho().id());
        List<String> failures = new ArrayList<>();
        for (String mode : List.of("SAME_DEPT_PLUS_REFERRED", "CARE_TEAM_ONLY")) {
            long v = version(w);
            ResponseEntity<Map> set = put("/v1/settings/privacy/access-policy", w.admin(), stepUp(w.admin(), "access-policy"), String.valueOf(v), policy(mode));
            assertThat(set.getStatusCode()).as(mode + " -> " + set.getBody()).isEqualTo(HttpStatus.OK);
            // sanity: the treating doctor still reads
            assertThat(exchange("/v1/clinical/patients/" + p + "/timeline", HttpMethod.GET, authed(w.orthoToken()), String.class).getStatusCode()).as(mode + " treating doctor").isEqualTo(HttpStatus.OK);
            for (String path : List.of("/v1/clinical/patients/" + p + "/timeline", "/v1/clinical/notes/" + q, "/v1/clinical/prescriptions/" + q,
                    "/v1/clinical/prescriptions/" + q + "/pdf", "/v1/clinical/prescriptions/" + q + "/print-header",
                    "/v1/clinical/patients/" + p + "/prescriptions", "/v1/clinical/patients/" + p + "/active-medicines",
                    "/v1/clinical/patients/" + p + "/allergies", "/v1/clinical/patients/" + p + "/allergies/history", "/v1/clinical/patients/" + p + "/conditions",
                    "/v1/clinical/patients/" + p + "/pregnancy-status", "/v1/clinical/vitals/" + q, "/v1/clinical/visits/" + q + "/summary",
                    "/v1/clinical/visits/" + q + "/attachments")) {
                ResponseEntity<String> r = exchange(path, HttpMethod.GET, authed(w.cardioToken()), String.class);
                String body = r.getBody() == null ? "" : r.getBody();
                if (r.getStatusCode().is2xxSuccessful() && (body.contains(MARK) || body.contains(p) || body.contains(q))) {
                    failures.add(mode + " " + path + " -> " + r.getStatusCode().value());
                }
            }
        }
        assertThat(failures).as("outside doctor reached the patient's data").isEmpty();
    }

    // T3-029-11..13: care-team add input checks
    @Test
    void careTeamAddRefusesUnknownInactiveAndForeignStaff() {
        World w = world();
        World other = world();
        String p = patient(w.admin());
        String q = visit(w.admin(), p, w.ortho().id());
        String path = "/v1/clinical/encounters/" + q + "/care-team";
        UUID inactive = seedStaff(w.tenant(), seedRole(w.tenant().id(), "Gone", false, new ModuleGrant("queue", true, false, false, false, false, false, false)),
                "gone" + tag() + "@a.com", "+9198" + (20000000 + (int) (Math.random() * 8000000)), false).id();
        su.update("UPDATE staff SET status = 'suspended' WHERE id = ?", inactive);
        for (UUID id : List.of(UUID.randomUUID(), inactive, other.cardio().id())) {
            ResponseEntity<Map> r = exchange(path, HttpMethod.POST, authedJsonBody(w.orthoToken(), Map.of("staffId", id.toString(), "role", "consultant")), Map.class);
            assertThat(r.getStatusCode().is4xxClientError()).as(id + " -> " + r.getBody()).isTrue();
        }
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(w.orthoToken(), Map.of("staffId", w.cardio().id().toString(), "role", "")), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(w.orthoToken(), Map.of("staffId", w.cardio().id().toString(), "role", "x".repeat(41))), Map.class).getStatusCode().is4xxClientError()).isTrue();
        // a care-team add on another tenant's encounter is a 404
        assertThat(exchange("/v1/clinical/encounters/" + q + "/care-team", HttpMethod.POST, authedJsonBody(other.orthoToken(), Map.of("staffId", other.cardio().id().toString(), "role", "consultant")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su.queryForObject("SELECT count(*) FROM care_team_members WHERE tenant_id IN (?, ?)", Integer.class, w.tenant().id(), other.tenant().id())).isZero();
    }

    // T3-029-14: the simulator never takes another tenant's staff or patient
    @Test
    void simulatorRefusesForeignIds() {
        World w = world();
        World other = world();
        String mine = patient(w.admin());
        String theirs = patient(other.admin());
        // a foreign patient may answer Deny (floor-patient-missing) or 4xx, but never Permit and never 5xx
        ResponseEntity<Map> fp = exchange("/v1/settings/privacy/simulate", HttpMethod.POST, authedJsonBody(w.admin(), Map.of("staffId", w.cardio().id().toString(), "patientId", theirs)), Map.class);
        assertThat(fp.getStatusCode().is5xxServerError()).as("foreign patient -> " + fp.getBody()).isFalse();
        assertThat(String.valueOf(fp.getBody())).as("foreign patient must not Permit").doesNotContain("Permit");
        // a foreign staff member is a 4xx (T3-BUG: currently 500 UnexpectedRollbackException)
        ResponseEntity<Map> fs = exchange("/v1/settings/privacy/simulate", HttpMethod.POST, authedJsonBody(w.admin(), Map.of("staffId", other.cardio().id().toString(), "patientId", mine)), Map.class);
        assertThat(fs.getStatusCode().is4xxClientError()).as("foreign staff -> " + fs.getBody()).isTrue();
    }
}
