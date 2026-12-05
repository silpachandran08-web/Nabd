package com.nabd.hms.patient.privacy;

import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.internal.PhoneReverificationService;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-051: the patient's own WhatsApp requests. The case reference and due date come back, a correction carries its words into the
 * clinic queue, "stop marketing" withdraws at once, every request is audited with case, phone hash and channel, and closing a
 * WhatsApp case sends a status message with the reference and a word only.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Com051ChatPrivacyApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(5_100_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;

    private record Clinic(SeededTenant t, String owner, String edge) {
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
                "c51-owner-" + u + "@a.com", phone(), false);
        return new Clinic(t, loginAndGetAccessToken(owner), InternalTestTokens.mint(encoder, "patient-access-edge", t.id()));
    }

    private UUID patient(UUID t, String phone) {
        return inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, t, "Asha Rao", phone));
    }

    private static String hash(String phone) {
        return PhoneReverificationService.hashOf(phone);
    }

    private ResponseEntity<Map> chat(Clinic c, UUID p, String phone, String type, String details) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("personRef", inTenantTx(c.id(), () -> refs.refFor(p)), "phoneHash", hash(phone), "type", type));
        if (details != null) {
            body.put("details", details);
        }
        return exchange("/internal/v1/tenants/" + c.id() + "/privacy/requests", HttpMethod.POST,
                authedJsonBodyWithHeader(c.edge(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
    }

    private ResponseEntity<Map> withdraw(Clinic c, UUID pathTenant, String phone, String purpose) {
        return exchange("/internal/v1/tenants/" + pathTenant + "/privacy/consent-withdrawals", HttpMethod.POST,
                authedJsonBodyWithHeader(c.edge(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("phoneHash", hash(phone), "purpose", purpose)), Map.class);
    }

    private int count(String sql, Object... args) {
        return su.queryForObject(sql, Integer.class, args);
    }

    @Test
    void accessReturnsTheCaseReferenceAndDueDateAndAuditsCaseHashAndChannel() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), ph);
        ResponseEntity<Map> r = chat(c, p, ph, "access", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("requestId");
        assertThat(r.getBody().get("caseRef")).isEqualTo("DSR-" + id.substring(0, 8).toUpperCase());
        assertThat(r.getBody().get("dueAt")).isNotNull();
        String audit = su.queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND entity_id = ?::uuid AND action LIKE 'dsr%' ORDER BY created_at LIMIT 1", String.class, c.id(), id);
        assertThat(audit).contains(r.getBody().get("caseRef").toString()).contains(hash(ph)).contains("whatsapp");
    }

    @Test
    void correctionNeedsItsWordsAndTheyReachTheClinicQueueWithTheCaseReference() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), ph);
        assertThat(chat(c, p, ph, "correction", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(chat(c, p, ph, "correction", "x".repeat(1001)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> r = chat(c, p, ph, "correction", "Name is spelled Ashaa, should be Asha");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> q = exchange("/v1/privacy/requests", HttpMethod.GET, authed(c.owner()), Map.class);
        Map<String, Object> item = ((List<Map<String, Object>>) q.getBody().get("items")).get(0);
        assertThat(item).containsEntry("channel", "whatsapp").containsEntry("caseRef", r.getBody().get("caseRef")).containsEntry("details", "Name is spelled Ashaa, should be Asha");
        assertThat(item.get("dueAt")).isNotNull();
    }

    @Test
    void stopMarketingWithdrawsAtOnceWithoutTouchingMessagingAndIsAudited() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), ph);
        ResponseEntity<Map> r = withdraw(c, c.id(), ph, "marketing");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM consents WHERE tenant_id = ? AND patient_id = ? AND consent_type = 'marketing' AND withdrawn_at IS NOT NULL", c.id(), p)).isPositive();
        assertThat(count("SELECT count(*) FROM consents WHERE tenant_id = ? AND patient_id = ? AND consent_type = 'messaging' AND withdrawn_at IS NOT NULL", c.id(), p)).isZero();
        String audit = su.queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'dsr.consent_withdrawn_chat'", String.class, c.id());
        assertThat(audit).contains("marketing").contains("whatsapp").contains(hash(ph));
        assertThat(withdraw(c, c.id(), ph, "messaging").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM consents WHERE tenant_id = ? AND patient_id = ? AND consent_type = 'messaging' AND withdrawn_at IS NOT NULL", c.id(), p)).isPositive();
    }

    @Test
    void withdrawalRefusesUnknownNumbersOtherPurposesAndAnotherClinicsPath() {
        Clinic c = clinic();
        Clinic other = clinic();
        String ph = phone();
        patient(c.id(), ph);
        assertThat(withdraw(c, c.id(), phone(), "marketing").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(withdraw(c, c.id(), ph, "clinical").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(withdraw(c, other.id(), ph, "marketing").getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        assertThat(withdraw(other, other.id(), ph, "marketing").getStatusCode()).as("the number is not in the other clinic").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void closingAWhatsAppCorrectionSendsAStatusMessageWithReferenceAndWordOnly() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), ph);
        inTenantTx(c.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'dsr_status', ?, 'en', 'UTILITY', 'Privacy request', 'Your request {{1}} is {{2}}.', 2, 'approved')
                """, c.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        ResponseEntity<Map> r = chat(c, p, ph, "correction", "Fix my name");
        String id = (String) r.getBody().get("requestId");
        ResponseEntity<Map> done = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(c.owner(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("action", "refuse", "reason", "The record matches the ID shown")), Map.class);
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> sent = su.queryForList("SELECT * FROM notification_requests WHERE tenant_id = ? AND purpose = 'dsr_status' AND subject_id = ?", c.id(), UUID.fromString(id));
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).toString()).doesNotContain("Asha").doesNotContain("Fix my name");
        assertThat(count("SELECT count(*) FROM dsr_request_events WHERE tenant_id = ? AND request_id = ?::uuid AND event = 'status_message_requested'", c.id(), id)).isEqualTo(1);
    }

    @Test
    void noApprovedTemplateMeansNoMessageButTheCaseStillCloses() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), ph);
        String id = (String) chat(c, p, ph, "correction", "Fix my name").getBody().get("requestId");
        ResponseEntity<Map> done = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(c.owner(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("action", "refuse", "reason", "The record matches the ID shown")), Map.class);
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'dsr_status'", c.id())).isZero();
        assertThat(count("SELECT count(*) FROM dsr_request_events WHERE tenant_id = ? AND request_id = ?::uuid AND event = 'status_message_skipped'", c.id(), id)).isEqualTo(1);
    }
}
