package com.nabd.hms.organization.privacy;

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
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-025: the facility's notice page with history and named grievance officer, the grievance-contact write, the privacy metrics, isolation. */
class Idc025FacilityPrivacyApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;

    private record Clinic(SeededTenant tenant, SeededStaff owner, String token) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@a.com", "+9195" + (10000000 + (int) (Math.random() * 89999999)), false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId"));
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> setOfficer(Clinic c, Map<String, Object> body, boolean withStepUp) throws Exception {
        return exchange("/v1/settings/privacy/grievance-contact", HttpMethod.PUT,
                authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", withStepUp ? stepUp(c.token()) : null, body), Map.class);
    }

    private Map<String, Object> officer() {
        return Map.of("name", "Dr Grievance", "email", "grievance@clinic.example", "phone", "+911234567890");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> metrics(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/settings/privacy/metrics", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID patient(Clinic c, String noticeVersion) {
        UUID p = UUID.randomUUID();
        inTenantTx(c.tenant().id(), () -> {
            jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?,?,?,'1990-01-01','female')",
                    p, c.tenant().id(), "Privacy Test", "+9198" + (10000000 + (int) (Math.random() * 89999999)));
            if (noticeVersion != null) {
                jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, notice_version, language, channel) VALUES (?,?,'data_processing',?,'en','DESK')",
                        c.tenant().id(), p, noticeVersion);
            }
        });
        return p;
    }

    @Test
    void ac2_grievanceOfficerNeedsStepUpAndEmail_missingFlagClearsAndAuditNamesNoValues() throws Exception {
        Clinic c = clinic();
        assertThat(metrics(c)).containsEntry("grievanceContactMissing", true);
        assertThat(setOfficer(c, officer(), false).getStatusCode()).as("step-up required").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(setOfficer(c, Map.of("name", "X", "email", "not-an-email"), true).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(setOfficer(c, Map.of("name", "Dr Grievance", "email", "g@clinic.example", "facilityId", UUID.randomUUID().toString()), true).getStatusCode())
                .as("another facility is not this clinic's to edit").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(metrics(c)).as("refusals changed nothing").containsEntry("grievanceContactMissing", true);

        assertThat(setOfficer(c, officer(), true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(setOfficer(c, officer(), true).getStatusCode()).as("idempotent").isEqualTo(HttpStatus.OK);
        assertThat(metrics(c)).containsEntry("grievanceContactMissing", false);
        String after = su().queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'organization.grievance_contact_set' ORDER BY id DESC LIMIT 1", String.class, c.tenant().id());
        assertThat(after).contains("fields").doesNotContain("grievance@clinic.example").doesNotContain("Dr Grievance");
    }

    @Test
    void ac3_ac4_metricsCountOnlyThisFacility_andANewVersionPutsOnlyItsOwnPatientsInTheBacklog() throws Exception {
        Clinic c = clinic();
        Clinic other = clinic();
        // saving the first grievance contact seeds notice v1 from the market template
        setOfficer(c, officer(), true);
        setOfficer(other, officer(), true);
        patient(c, "1");
        patient(c, null);
        patient(other, "1");
        assertThat(metrics(c)).containsEntry("consentCoveragePct", 50.0).containsEntry("noticeReackBacklog", 0)
                .containsEntry("openDsr", 0).containsEntry("overdueDsr", 0).containsEntry("pendingBtgReviews", 0);

        @SuppressWarnings("unchecked") Map<String, Object> en = ((java.util.List<Map<String, Object>>) exchange("/v1/settings/privacy/privacy-notice", HttpMethod.GET, authed(c.token()), Map.class)
                .getBody().get("versions")).stream().filter(v -> "en".equals(v.get("language"))).findFirst().orElseThrow();
        ResponseEntity<Map> pub = exchange("/v1/settings/privacy/privacy-notice", HttpMethod.PUT, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp(c.token()),
                Map.of("language", "en", "basedOnTemplate", en.get("templateKey"), "bodyMd", en.get("bodyMd") + "\n\nv2 addition")), Map.class);
        assertThat(pub.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(metrics(c)).containsEntry("noticeReackBacklog", 1);
        assertThat(metrics(other)).as("another facility's patients are not prompted").containsEntry("noticeReackBacklog", 0).containsEntry("consentCoveragePct", 100.0);
        assertThat(exchange("/v1/settings/privacy/metrics?facilityId=" + UUID.randomUUID(), HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void ac3_dsrAndBreakGlassBacklogsAreCounted() {
        Clinic c = clinic();
        UUID p = patient(c, null);
        inTenantTx(c.tenant().id(), () -> {
            jdbc.update("INSERT INTO dsr_requests (tenant_id, patient_id, requester_type, requester_patient_id, type, channel, status, received_at, due_at) VALUES (?,?,'patient',?,'access','desk','received', now() - interval '40 days', now() - interval '10 days')",
                    c.tenant().id(), p, p);
            jdbc.update("INSERT INTO break_glass_grants (tenant_id, staff_id, reason, reason_code, activated_at, expires_at, deactivated_at) VALUES (?,?,'test','other', now() - interval '3 hours', now() - interval '2 hours', now() - interval '2 hours')",
                    c.tenant().id(), c.owner().id());
        });
        assertThat(metrics(c)).containsEntry("openDsr", 1).containsEntry("overdueDsr", 1).containsEntry("pendingBtgReviews", 1);
    }

    @Test
    void ac1_ac5_ac6_facilityPageShowsCurrentVersionHistoryAndOfficer_withEnglishFallbackAndNoSideEffects() throws Exception {
        Clinic c = clinic();
        Clinic other = clinic();
        setOfficer(c, officer(), true);
        setOfficer(other, Map.of("name", "Other Officer", "email", "other@clinic.example"), true);
        String url = "/v1/public/notices/" + c.tenant().slug();
        ResponseEntity<String> r = http.getForEntity(url(url + "?lang=hi"), String.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getHeaders().getContentType().toString()).startsWith("text/html");
        assertThat(r.getHeaders().getCacheControl()).contains("public").contains("max-age=60");
        assertThat(r.getBody()).contains("<html lang=\"hi\">").contains("Dr Grievance").contains("grievance@clinic.example").contains("Version 1").contains(", current")
                .doesNotContain(other.tenant().slug()).doesNotContain("Other Officer");
        assertThat(http.getForEntity(url(url + "?lang=fr"), String.class).getBody()).as("a language the clinic has no notice in falls back to English").contains("<html lang=\"en\">");
        assertThat(http.getForEntity(url("/v1/public/notices/nosuchclinic"), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        @SuppressWarnings("unchecked") Map<String, Object> en = ((java.util.List<Map<String, Object>>) exchange("/v1/settings/privacy/privacy-notice", HttpMethod.GET, authed(c.token()), Map.class)
                .getBody().get("versions")).stream().filter(v -> "en".equals(v.get("language"))).findFirst().orElseThrow();
        exchange("/v1/settings/privacy/privacy-notice", HttpMethod.PUT, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp(c.token()),
                Map.of("language", "en", "basedOnTemplate", en.get("templateKey"), "bodyMd", en.get("bodyMd") + "\n\nv2 addition")), Map.class);
        String page = http.getForEntity(url(url), String.class).getBody();
        assertThat(page).contains("Version 2</a> (").contains("Version 1</a> (").contains("v2 addition");
        assertThat(page.indexOf("Version 2")).isLessThan(page.indexOf("Version 1"));
    }
}
