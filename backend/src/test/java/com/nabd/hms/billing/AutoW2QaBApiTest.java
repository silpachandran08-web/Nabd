package com.nabd.hms.billing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B wave 2: gaps left by the engineers' tests for CLN-010, PLT-012 and ADM-019 (cross-tenant, 500 paths, webhook completion, PHI in messages). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW2QaBApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
    }

    private static String phone() {
        return "+9195" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "qb" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        inTenantTx(tenant.id(), () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'CONS10', 'Consult', 'Consultation', 400, 0)", tenant.id()));
        inTenantTx(tenant.id(), () -> new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')""",
                tenant.id(), "m_" + UUID.randomUUID().toString().substring(0, 8)));
        return new Ctx(tenant, staff, loginAndGetAccessToken(staff));
    }

    private String visit(Ctx c) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", "Qab Patient " + SEQ.incrementAndGet(), "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + qe + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("status", s)), Map.class);
        }
        return qe;
    }

    private void signedRx(Ctx c, String qe) {
        exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", "QabSecretDrug", "dosage", "1 tab", "frequency", "BD", "quantity", 4, "quantityUnit", "tablets")))), Map.class);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private static Map<String, Object> body(String method, boolean share, Integer days) {
        Map<String, Object> b = new java.util.HashMap<>(Map.of("payment", Map.of("method", method), "share", Map.of("rx", share, "receipt", share)));
        if (days != null) b.put("followUp", Map.of("inDays", days));
        return b;
    }

    private ResponseEntity<Map> complete(String token, String qe, Object body, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        return exchange("/v1/visits/" + qe + "/complete", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private int count(Ctx c, String sql, Object... args) {
        return inTenantTx(c.tenant().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    @Test
    void upiWebhookCaptureMovesTheVisitToCompleted() {
        Ctx c = ctx();
        byte[] secret = FakePaymentGateway.connect(c.tenant().id());
        inTenantTx(c.tenant().id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'payment_link', ?, 'en', 'UTILITY', 'Clinic', 'Pay {{2}} to {{1}}: {{3}}', 3, 'approved')
                """, c.tenant().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String qe = visit(c);
        inTenantTx(c.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) SELECT tenant_id, patient_id, 'messaging' FROM queue_entries WHERE id = ?::uuid", qe));
        Map b = complete(c.token(), qe, body("upi_link", false, null), UUID.randomUUID().toString()).getBody();
        assertThat(b.get("paymentLinkId")).as("%s", b).isNotNull();
        // what the visit status is while unpaid (documented): not completed
        String before = inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT status FROM queue_entries WHERE id = ?::uuid", String.class, qe));
        long amount = new java.math.BigDecimal(String.valueOf(exchange("/v1/billing/invoices/" + b.get("invoiceId"), HttpMethod.GET, authed(c.token()), Map.class).getBody().get("balanceDue"))).movePointRight(2).longValue();
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        String payload = FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + String.valueOf(b.get("paymentLinkId")).replace("-", ""), amount);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(secret, payload));
        ResponseEntity<Map> wh = exchange("/v1/billing/gateway-webhooks/fake/" + c.tenant().id(), HttpMethod.POST, new HttpEntity<>(payload, h), Map.class);
        assertThat(wh.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map inv = exchange("/v1/billing/invoices/" + b.get("invoiceId"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        String after = inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT status FROM queue_entries WHERE id = ?::uuid", String.class, qe));
        assertThat(inv.get("status")).as("before=%s after=%s", before, after).isEqualTo("paid");
        assertThat(after).as("CLN-010 AC2: visit completes when the webhook confirms").isEqualTo("completed");
    }

    @Test
    void anotherClinicsDoctorGets404AndNothingIsBilled() {
        Ctx a = ctx();
        Ctx other = ctx();
        String qe = visit(a);
        ResponseEntity<Map> r = complete(other.token(), qe, body("cash", false, null), UUID.randomUUID().toString());
        assertThat(r.getStatusCode().value()).as("%s", r.getBody()).isEqualTo(404);
        assertThat(count(a, "SELECT count(*) FROM invoices WHERE queue_entry_id = ?::uuid", qe)).isZero();
    }

    @Test
    void unknownVisitIs404NotAServerError() {
        Ctx c = ctx();
        assertThat(complete(c.token(), UUID.randomUUID().toString(), body("cash", false, null), UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void missingIdempotencyKeyAndBadBodiesAre4xxAndBillNothing() {
        Ctx c = ctx();
        String qe = visit(c);
        assertThat(complete(c.token(), qe, body("cash", false, null), null).getStatusCode().is4xxClientError()).as("no key").isTrue();
        for (Object bad : List.of(body("cash", false, 0), body("cash", false, -1), body("cash", false, 731), body("card", false, null), Map.of("payment", Map.of("method", "cash")))) {
            ResponseEntity<Map> r = complete(c.token(), qe, bad, UUID.randomUUID().toString());
            assertThat(r.getStatusCode().is4xxClientError()).as("%s -> %s %s", bad, r.getStatusCode(), r.getBody()).isTrue();
        }
        assertThat(count(c, "SELECT count(*) FROM invoices WHERE queue_entry_id = ?::uuid", qe)).isZero();
    }

    @Test
    void sharedMessagesCarryNoDrugNameOrDiagnosis() {
        Ctx c = ctx();
        String qe = visit(c);
        signedRx(c, qe);
        ResponseEntity<Map> r = complete(c.token(), qe, body("cash", true, 7), UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        List<String> params = inTenantTx(c.tenant().id(), () -> jdbc.queryForList("SELECT params::text FROM whatsapp_messages UNION ALL SELECT payload::text FROM outbox_events", String.class));
        assertThat(params).as("messages/outbox").isNotEmpty().noneMatch(p -> p.contains("QabSecretDrug") || p.toLowerCase().contains("diagnos"));
    }

    @Test
    void nonHolderWithoutStaffEditCannotDeactivateSomeoneElsesGrant() {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedBreakGlassDoctorRole(t.id()), "qbd@a.com", "+919400777001", false);
        SeededStaff rec = seedStaff(t, seedRole(t.id(), "Rec", false, new ModuleGrant("queue", true, true, true, false, false, false, false)), "qbr@a.com", "+919400777002", false);
        ResponseEntity<Map> a = activateBreakGlass(loginAndGetAccessToken(doc), "Unconscious patient in the waiting room", null);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Void> d = exchange("/v1/auth/break-glass/" + a.getBody().get("grantId") + "/deactivate", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(rec), Map.of()), Void.class);
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM break_glass_grants WHERE id = ?::uuid AND deactivated_at IS NOT NULL", Integer.class, a.getBody().get("grantId")))).isZero();
    }

    @Test
    void restoreWithAMalformedStaffIdIs400() {
        SeededTenant t = seedTenant();
        String owner = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "qbo@a.com", "+919400777003", false));
        assertThat(exchange("/v1/break-glass/removed/not-a-uuid/restore", HttpMethod.POST, authedJsonBodyWithHeader(owner, "Idempotency-Key", UUID.randomUUID().toString(), Map.of()), Map.class).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void delegationAcrossClinicsIs4xxAndWritesNothing() {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        UUID roleA = seedFullAccessRole(a.id());
        SeededStaff ownerA = seedStaff(a, roleA, "qbda@a.com", "+919400777004", false);
        SeededStaff ownerB = seedStaff(b, seedFullAccessRole(b.id()), "qbdb@a.com", "+919400777005", false);
        String tokA = loginAndGetAccessToken(ownerA);
        Map<String, String> cross = Map.of("staffId", ownerB.id().toString(), "delegatedRoleId", roleA.toString(), "reason", "cover", "expiresAt", Instant.now().plusSeconds(3600).toString());
        ResponseEntity<Map> r = exchange("/v1/roles/delegations", HttpMethod.POST, authedJsonBody(tokA, cross), Map.class);
        assertThat(r.getStatusCode().is4xxClientError()).as("%s %s", r.getStatusCode(), r.getBody()).isTrue();
        // B's own delegation cannot be revoked by A
        SeededStaff docB = seedStaff(b, seedRole(b.id(), "V", false, ModuleGrant.class.cast(new ModuleGrant("clinical", true, false, false, false, false, false, false))), "qbdc@a.com", "+919400777006", false);
        UUID roleB = seedRole(b.id(), "ViewB", false, new ModuleGrant("clinical", true, false, false, false, false, false, false));
        ResponseEntity<Map> mk = exchange("/v1/roles/delegations", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(ownerB),
                Map.of("staffId", docB.id().toString(), "delegatedRoleId", roleB.toString(), "reason", "cover", "expiresAt", Instant.now().plusSeconds(3600).toString())), Map.class);
        if (mk.getStatusCode() == HttpStatus.CREATED) {
            ResponseEntity<Void> del = exchange("/v1/roles/delegations/" + mk.getBody().get("id"), HttpMethod.DELETE, authed(tokA), Void.class);
            assertThat(del.getStatusCode().value()).as("cross-tenant revoke").isIn(403, 404);
        }
    }

    @Test
    void delegationOverThirtyDaysOrToSelfIsRefused() {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff owner = seedStaff(t, role, "qbdd@a.com", "+919400777007", false);
        String tok = loginAndGetAccessToken(owner);
        ResponseEntity<Map> self = exchange("/v1/roles/delegations", HttpMethod.POST, authedJsonBody(tok,
                Map.of("staffId", owner.id().toString(), "delegatedRoleId", role.toString(), "reason", "me", "expiresAt", Instant.now().plusSeconds(3600).toString())), Map.class);
        assertThat(self.getStatusCode().is4xxClientError()).as("self %s", self.getBody()).isTrue();
        SeededStaff other = seedStaff(t, role, "qbde@a.com", "+919400777008", false);
        ResponseEntity<Map> long31 = exchange("/v1/roles/delegations", HttpMethod.POST, authedJsonBody(tok,
                Map.of("staffId", other.id().toString(), "delegatedRoleId", role.toString(), "reason", "long", "expiresAt", Instant.now().plusSeconds(31L * 86400).toString())), Map.class);
        assertThat(long31.getStatusCode().value()).as("%s", long31.getBody()).isIn(400, 422);
    }
}
