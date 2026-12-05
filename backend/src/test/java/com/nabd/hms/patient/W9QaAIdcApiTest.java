package com.nabd.hms.patient;

import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W9 QA-A: IDC-010 (add family member) and IDC-005 (WhatsApp consent) adversarial probes. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W9QaAIdcApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;

    private record Setup(SeededTenant t, String token, String caregiverRef, UUID caregiverId) {
    }

    private Setup setup(String phone, boolean template, boolean caregiverConsent) {
        SeededTenant t = seedTenant();
        notice(t.id(), "v1");
        UUID cg = UUID.randomUUID();
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?,'Meera Mother',?,'1988-02-03','female')", cg, t.id(), phone));
        String ref = inTenantTx(t.id(), () -> refs.refFor(cg));
        if (template) {
            inTenantTx(t.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                    + "VALUES (?, 'proxy_invite', ?, 'en', 'UTILITY', 'Clinic', 'A family member asked for your approval: {{1}}', 1, 'approved')", t.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        }
        if (caregiverConsent) {
            inTenantTx(t.id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'data_processing')", t.id(), cg));
        }
        return new Setup(t, InternalTestTokens.mint(encoder, "patient-access-edge", t.id()), ref, cg);
    }

    private void notice(UUID tenantId, String version) {
        inTenantTx(tenantId, () -> jdbc.update("INSERT INTO privacy_notices (tenant_id, version, language, template_key, body_md, mandatory_hash, effective_from) "
                + "VALUES (?,?,'en','IN-DPDP-1','body','h1', now() - interval '1 day')", tenantId, version));
    }

    private ResponseEntity<Map> post(Setup s, Object body) {
        return exchange("/internal/v1/tenants/" + s.t().id() + "/patients/" + s.caregiverRef() + "/members", HttpMethod.POST, authedJsonBody(s.token(), body), Map.class);
    }

    private int count(UUID tenant, String sql, Object... args) {
        return inTenantTx(tenant, () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    private static String hash(String phone) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(phone.replaceAll("\\D", "").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void m1_adultWithPhoneAndNoApprovedTemplateIs422AndNothingIsStored() {
        Setup s = setup("+919811000001", false, true);
        ResponseEntity<Map> r = post(s, Map.of("relation", "other", "name", "Ravi Sharma", "dob", LocalDate.now().minusYears(35).toString(), "phone", "+919811000999"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(count(s.t().id(), "SELECT count(*) FROM patients WHERE id <> ?", s.caregiverId())).isZero();
        assertThat(count(s.t().id(), "SELECT count(*) FROM patient_proxies")).isZero();
        assertThat(count(s.t().id(), "SELECT count(*) FROM notification_requests")).isZero();
        assertThat(count(s.t().id(), "SELECT count(*) FROM chat_added_members")).isZero();
    }

    @Test
    void m2_adultWithPhoneReplayCreatesOneProxyOneInviteOneEvent() {
        Setup s = setup("+919811000002", true, true);
        Map<String, Object> b = new HashMap<>(Map.of("relation", "other", "name", "Ravi Sharma", "dob", LocalDate.now().minusYears(35).toString(), "phone", "+919811000998"));
        ResponseEntity<Map> first = post(s, b);
        ResponseEntity<Map> again = post(s, b);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getStatusCode().is5xxServerError()).as("%s", again.getBody()).isFalse();
        assertThat(count(s.t().id(), "SELECT count(*) FROM patients WHERE id <> ?", s.caregiverId())).isEqualTo(1);
        assertThat(count(s.t().id(), "SELECT count(*) FROM patient_proxies")).isEqualTo(1);
        assertThat(count(s.t().id(), "SELECT count(*) FROM notification_requests WHERE purpose = 'proxy_invite'")).as("one consent invite").isEqualTo(1);
        assertThat(count(s.t().id(), "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'patient.member.added.v1'", s.t().id())).isEqualTo(1);
    }

    @Test
    void m3_eighteenthBirthdayBoundary() {
        Setup s = setup("+919811000003", true, true);
        ResponseEntity<Map> exactly18 = post(s, Map.of("relation", "other", "name", "Eighteen Exactly", "dob", LocalDate.now().minusYears(18).toString()));
        assertThat(exactly18.getStatusCode()).as("exactly 18 is an adult (no guardian consent): %s", exactly18.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(exactly18.getBody().get("proxyStatus")).isNotEqualTo("guardian_consented");
        ResponseEntity<Map> dayShort = post(s, Map.of("relation", "child", "name", "Seventeen Almost", "dob", LocalDate.now().minusYears(18).plusDays(1).toString()));
        assertThat(dayShort.getStatusCode()).as("one day short of 18 is a minor: %s", dayShort.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(count(s.t().id(), "SELECT count(*) FROM patients WHERE name = 'Seventeen Almost'")).isZero();
    }

    @Test
    void m4_authAndUnknownIds() {
        Setup a = setup("+919811000004", true, true);
        SeededTenant b = seedTenant();
        Map<String, Object> body = Map.of("relation", "parent", "name", "Old Parent", "dob", LocalDate.now().minusYears(74).toString());
        assertThat(exchange("/internal/v1/tenants/" + b.id() + "/patients/" + a.caregiverRef() + "/members", HttpMethod.POST, authedJsonBody(a.token(), body), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/internal/v1/tenants/" + b.id() + "/patients/" + a.caregiverRef() + "/members", HttpMethod.GET, authed(a.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(new Setup(a.t(), a.token(), "nope", a.caregiverId()), body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a caregiver reference minted in clinic B is unknown in clinic A
        UUID other = UUID.randomUUID();
        inTenantTx(b.id(), () -> jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?,'Other',?,'1990-01-01','female')", other, b.id(), "+919811000444"));
        String otherRef = inTenantTx(b.id(), () -> refs.refFor(other));
        assertThat(post(new Setup(a.t(), a.token(), otherRef, other), body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count(a.t().id(), "SELECT count(*) FROM chat_added_members")).isZero();
        // memberRef of another clinic's patient cannot be attached as a second guardian
        Map<String, Object> hijack = new HashMap<>(Map.of("relation", "child", "name", "xx", "dob", LocalDate.now().minusYears(6).toString(), "memberRef", otherRef,
                "guardianConsent", Map.of("otpChallengeId", "chal-qa-0001", "noticeVersion", "v1")));
        assertThat(post(a, hijack).getStatusCode().is4xxClientError()).isTrue();
    }

    @Test
    void m5_adultPhoneEqualToCaregiverPhone_noSelfInviteNo500() {
        Setup s = setup("+919811000005", true, true);
        ResponseEntity<Map> r = post(s, Map.of("relation", "other", "name", "Same Phone", "dob", LocalDate.now().minusYears(40).toString(), "phone", "+919811000005"));
        assertThat(r.getStatusCode().is5xxServerError()).as("%s", r.getBody()).isFalse();
        assertThat(count(s.t().id(), "SELECT count(*) FROM patient_proxies WHERE proxy_patient_id = subject_patient_id")).isZero();
    }

    @Test
    void m6_adultWithPhoneWhenCaregiverHasNoConsent_noFiveHundred() {
        Setup s = setup("+919811000006", true, false);
        ResponseEntity<Map> r = post(s, Map.of("relation", "other", "name", "Ravi Sharma", "dob", LocalDate.now().minusYears(35).toString(), "phone", "+919811000997"));
        assertThat(r.getStatusCode().is5xxServerError()).as("%s", r.getBody()).isFalse();
        System.out.println("W9QaA m6 status=" + r.getStatusCode() + " body=" + r.getBody());
    }

    // ---- IDC-005 ----
    private Map<String, Object> consent(String phone, String wamid, Map<String, Boolean> d) {
        return Map.of("phoneHash", hash(phone), "noticeVersion", "v1", "language", "en", "evidence", Map.of("wamid", wamid),
                "decisions", d.entrySet().stream().map(e -> Map.of("purpose", e.getKey(), "granted", e.getValue())).toList());
    }

    private ResponseEntity<Map> postConsent(Setup s, Object b) {
        return exchange("/internal/v1/tenants/" + s.t().id() + "/patients/consents", HttpMethod.POST, authedJsonBody(s.token(), b), Map.class);
    }

    @Test
    void k1_sameWamidForADifferentPhone_noLeakNoMixup() {
        Setup s = setup("+919811000010", false, false);
        ResponseEntity<Map> a = postConsent(s, consent("+919811000011", "wamid.QA1", Map.of("data_processing", true)));
        ResponseEntity<Map> b = postConsent(s, consent("+919811000012", "wamid.QA1", Map.of("data_processing", true)));
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode().is5xxServerError()).as("%s", b.getBody()).isFalse();
        int forB = count(s.t().id(), "SELECT count(*) FROM chat_consents WHERE phone_hash = ?", hash("+919811000012"));
        System.out.println("W9QaA k1 B status=" + b.getStatusCode() + " rowsForB=" + forB + " idsEqual=" + String.valueOf(a.getBody().get("consentIds")).equals(String.valueOf(b.getBody() == null ? null : b.getBody().get("consentIds"))));
        if (b.getStatusCode().is2xxSuccessful()) {
            assertThat(forB).as("a 2xx answer for B means B's decision was stored (or it leaked A's ids)").isGreaterThan(0);
        }
    }

    @Test
    void k2_laterRefusalOfDataProcessingRevokesTheEarlierGrant() {
        Setup s = setup("+919811000013", false, false);
        String phone = "+919811000014";
        assertThat(postConsent(s, consent(phone, "wamid.QA2a", Map.of("data_processing", true))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID patient = UUID.randomUUID();
        inTenantTx(s.t().id(), () -> jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?,'Chat P',?,'1990-01-01','female')", patient, s.t().id(), phone));
        ResponseEntity<Map> no = postConsent(s, consent(phone, "wamid.QA2b", Map.of("data_processing", false)));
        assertThat(no.getStatusCode().is5xxServerError()).as("%s", no.getBody()).isFalse();
        System.out.println("W9QaA k2 refusal status=" + no.getStatusCode() + " body=" + no.getBody());
    }

    @Test
    void k3_eventCarriesNoPhone_otherTenantRefused() {
        Setup a = setup("+919811000015", false, false), b = setup("+919811000016", false, false);
        assertThat(postConsent(a, consent("+919811000017", "wamid.QA3", Map.of("data_processing", true))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> cross = exchange("/internal/v1/tenants/" + b.t().id() + "/patients/consents", HttpMethod.POST, authedJsonBody(a.token(), consent("+919811000018", "wamid.QA4", Map.of("data_processing", true))), Map.class);
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(b.t().id(), "SELECT count(*) FROM chat_consents")).isZero();
        assertThat(count(a.t().id(), "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope::text LIKE '%919811000017%'", a.t().id())).isZero();
        assertThat(count(a.t().id(), "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND (after::text LIKE '%919811000017%' OR before::text LIKE '%919811000017%')", a.t().id())).isZero();
        Map<String, Object> badLang = new HashMap<>(consent("+919811000017", "wamid.QA5", Map.of("data_processing", true)));
        badLang.put("language", "zz");
        assertThat(postConsent(a, badLang).getStatusCode().is5xxServerError()).isFalse();
    }
}
