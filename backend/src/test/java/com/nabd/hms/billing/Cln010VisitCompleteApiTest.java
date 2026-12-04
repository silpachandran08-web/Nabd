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

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-010: POST /v1/visits/{id}/complete: bill pre-filled, cash or UPI link, recall order, secure links, one invoice on a double tap. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln010VisitCompleteApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 500_000);

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
    }

    private static String phone() {
        return "+9195" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "c10" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        inTenantTx(tenant.id(), () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'CONS10', 'Consult', 'Consultation', 400, 0)", tenant.id()));
        inTenantTx(tenant.id(), () -> new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')""",
                tenant.id(), "m_" + UUID.randomUUID().toString().substring(0, 8)));
        return new Ctx(tenant, staff, loginAndGetAccessToken(staff));
    }

    private String visit(Ctx c, String stopAt) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", "Solo Patient " + SEQ.incrementAndGet(), "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + qe + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("status", s)), Map.class);
            if (s.equals(stopAt)) break;
        }
        return qe;
    }

    private void rx(Ctx c, String qe, boolean sign) {
        var saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", "Cln10 drug", "dosage", "1 tab", "frequency", "BD", "quantity", 4, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        if (sign) {
            var s = exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
            assertThat(s.getStatusCode()).as("sign %s", s.getBody()).isEqualTo(HttpStatus.OK);
        }
    }

    private static Map<String, Object> body(String method, boolean shareRx, boolean shareReceipt, Integer followUpDays) {
        Map<String, Object> b = new java.util.HashMap<>(Map.of("payment", Map.of("method", method), "share", Map.of("rx", shareRx, "receipt", shareReceipt)));
        if (followUpDays != null) b.put("followUp", Map.of("inDays", followUpDays));
        return b;
    }

    private ResponseEntity<Map> complete(String token, String qe, Map<String, Object> body, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        h.set("Idempotency-Key", key);
        return exchange("/v1/visits/" + qe + "/complete", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private int count(Ctx c, String sql, Object... args) {
        return inTenantTx(c.tenant().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    @Test
    void cashCompleteBillsTheConsultFeeSettlesTheVisitSetsTheRecallAndSendsBothLinks() {
        Ctx c = ctx();
        String qe = visit(c, "checkout_pending");
        rx(c, qe, true);

        long t0 = System.nanoTime();
        ResponseEntity<Map> r = complete(c.token(), qe, body("cash", true, true, 14), UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((System.nanoTime() - t0) / 1_000_000).as("ms").isLessThan(10_000);
        Map b = r.getBody();
        assertThat(b.get("status")).isEqualTo("completed");
        assertThat(b.get("paid")).isEqualTo(true);
        assertThat(b.get("followUpSet")).isEqualTo(true);
        assertThat((List) b.get("warnings")).as("%s", b).isEmpty();
        assertThat(b.get("rxShared")).isEqualTo(true);
        assertThat(b.get("receiptShared")).isEqualTo(true);

        Map inv = exchange("/v1/billing/invoices/" + b.get("invoiceId"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(inv.get("status")).isEqualTo("paid");
        assertThat((List) inv.get("lineItems")).hasSize(1);
        assertThat(count(c, "SELECT count(*) FROM queue_entries WHERE id = ?::uuid AND status = 'completed'", qe)).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM recall_orders WHERE source_encounter_id = ?::uuid AND interval_days = 14", qe)).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM secure_links")).isEqualTo(2);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'visit.completed_from_phone'")).isEqualTo(1);
    }

    @Test
    void upiLinkLeavesTheInvoiceDueWithALinkAndSaysTheReceiptWaitsForPayment() {
        Ctx c = ctx();
        FakePaymentGateway.connect(c.tenant().id());
        inTenantTx(c.tenant().id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'payment_link', ?, 'en', 'UTILITY', 'Clinic', 'Pay {{2}} to {{1}}: {{3}}', 3, 'approved')
                """, c.tenant().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String qe = visit(c, "checkout_pending");
        inTenantTx(c.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) "
                + "SELECT tenant_id, patient_id, 'messaging' FROM queue_entries WHERE id = ?::uuid", qe)); // the pay link is a WhatsApp message

        ResponseEntity<Map> r = complete(c.token(), qe, body("upi_link", false, true, null), UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        Map b = r.getBody();
        assertThat(b.get("paid")).isEqualTo(false);
        assertThat(b.get("paymentLinkId")).isNotNull();
        assertThat((String) b.get("paymentUrl")).isNotBlank();
        assertThat((List) b.get("warnings")).containsExactly("receipt_after_payment");
        Map st = exchange("/v1/billing/payment-intents/" + b.get("paymentLinkId"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(st.get("status")).isEqualTo("created");
    }

    @Test
    void doubleTapWithTheSameKeyReturnsTheSameBillAndAnotherKeyIs409AlreadyCompleted() {
        Ctx c = ctx();
        String qe = visit(c, "checkout_pending");
        String key = UUID.randomUUID().toString();
        Map first = complete(c.token(), qe, body("cash", false, false, null), key).getBody();
        ResponseEntity<Map> again = complete(c.token(), qe, body("cash", false, false, null), key);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("invoiceId")).isEqualTo(first.get("invoiceId"));
        ResponseEntity<Map> other = complete(c.token(), qe, body("cash", false, false, null), UUID.randomUUID().toString());
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(other.getBody().get("code")).isEqualTo("ALREADY_COMPLETED");
        assertThat(count(c, "SELECT count(*) FROM invoices WHERE queue_entry_id = ?::uuid", qe)).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM invoice_payments")).isEqualTo(1);
    }

    @Test
    void anUnsignedPrescriptionIs409RxUnsignedAndNothingIsBilled() {
        Ctx c = ctx();
        String qe = visit(c, "checkout_pending");
        rx(c, qe, false);
        ResponseEntity<Map> r = complete(c.token(), qe, body("cash", true, true, 7), UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("RX_UNSIGNED");
        assertThat(count(c, "SELECT count(*) FROM invoices WHERE queue_entry_id = ?::uuid", qe)).isZero();
        assertThat(count(c, "SELECT count(*) FROM recall_orders")).isZero();
    }

    @Test
    void aRoleWithoutClinicalEditOrPaymentGrantsGetsNothing() {
        Ctx c = ctx();
        String qe = visit(c, "checkout_pending");
        UUID role = seedRole(c.tenant().id(), "billing-view-only", false, new ModuleGrant("billing", true, false, false, false, false, false, false));
        String token = loginAndGetAccessToken(seedStaff(c.tenant(), role, "bv" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(complete(token, qe, body("cash", false, false, null), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(c, "SELECT count(*) FROM invoices WHERE queue_entry_id = ?::uuid", qe)).isZero();
    }
}
