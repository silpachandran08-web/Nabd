package com.nabd.hms.patient.privacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.internal.PhoneReverificationService;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A wave 14: independent black-box checks of COM-051 (WhatsApp privacy requests). See reports/auto-w14-qa-a.md A051-*. */
@SuppressWarnings({"unchecked", "rawtypes"})
@ExtendWith(OutputCaptureExtension.class)
class W14QaA051Test extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(5_700_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;
    @Autowired NotificationService notifications;

    private record Clinic(SeededTenant t, String owner, String viewer, String edge) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9193" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")), "qa51o-" + u + "@a.com", phone(), false);
        UUID vr = seedRole(t.id(), "Viewer", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff viewer = seedStaff(t, vr, "qa51v-" + u + "@a.com", phone(), false);
        return new Clinic(t, loginAndGetAccessToken(owner), loginAndGetAccessToken(viewer), InternalTestTokens.mint(encoder, "patient-access-edge", t.id()));
    }

    private UUID patient(UUID t, String name, String phone) {
        UUID id = inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id", UUID.class, t, name, phone));
        inTenantTx(t, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'data_processing'),(?,?,'messaging')", t, id, t, id));
        return id;
    }

    private static String hash(String phone) {
        return PhoneReverificationService.hashOf(phone);
    }

    private ResponseEntity<Map> chat(String edge, UUID pathTenant, String personRef, String phone, String type, String details, String key) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("personRef", personRef, "phoneHash", hash(phone), "type", type));
        if (details != null) body.put("details", details);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(edge);
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        if (key != null) h.set("Idempotency-Key", key);
        try {
            return exchange("/internal/v1/tenants/" + pathTenant + "/privacy/requests", HttpMethod.POST, new HttpEntity<>(objectMapper.writeValueAsString(body), h), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ResponseEntity<Map> chat(Clinic c, UUID p, String phone, String type, String details) {
        return chat(c.edge(), c.id(), inTenantTx(c.id(), () -> refs.refFor(p)), phone, type, details, UUID.randomUUID().toString());
    }

    private ResponseEntity<Map> withdraw(String edge, UUID pathTenant, String phone, String purpose, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(edge);
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        if (key != null) h.set("Idempotency-Key", key);
        try {
            return exchange("/internal/v1/tenants/" + pathTenant + "/privacy/consent-withdrawals", HttpMethod.POST,
                    new HttpEntity<>(objectMapper.writeValueAsString(Map.of("phoneHash", hash(phone), "purpose", purpose)), h), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int n(String sql, Object... a) {
        return su.queryForObject(sql, Integer.class, a);
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        com.nabd.hms.shared.security.TokenType.STEP_UP.stamp(b, com.nabd.hms.shared.security.Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    // ---- A051-01 ----
    @Test
    void a01_accessGivesCaseRefAndThirtyDayDeadline() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), "Asha Rao", ph);
        ResponseEntity<Map> r = chat(c, p, ph, "access", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("requestId");
        Map<String, Object> row = su.queryForMap("SELECT type, channel, status, received_at, due_at, created_by FROM dsr_requests WHERE id = ?::uuid", id);
        assertThat(row).containsEntry("type", "access").containsEntry("channel", "whatsapp");
        long days = Duration.between(((java.sql.Timestamp) row.get("received_at")).toInstant(), ((java.sql.Timestamp) row.get("due_at")).toInstant()).toDays();
        assertThat(days).isEqualTo(30);
        assertThat(Instant.parse((String) r.getBody().get("dueAt"))).isEqualTo(((java.sql.Timestamp) row.get("due_at")).toInstant());
        assertThat(r.getBody().get("caseRef")).isEqualTo("DSR-" + id.substring(0, 8).toUpperCase());
    }

    // ---- A051-02 ----
    @Test
    void a02_sameKeyReplaysOneCase_newKeyWhileOpenIs409_noKeyIs400() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), "Asha Rao", ph);
        String ref = inTenantTx(c.id(), () -> refs.refFor(p));
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> a = chat(c.edge(), c.id(), ref, ph, "correction", "fix my name", key);
        ResponseEntity<Map> b = chat(c.edge(), c.id(), ref, ph, "correction", "fix my name", key);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody()).isEqualTo(a.getBody());
        assertThat(n("SELECT count(*) FROM dsr_requests WHERE tenant_id = ? AND patient_id = ?", c.id(), p)).isEqualTo(1);
        assertThat(n("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'dsr.received'", c.id())).isEqualTo(1);
        ResponseEntity<Map> again = chat(c.edge(), c.id(), ref, ph, "correction", "fix my name", UUID.randomUUID().toString());
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().toString()).contains("OPEN_REQUEST_EXISTS");
        assertThat(chat(c.edge(), c.id(), ref, ph, "access", null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(n("SELECT count(*) FROM dsr_requests WHERE tenant_id = ? AND patient_id = ?", c.id(), p)).isEqualTo(1);
    }

    // ---- A051-03 ----
    @Test
    void a03_typeAndDetailsBoundaries() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), "Asha Rao", ph);
        assertThat(chat(c, p, ph, "export", null).getStatusCode()).as("spec lists 'export'; the contract folds it into access").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(chat(c, p, ph, "delete", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(chat(c, p, ph, "correction", "   ").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(chat(c, p, ph, "correction", "x".repeat(1001)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> edge = chat(c, p, ph, "correction", "x".repeat(1000));
        assertThat(edge.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(n("SELECT count(*) FROM dsr_requests WHERE tenant_id = ?", c.id())).isEqualTo(1);
    }

    // ---- A051-04 ----
    @Test
    void a04_stopMarketingIsInstantNoOtpKeepsClinicalDataAndBlocksTheNextMarketingSend() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), "Asha Rao", ph);
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,'marketing')", c.id(), p));
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'review_request', ?, 'en', 'UTILITY', 'Clinic', 'Message', 3, 'approved')", c.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        NotificationOutcome before = inTenantTx(c.id(), () -> notifications.request(new NotificationRequest(NotificationPurpose.REVIEW_REQUEST, "visit", UUID.randomUUID(), p, null, null,
                List.of("Asha", "12 March", "https://x.test/s/1"), null, null, null, "review:a")));
        assertThat(before.status()).as("marketing allowed before").isEqualTo("requested");

        long t0 = System.nanoTime();
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> r = withdraw(c.edge(), c.id(), ph, "marketing", key);
        assertThat((System.nanoTime() - t0) / 1_000_000).as("ms").isLessThan(60_000);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("purpose", "marketing");
        NotificationOutcome after = inTenantTx(c.id(), () -> notifications.request(new NotificationRequest(NotificationPurpose.REVIEW_REQUEST, "visit", UUID.randomUUID(), p, null, null,
                List.of("Asha", "12 March", "https://x.test/s/1"), null, null, null, "review:b")));
        assertThat(after.status()).as("marketing blocked after withdrawal").isEqualTo("blocked");
        // clinical / identity data untouched, withdrawal appended not overwritten, other purposes untouched
        assertThat(n("SELECT count(*) FROM patients WHERE id = ? AND name = 'Asha Rao' AND status = 'active'", p)).isEqualTo(1);
        assertThat(n("SELECT count(*) FROM consents WHERE patient_id = ? AND consent_type = 'data_processing' AND withdrawn_at IS NULL", p)).isEqualTo(1);
        assertThat(n("SELECT count(*) FROM consents WHERE patient_id = ? AND consent_type = 'messaging' AND withdrawn_at IS NOT NULL", p)).isZero();
        assertThat(n("SELECT count(*) FROM consents WHERE patient_id = ? AND consent_type = 'marketing'", p)).as("original grant row kept + withdrawal row").isGreaterThanOrEqualTo(2);
        // replay: same key identical, new key harmless
        assertThat(withdraw(c.edge(), c.id(), ph, "marketing", key).getBody()).isEqualTo(r.getBody());
        assertThat(withdraw(c.edge(), c.id(), ph, "marketing", UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(withdraw(c.edge(), c.id(), ph, "marketing", null).getStatusCode()).as("key required").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---- A051-05 ----
    @Test
    void a05_withdrawalRefusals() {
        Clinic c = clinic();
        Clinic other = clinic();
        String ph = phone();
        patient(c.id(), "Asha Rao", ph);
                assertThat(withdraw(c.edge(), c.id(), phone(), "marketing", UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(withdraw(c.edge(), c.id(), ph, "clinical", UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(withdraw(c.edge(), c.id(), ph, "", UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(withdraw(c.edge(), other.id(), ph, "marketing", UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(withdraw(other.edge(), other.id(), ph, "marketing", UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a staff token is not a service identity
        assertThat(withdraw(c.owner(), c.id(), ph, "marketing", UUID.randomUUID().toString()).getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        assertThat(exchange("/internal/v1/tenants/" + c.id() + "/privacy/consent-withdrawals", HttpMethod.POST, new HttpEntity<>("{}", new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(n("SELECT count(*) FROM consents WHERE tenant_id IN (?, ?) AND withdrawn_at IS NOT NULL", c.id(), other.id())).isZero();
        assertThat(n("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'dsr.consent_withdrawn_chat'", other.id())).isZero();
    }

    // ---- A051-06 ----
    @Test
    void a06_correctionReachesOnlyTheOwnersQueue() {
        Clinic c = clinic();
        Clinic other = clinic();
        String ph = phone();
        UUID p = patient(c.id(), "Asha Rao", ph);
        ResponseEntity<Map> r = chat(c, p, ph, "correction", "Date of birth should be 1991-02-03");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map> items = (List<Map>) exchange("/v1/privacy/requests", HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("caseRef", r.getBody().get("caseRef")).containsEntry("channel", "whatsapp").containsEntry("details", "Date of birth should be 1991-02-03").containsEntry("type", "correction");
        assertThat(items.get(0).get("dueAt")).isNotNull();
        assertThat(exchange("/v1/privacy/requests", HttpMethod.GET, authed(c.viewer()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat((List) exchange("/v1/privacy/requests", HttpMethod.GET, authed(other.owner()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/privacy/requests", HttpMethod.GET, new HttpEntity<Void>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // the viewer cannot decide it, the other clinic's owner cannot either
        String id = (String) r.getBody().get("requestId");
        ResponseEntity<Map> byViewer = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(c.viewer(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("action", "refuse", "reason", "No")), Map.class);
        assertThat(byViewer.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> byOther = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(other.owner(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("action", "refuse", "reason", "The record matches the ID shown")), Map.class);
        assertThat(byOther.getStatusCode()).isIn(HttpStatus.NOT_FOUND, HttpStatus.FORBIDDEN);
        assertThat(su.queryForObject("SELECT status FROM dsr_requests WHERE id = ?::uuid", String.class, id)).isNotIn("completed", "rejected");
    }

    // ---- A051-07 ----
    @Test
    void a07_closingSendsAStatusMessageWithoutPhi() {
        Clinic c = clinic();
        String ph = phone();
        UUID p = patient(c.id(), "Zaphod Beeblebrox", ph);
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'dsr_status', ?, 'en', 'UTILITY', 'Privacy request', 'Your request {{1}} is {{2}}.', 2, 'approved')", c.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String id = (String) chat(c, p, ph, "correction", "My allergy to penicillin is missing").getBody().get("requestId");
        ResponseEntity<Map> done = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(c.owner(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("action", "refuse", "reason", "The record matches the ID shown")), Map.class);
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> sent = su.queryForList("SELECT * FROM notification_requests WHERE tenant_id = ? AND purpose = 'dsr_status'", c.id());
        assertThat(sent).hasSize(1);
        String blob = sent.get(0).toString();
        assertThat(blob).contains("dsr-status:").doesNotContain("Beeblebrox").doesNotContain("penicillin").doesNotContain(ph.replace("+", "")).doesNotContain("allergy");
        assertThat(su.queryForObject("SELECT status FROM dsr_requests WHERE id = ?::uuid", String.class, id)).isIn("rejected", "completed");
        // a second decision is refused, no second message
        ResponseEntity<Map> twice = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(c.owner(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("action", "refuse", "reason", "The record matches the ID shown")), Map.class);
        assertThat(twice.getStatusCode().is4xxClientError()).isTrue();
        assertThat(n("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'dsr_status'", c.id())).isEqualTo(1);
    }

    // ---- A051-08 ----
    @Test
    void a08_everyRequestTypeAndWithdrawalIsAuditedWithCaseHashAndChannel() {
        Clinic c = clinic();
        for (String type : List.of("access", "correction", "erasure")) {
            String ph = phone();
            UUID p = patient(c.id(), "Asha Rao", ph);
            ResponseEntity<Map> r = chat(c, p, ph, type, "correction".equals(type) ? "fix" : null);
            assertThat(r.getStatusCode()).as(type).isEqualTo(HttpStatus.CREATED);
            String after = su.queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'dsr.received' AND entity_id = ?::uuid", String.class, c.id(), r.getBody().get("requestId"));
            assertThat(after).contains((String) r.getBody().get("caseRef")).contains(hash(ph)).contains("whatsapp").doesNotContain(ph.replace("+", ""));
        }
        String ph = phone();
        patient(c.id(), "Asha Rao", ph);
        withdraw(c.edge(), c.id(), ph, "messaging", UUID.randomUUID().toString());
        String after = su.queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'dsr.consent_withdrawn_chat'", String.class, c.id());
        assertThat(after).contains("messaging").contains("whatsapp").contains(hash(ph)).doesNotContain(ph.replace("+", ""));
    }

    // ---- A051-09 ----
    @Test
    void a09_erasureFromChatHas30DayClockAnd48HourNoticeOnApproval_andAForeignPhoneIsRefused() throws Exception {
        Clinic c = clinic();
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'erasure_notice', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}', 1, 'approved')", c.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String ph = phone();
        UUID p = patient(c.id(), "Asha Rao", ph);
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO invoices (tenant_id, invoice_number, patient_id, subtotal, tax, total, created_by) SELECT ?, 'INV-QA51', ?, 100, 0, 100, id FROM staff WHERE tenant_id = ? LIMIT 1", c.id(), p, c.id()));
        ResponseEntity<Map> r = chat(c, p, ph, "erasure", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("requestId");
        Map<String, Object> row = su.queryForMap("SELECT received_at, due_at, erasure_execute_at FROM dsr_requests WHERE id = ?::uuid", id);
        assertThat(Duration.between(((java.sql.Timestamp) row.get("received_at")).toInstant(), ((java.sql.Timestamp) row.get("due_at")).toInstant()).toDays()).isEqualTo(30);
        assertThat(row.get("erasure_execute_at")).as("nothing is scheduled by merely asking").isNull();
        // no step-up -> refused; the person is untouched
        ResponseEntity<Map> bare = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST, authedJsonBody(c.owner(), Map.of()), Map.class);
        assertThat(bare.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> viewer = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST,
                authedJsonBodyWithHeader(c.viewer(), "X-Step-Up-Token", stepUp(c.viewer(), "erasure-approve:" + id), Map.of()), Map.class);
        assertThat(viewer.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> ok = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST,
                authedJsonBodyWithHeader(c.owner(), "X-Step-Up-Token", stepUp(c.owner(), "erasure-approve:" + id), Map.of("note", "ok")), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> after = su.queryForMap("SELECT erasure_approved_at, erasure_execute_at, erasure_notice_at, status FROM dsr_requests WHERE id = ?::uuid", id);
        long hours = Duration.between(((java.sql.Timestamp) after.get("erasure_approved_at")).toInstant(), ((java.sql.Timestamp) after.get("erasure_execute_at")).toInstant()).toHours();
        assertThat(hours).isGreaterThanOrEqualTo(48);
        assertThat(after.get("status")).isEqualTo("awaiting_notice");
        assertThat(n("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'erasure_notice'", c.id())).isEqualTo(1);
        assertThat(n("SELECT count(*) FROM patients WHERE id = ? AND name = 'Asha Rao'", p)).as("not erased during the notice period").isEqualTo(1);
        assertThat(n("SELECT count(*) FROM invoices WHERE patient_id = ?", p)).isEqualTo(1);
        // second approval is refused (replay)
        ResponseEntity<Map> again = exchange("/v1/privacy/requests/" + id + "/approve-erasure", HttpMethod.POST,
                authedJsonBodyWithHeader(c.owner(), "X-Step-Up-Token", stepUp(c.owner(), "erasure-approve:" + id), Map.of()), Map.class);
        assertThat(again.getStatusCode().is4xxClientError()).isTrue();
        assertThat(n("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'erasure_notice'", c.id())).isEqualTo(1);

        // a number that is not the person's is refused and nothing is created
        String ph2 = phone();
        UUID q = patient(c.id(), "Other Person", ph2);
        String refOfQ = inTenantTx(c.id(), () -> refs.refFor(q));
        ResponseEntity<Map> foreign = chat(c.edge(), c.id(), refOfQ, phone(), "access", null, UUID.randomUUID().toString());
        assertThat(foreign.getStatusCode()).isIn(HttpStatus.NOT_FOUND, HttpStatus.FORBIDDEN);
        // Asha's number asking about Other Person (no proxy) is refused
        ResponseEntity<Map> noProxy = chat(c.edge(), c.id(), refOfQ, ph, "access", null, UUID.randomUUID().toString());
        assertThat(noProxy.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(n("SELECT count(*) FROM dsr_requests WHERE tenant_id = ? AND patient_id = ?", c.id(), q)).isZero();
    }

    // ---- A051-10 ----
    @Test
    void a10_noPhiInLogsOrEvents(CapturedOutput output) {
        Clinic c = clinic();
        String ph = "+919300771122";
        UUID p = patient(c.id(), "Zaphod Beeblebrox", ph);
        assertThat(chat(c, p, ph, "correction", "My diagnosis of Kuru is wrong").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        withdraw(c.edge(), c.id(), ph, "marketing", UUID.randomUUID().toString());
        chat(c, p, ph, "correction", "duplicate");
        assertThat(output.getAll()).doesNotContain("Beeblebrox").doesNotContain("9300771122").doesNotContain("Kuru");
        String events = su.queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ?", String.class, c.id()).toString();
        assertThat(events).doesNotContain("Beeblebrox").doesNotContain("9300771122").doesNotContain("Kuru");
        String audits = su.queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ?", String.class, c.id()).toString();
        assertThat(audits).doesNotContain("Beeblebrox").doesNotContain("9300771122").doesNotContain("Kuru");
        String events2 = su.queryForList("SELECT coalesce(note,'') FROM dsr_request_events WHERE tenant_id = ?", String.class, c.id()).toString();
        assertThat(events2).doesNotContain("Beeblebrox").doesNotContain("9300771122").doesNotContain("Kuru");
    }

    // ---- A051-11 ----
    @Test
    void a11_crossTenant() {
        Clinic a = clinic();
        Clinic b = clinic();
        String ph = phone();
        UUID p = patient(a.id(), "Asha Rao", ph);
        String ref = inTenantTx(a.id(), () -> refs.refFor(p));
        assertThat(chat(a.edge(), b.id(), ref, ph, "access", null, UUID.randomUUID().toString()).getStatusCode()).as("A's identity on B's path").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(chat(b.edge(), b.id(), ref, ph, "access", null, UUID.randomUUID().toString()).getStatusCode()).as("A's patient on B's path").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(n("SELECT count(*) FROM dsr_requests WHERE tenant_id IN (?, ?)", a.id(), b.id())).isZero();
        assertThat(chat(a.edge(), a.id(), ref, ph, "access", null, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat((List) exchange("/v1/privacy/requests", HttpMethod.GET, authed(b.owner()), Map.class).getBody().get("items")).isEmpty();
    }
}
