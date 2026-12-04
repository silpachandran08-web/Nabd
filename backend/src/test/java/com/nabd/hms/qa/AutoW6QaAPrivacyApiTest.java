package com.nabd.hms.qa;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Assumptions;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 6 QA-A, IDC-025: auth, step-up, validation, escaping on the public page, 404 not 500, metric edge cases, region, go-live blocker. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW6QaAPrivacyApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 800_000);
    @Autowired JwtEncoder encoder;

    private record Clinic(SeededTenant tenant, SeededStaff owner, String token, String viewOnlyToken, String noGrantToken, SeededStaff second, String secondToken) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + SEQ.incrementAndGet() + "@w6p.test", phone(), false);
        SeededStaff second = seedStaff(t, owner.roleId(), "sec" + SEQ.incrementAndGet() + "@w6p.test", phone(), false);
        SeededStaff view = seedStaff(t, seedRole(t.id(), "SetupView", false, new ModuleGrant("setup", true, false, false, false, false, false, false)), "v" + SEQ.incrementAndGet() + "@w6p.test", phone(), false);
        SeededStaff none = seedStaff(t, seedRole(t.id(), "Nothing", false, new ModuleGrant("billing", true, false, false, false, false, false, false)), "z" + SEQ.incrementAndGet() + "@w6p.test", phone(), false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner), loginAndGetAccessToken(view), loginAndGetAccessToken(none), second, loginAndGetAccessToken(second));
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId"));
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> put(String token, String stepUpToken, Object body) {
        return exchange("/v1/settings/privacy/grievance-contact", HttpMethod.PUT, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUpToken, body), Map.class);
    }

    private Map<String, Object> officer(String name) {
        return Map.of("name", name, "email", "g@clinic.example", "phone", "+911234567890");
    }

    private ResponseEntity<Map> metricsRaw(String token, String qs) {
        return exchange("/v1/settings/privacy/metrics" + qs, HttpMethod.GET, authed(token), Map.class);
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID patient(Clinic c) {
        UUID p = UUID.randomUUID();
        inTenantTx(c.tenant().id(), () -> jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?,?,?,'1990-01-01','female')",
                p, c.tenant().id(), "Quillworth Pat" + SEQ.incrementAndGet(), phone()));
        return p;
    }

    @Test
    void p1_p2_p3_authAndStepUp() throws Exception {
        Clinic c = clinic();
        assertThat(exchange("/v1/settings/privacy/metrics", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/settings/privacy/grievance-contact", HttpMethod.PUT, jsonBody(officer("A")), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(metricsRaw(c.noGrantToken(), "").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(c.noGrantToken(), stepUp(c.noGrantToken()), officer("A")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(metricsRaw(c.viewOnlyToken(), "").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put(c.viewOnlyToken(), stepUp(c.viewOnlyToken()), officer("A")).getStatusCode()).as("setup:view cannot edit").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(metricsRaw(c.token(), "").getBody()).containsEntry("grievanceContactMissing", true);

        assertThat(put(c.token(), stepUp(c.secondToken()), officer("A")).getStatusCode()).as("another staff member's step-up token").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(c.token(), "garbage.token.value", officer("A")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(c.token(), c.token(), officer("A")).getStatusCode()).as("an access token is not a step-up token").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(metricsRaw(c.token(), "").getBody()).as("refusals changed nothing").containsEntry("grievanceContactMissing", true);

        String su1 = stepUp(c.token());
        assertThat(put(c.token(), su1, officer("Dr One")).getStatusCode()).isEqualTo(HttpStatus.OK);
        // replay: record what happens (older step-up gates are time-boxed, not single use)
        ResponseEntity<Map> replay = put(c.token(), su1, officer("Dr Replay"));
        System.out.println("QA-NOTE P3 replay of a used step-up token -> " + replay.getStatusCode());
    }

    @Test
    void p4_validation() throws Exception {
        Clinic c = clinic();
        String s = stepUp(c.token());
        assertThat(put(c.token(), s, officer("  ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), s, officer("N".repeat(201))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), s, Map.of("name", "A", "email", "a@b.c", "phone", "1".repeat(41))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), s, Map.of("name", "A", "email", "no-domain@")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), s, Map.of("name", "A")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c.token(), s, Map.of("name", "A", "email", "a@clinic.example", "facilityId", "not-a-uuid")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/settings/privacy/grievance-contact", HttpMethod.PUT, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", s, "{bad"), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(put(c.token(), s, Map.of("name", "N".repeat(200), "email", "a@clinic.example", "phone", "1".repeat(40))).getStatusCode()).as("boundary 200/40").isEqualTo(HttpStatus.OK);
        assertThat(metricsRaw(c.token(), "").getBody()).containsEntry("grievanceContactMissing", false);
    }

    @Test
    void p5_p6_p7_p8_publicPageEscapesIsNeverA500AndHoldsNoPatientData() throws Exception {
        Clinic c = clinic();
        Clinic fresh = clinic(); // never saved a contact: no notice yet
        UUID pat = patient(c);
        assertThat(put(c.token(), stepUp(c.token()), Map.of("name", "<script>alert(1)</script>", "email", "x@clinic.example", "phone", "\"><img src=x onerror=1>")).getStatusCode()).isEqualTo(HttpStatus.OK);
        String slug = c.tenant().slug();
        ResponseEntity<String> r = http.getForEntity(url("/v1/public/notices/" + slug), String.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).contains("&lt;script&gt;alert(1)&lt;/script&gt;").doesNotContain("<script>alert").doesNotContain("<img src=x").doesNotContain("Quillworth");
        assertThat(r.getHeaders().getFirst("X-Content-Type-Options")).as("nosniff header on a public HTML page").isNotNull();

        assertThat(http.getForEntity(url("/v1/public/notices/" + slug.toUpperCase()), String.class).getStatusCode()).as("slug is case-insensitive").isEqualTo(HttpStatus.OK);
        for (String bad : List.of("%27%20OR%201%3D1--", "x".repeat(81), "..%2F..%2Fetc", "%00", "nosuchclinic")) {
            ResponseEntity<String> b = http.getForEntity(url("/v1/public/notices/" + bad), String.class);
            assertThat(b.getStatusCode().value()).as("slug %s", bad).isBetween(400, 404);
        }
        for (String lang : List.of("", "en%22%3E%3Cscript%3E", "toolonglanguagecode", "xx")) {
            ResponseEntity<String> b = http.getForEntity(url("/v1/public/notices/" + slug + "?lang=" + lang), String.class);
            assertThat(b.getStatusCode().value()).as("lang %s", lang).isIn(200, 404);
            if (b.getStatusCode().value() == 200) assertThat(b.getBody()).doesNotContain("<script>");
        }
        assertThat(http.getForEntity(url("/v1/public/notices/" + fresh.tenant().slug()), String.class).getStatusCode()).as("clinic with no notice").isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(http.getForEntity(url("/v1/public/notices/" + slug + "/1?lang=en"), String.class).getStatusCode()).as("history link target").isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity(url("/v1/public/notices/" + slug + "/999"), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.getForEntity(url("/v1/public/notices/" + fresh.tenant().slug() + "/1?lang=en"), String.class).getStatusCode()).as("version 1 of a clinic that has none").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void p9_p10_metricsEdgeCases() throws Exception {
        Clinic c = clinic();
        Map<String, Object> m0 = metricsRaw(c.token(), "").getBody();
        assertThat(m0).containsEntry("consentCoveragePct", 100.0).containsEntry("noticeReackBacklog", 0);
        assertThat(metricsRaw(c.token(), "?facilityId=" + c.tenant().id()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(metricsRaw(c.token(), "?facilityId=not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(metricsRaw(c.token(), "?facilityId=" + UUID.randomUUID()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        UUID p1 = patient(c), p2 = patient(c);
        patient(c);
        inTenantTx(c.tenant().id(), () -> {
            jdbc.update("INSERT INTO privacy_notices (tenant_id, version, language, template_key, body_md, mandatory_hash, effective_from) VALUES (?, '1', 'en', 'IN-DPDP-1', 'body', 'h1', now() - interval '1 day')", c.tenant().id());
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, notice_version, language, channel) VALUES (?,?,'data_processing','1','en','DESK')", c.tenant().id(), p1);
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, notice_version, language, channel, created_at) VALUES (?,?,'data_processing','1','en','DESK', now() - interval '2 days')", c.tenant().id(), p2);
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, notice_version, language, channel, withdrawn_at) VALUES (?,?,'data_processing','1','en','DESK', now())", c.tenant().id(), p2);
        });
        assertThat(metricsRaw(c.token(), "").getBody()).as("1 of 3 covered; the withdrawn newer consent does not count").containsEntry("consentCoveragePct", 33.3);
        assertThat(metricsRaw(c.viewOnlyToken(), "").getBody()).containsEntry("consentCoveragePct", 33.3);
    }

    @Test
    void p11_p12_p13_regionBlockerAndAudit() throws Exception {
        Clinic c = clinic();
        List<Map<String, Object>> before = (List<Map<String, Object>>) exchange("/v1/setup/go-live/checks", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("blockers");
        assertThat(before).anySatisfy(b -> assertThat(b).containsEntry("code", "grievance_contact").containsEntry("ok", false));
        assertThat(put(c.token(), stepUp(c.token()), officer("Dr Go Live")).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> after = (List<Map<String, Object>>) exchange("/v1/setup/go-live/checks", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("blockers");
        assertThat(after).anySatisfy(b -> assertThat(b).containsEntry("code", "grievance_contact").containsEntry("ok", true));
        String aud = su().queryForObject("SELECT string_agg(coalesce(after::text,'') || coalesce(before::text,''), ' ') FROM audit_log WHERE tenant_id = ? AND action = 'organization.grievance_contact_set'", String.class, c.tenant().id());
        assertThat(aud).isNotBlank().doesNotContain("Dr Go Live").doesNotContain("g@clinic.example").doesNotContain("1234567890");

        Clinic ae = clinic();
        boolean changed;
        try {
            changed = su().update("UPDATE tenants SET region_code = 'AE' WHERE id = ?", ae.tenant().id()) == 1;
        } catch (RuntimeException e) {
            changed = false;
        }
        Assumptions.assumeTrue(changed, "region cannot be changed in the test database (irreversible by design)");
        assertThat(metricsRaw(ae.token(), "").getBody()).as("market without the requirement").containsEntry("grievanceContactMissing", false);
    }
}
