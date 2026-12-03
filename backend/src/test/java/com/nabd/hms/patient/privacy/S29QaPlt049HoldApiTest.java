package com.nabd.hms.patient.privacy;

import com.nabd.hms.common.TenantScope;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.patient.internal.privacy.RetentionService;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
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

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** S29 QA t3, PLT-049: hold permissions, input boundaries, cross-tenant, tenant-wide hold and the one-use confirmation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaPlt049HoldApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(2_950_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired TenantScope tenantScope;
    @Autowired RetentionService retention;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9190" + String.format("%08d", SEQ.incrementAndGet());
    }

    private static String tag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")),
                "s29qa049-" + tag() + "@a.com", phone(), false);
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

    private String tokenWith(Clinic c, String role, ModuleGrant... grants) {
        return loginAndGetAccessToken(seedStaff(c.t(), seedRole(c.id(), role, false, grants), "s29qa049-" + tag() + "@a.com", phone(), false));
    }

    private UUID patient(UUID t, int yearsAgo) {
        UUID id = inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,'S29qa Patient',?, DATE '1950-01-01' + ?::int,'other') RETURNING id",
                UUID.class, t, phone(), SEQ.incrementAndGet() % 15000));
        su.update("UPDATE patients SET created_at = now() - make_interval(years => ?) WHERE id = ?", yearsAgo, id);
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

    private ResponseEntity<Map> place(String token, String stepUp, Map<String, Object> body) {
        return exchange("/v1/privacy/legal-holds", HttpMethod.POST, stepUp == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private ResponseEntity<Map> release(String token, Object id, String reason) {
        return exchange("/v1/privacy/legal-holds/" + id + "/release", HttpMethod.POST, authedJsonBody(token, Map.of("reason", reason)), Map.class);
    }

    private int holds(UUID tenant) {
        return su.queryForObject("SELECT count(*) FROM legal_holds WHERE tenant_id = ?", Integer.class, tenant);
    }

    private void confirmed(Runnable body) {
        su.update("UPDATE retention_policies SET confirmed_at = now() WHERE market = 'IN' AND data_class = 'clinical_opd'");
        try {
            body.run();
        } finally {
            su.update("UPDATE retention_policies SET confirmed_at = NULL WHERE market = 'IN' AND data_class = 'clinical_opd'");
        }
    }

    // T3-049-02: view-only compliance can read, never place or release
    @Test
    void complianceViewOnlyCanReadButNeverPlaceOrRelease() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), 1);
        ResponseEntity<Map> placed = place(c.token(), stepUp(c.token(), "legal-hold:" + p), Map.of("scope", "patient", "patientId", p.toString(), "reason", "Regulator request"));
        assertThat(placed.getStatusCode().is2xxSuccessful()).isTrue();
        String viewOnly = tokenWith(c, "Compliance Reader", new ModuleGrant("compliance", true, false, false, false, false, false, false));
        assertThat(exchange("/v1/privacy/legal-holds", HttpMethod.GET, authed(viewOnly), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(place(viewOnly, stepUp(viewOnly, "legal-hold:" + p), Map.of("scope", "patient", "patientId", p.toString(), "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(release(viewOnly, placed.getBody().get("holdId"), "x").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su.queryForObject("SELECT count(*) FROM legal_holds WHERE tenant_id = ? AND released_at IS NULL", Integer.class, c.id())).isEqualTo(1);
    }

    // T3-049-06 / 07: input boundaries and a foreign patient
    @Test
    void placeRefusesBadInputAndAForeignPatient_leavingNoRow() throws Exception {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID mine = patient(a.id(), 1);
        UUID theirs = patient(b.id(), 1);
        String longReason = "r".repeat(501);
        List<Map<String, Object>> bad = List.of(
                Map.of("scope", "patient", "patientId", mine.toString(), "reason", "  "),
                Map.of("scope", "patient", "patientId", mine.toString(), "reason", longReason),
                Map.of("scope", "patient", "reason", "no patient"),
                Map.of("scope", "tenant", "patientId", mine.toString(), "reason", "tenant with patient"),
                Map.of("scope", "PATIENT ", "patientId", mine.toString(), "reason", "case and space"));
        for (Map<String, Object> body : bad) {
            ResponseEntity<Map> r = place(a.token(), stepUp(a.token(), "legal-hold:" + (body.containsKey("patientId") ? mine : "tenant")), body);
            assertThat(r.getStatusCode().is4xxClientError()).as(body.toString() + " -> " + r.getBody()).isTrue();
        }
        assertThat(holds(a.id())).isZero();
        ResponseEntity<Map> foreign = place(a.token(), stepUp(a.token(), "legal-hold:" + theirs), Map.of("scope", "patient", "patientId", theirs.toString(), "reason", "foreign"));
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(holds(a.id()) + holds(b.id())).isZero();
        // a 500-character reason is the boundary and is accepted
        assertThat(place(a.token(), stepUp(a.token(), "legal-hold:" + mine), Map.of("scope", "patient", "patientId", mine.toString(), "reason", "r".repeat(500))).getStatusCode().is2xxSuccessful()).isTrue();
    }

    // T3-049-05: a step-up confirmation authorises one hold only, including across scopes
    @Test
    void oneStepUpNeverPlacesTwoHolds() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), 1);
        String su1 = stepUp(c.token(), "legal-hold:tenant");
        assertThat(place(c.token(), su1, Map.of("scope", "tenant", "reason", "first")).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(place(c.token(), su1, Map.of("scope", "tenant", "reason", "replay")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a tenant-bound step-up cannot be redirected onto a patient hold
        assertThat(place(c.token(), stepUp(c.token(), "legal-hold:tenant"), Map.of("scope", "patient", "patientId", p.toString(), "reason", "redirect")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(holds(c.id())).isEqualTo(1);
    }

    // T3-049-10: a clinic-wide hold stops every notice; releasing resumes
    @Test
    void aTenantHoldStopsEveryRetentionNotice_andReleaseResumes() throws Exception {
        Clinic c = clinic();
        UUID p1 = patient(c.id(), 5);
        UUID p2 = patient(c.id(), 6);
        confirmed(() -> {
            try {
                ResponseEntity<Map> placed = place(c.token(), stepUp(c.token(), "legal-hold:tenant"), Map.of("scope", "tenant", "reason", "Clinic-wide matter"));
                assertThat(placed.getStatusCode().is2xxSuccessful()).isTrue();
                RetentionService.Run run = tenantScope.run(c.id(), () -> retention.runFor(Instant.now()));
                assertThat(run.notices()).isZero();
                assertThat(su.queryForObject("SELECT count(*) FROM dsr_requests WHERE patient_id IN (?, ?)", Integer.class, p1, p2)).isZero();
                assertThat(release(c.token(), placed.getBody().get("holdId"), "closed").getStatusCode().is2xxSuccessful()).isTrue();
                assertThat(tenantScope.run(c.id(), () -> retention.runFor(Instant.now().plusSeconds(5))).notices()).isEqualTo(2);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
