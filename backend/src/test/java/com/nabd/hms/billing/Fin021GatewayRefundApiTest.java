package com.nabd.hms.billing;

import com.nabd.hms.billing.document.S15BillingTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-021: an approved refund goes back to the original gateway payment; the negative payment is written only when the webhook says processed. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin021GatewayRefundApiTest extends S15BillingTestBase {

    private record Fx(Env e, byte[] secret, String inv, String paymentId, String manager) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private long count(String sql, Object... args) {
        return su().queryForObject(sql, Long.class, args);
    }

    private ResponseEntity<Map> webhook(Env e, byte[] secret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(secret, body));
        return exchange("/v1/billing/gateway-webhooks/fake/" + e.tenant().id(), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    /** A 400.00 INR invoice paid in full by a fake-gateway UPI QR. */
    private Fx paidByGateway() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String intent = (String) exchange("/v1/billing/invoices/" + inv + "/payment-intents", HttpMethod.POST,
                authedJsonBody(e.ownerToken(), Map.of("kind", "qr")), Map.class).getBody().get("intentId");
        assertThat(webhook(e, secret, FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + intent.replace("-", ""), 40000))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String pay = su().queryForObject("SELECT id::text FROM invoice_payments WHERE invoice_id = ?::uuid", String.class, inv);
        return new Fx(e, secret, inv, pay, billingToken(e, "Approver", true, false, true));
    }

    /** Owner asks for a goodwill refund of {@code amount} to the payment; another staff member approves it. */
    private String approved(Fx f, String paymentId, double amount) {
        Map<String, Object> b = new HashMap<>(Map.of("amount", amount, "reasonCode", "goodwill", "note", "test",
                "refundTo", List.of(Map.of("paymentId", paymentId, "amount", amount))));
        ResponseEntity<Map> r = exchange("/v1/billing/invoices/" + f.inv() + "/refund-requests", HttpMethod.POST, authedJsonBody(f.e().ownerToken(), b), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("id");
        ResponseEntity<Map> a = exchange("/v1/billing/refund-requests/" + id + "/approve", HttpMethod.POST,
                authedJsonBody(f.manager(), Map.of("expectedAmount", amount)), Map.class);
        assertThat(a.getStatusCode()).as(String.valueOf(a.getBody())).isEqualTo(HttpStatus.OK);
        return id;
    }

    private ResponseEntity<Map> toSource(String token, String requestId, String paymentId, Object amount, String key) {
        HttpEntity<?> req = authedJsonBody(token, Map.of("paymentId", paymentId, "amount", amount));
        HttpHeaders h = new HttpHeaders();
        h.putAll(req.getHeaders());
        h.set("Idempotency-Key", key);
        return exchange("/v1/billing/refund-requests/" + requestId + "/gateway-refund", HttpMethod.POST, new HttpEntity<>(req.getBody(), h), Map.class);
    }

    private ResponseEntity<Map> toSource(String token, String requestId, String paymentId, Object amount) {
        return toSource(token, requestId, paymentId, amount, UUID.randomUUID().toString());
    }

    private Map sources(Fx f, String requestId) {
        return exchange("/v1/billing/refund-requests/" + requestId + "/sources", HttpMethod.GET, authed(f.manager()), Map.class).getBody();
    }

    private static Map source0(Map sources) {
        return (Map) ((List) sources.get("sources")).get(0);
    }

    private static String providerId(Object gatewayRefundId) {
        return "rfnd_" + gatewayRefundId.toString().replace("-", "");
    }

    private long negatives(Fx f) {
        return count("SELECT count(*) FROM invoice_payments WHERE invoice_id = ?::uuid AND amount < 0", f.inv());
    }

    // contract: the fake adapter answers like the port says (provider refund id; refund webhook parsed with ref, amount and reason)
    @Test
    void theFakeGatewayHonoursTheRefundContract() {
        FakePaymentGateway gw = new FakePaymentGateway();
        UUID id = UUID.randomUUID();
        assertThat(gw.refund(UUID.randomUUID(), "pay_1", 100, "INR", id).providerRefundId()).isEqualTo(providerId(id));
        PaymentGatewayPort.Event ev = gw.parse(FakePaymentGateway.refundEvent("e1", "refund.failed", "rfnd_x", 100, "Account closed")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(ev.type()).isEqualTo("refund.failed");
        assertThat(ev.gatewayRef()).isEqualTo("rfnd_x");
        assertThat(ev.amountMinor()).isEqualTo(100L);
        assertThat(ev.reason()).isEqualTo("Account closed");
        assertThat(ev.providerOrderId()).isNull();
    }

    // AC1: processing until the webhook, then the negative payment; event published; audited
    @Test
    void upiRefundIsProcessingUntilTheWebhookThenTheNegativePaymentIsRecorded() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        assertThat(negatives(f)).isZero(); // approval does not pay a gateway payment back by hand

        ResponseEntity<Map> r = toSource(f.manager(), req, f.paymentId(), 400);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody().get("status")).isEqualTo("processing");
        Object grId = r.getBody().get("gatewayRefundId");
        Map s = source0(sources(f, req));
        assertThat(s.get("gateway")).isEqualTo(true);
        assertThat(new BigDecimal(s.get("processing").toString())).isEqualByComparingTo("400");
        assertThat(new BigDecimal(s.get("remaining").toString())).isEqualByComparingTo("0");
        assertThat(negatives(f)).isZero();

        String body = FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", providerId(grId), 40000, null);
        assertThat(webhook(f.e(), f.secret(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map neg = su().queryForMap("SELECT amount, method, refund_of_payment_id::text AS of FROM invoice_payments WHERE invoice_id = ?::uuid AND amount < 0", f.inv());
        assertThat((BigDecimal) neg.get("amount")).isEqualByComparingTo("-400");
        assertThat(neg.get("method")).isEqualTo("upi");
        assertThat(neg.get("of")).isEqualTo(f.paymentId());
        Map after = source0(sources(f, req));
        assertThat(new BigDecimal(after.get("refunded").toString())).isEqualByComparingTo("400");
        assertThat(((Map) ((List) after.get("attempts")).get(0)).get("status")).isEqualTo("processed");
        assertThat(exchange("/v1/billing/invoices/" + f.inv(), HttpMethod.GET, authed(f.e().ownerToken()), Map.class).getBody().get("status")).isEqualTo("refunded");

        // duplicate webhook (same event, and a new event for the same refund): still one negative payment, one event
        assertThat(webhook(f.e(), f.secret(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        webhook(f.e(), f.secret(), FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", providerId(grId), 40000, null));
        assertThat(negatives(f)).isEqualTo(1);
        String tenant = f.e().tenant().id().toString();
        assertThat(count("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ?::uuid AND envelope->>'type' = 'billing.gateway_refund.processed.v1' "
                + "AND envelope->'data'->>'source' = 'payment' AND envelope->'data'->>'refundRequestId' = ?", tenant, req)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ?::uuid AND entity_id = ?::uuid AND action IN "
                + "('billing.gateway_refund_requested','billing.gateway_refund_processed')", tenant, req)).isEqualTo(2);
    }

    // AC2: failure reason shown; nothing recorded; the desk retries, or pays the rest in cash
    @Test
    void aFailedRefundShowsTheReasonAndTheDeskCanRetryOrPayCash() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        Object first = toSource(f.manager(), req, f.paymentId(), 400).getBody().get("gatewayRefundId");
        webhook(f.e(), f.secret(), FakePaymentGateway.refundEvent("rf" + UUID.randomUUID(), "refund.failed", providerId(first), 40000, "Beneficiary account closed"));
        Map s = source0(sources(f, req));
        Map attempt = (Map) ((List) s.get("attempts")).get(0);
        assertThat(attempt).containsEntry("status", "failed").containsEntry("failureReason", "Beneficiary account closed");
        assertThat(new BigDecimal(s.get("remaining").toString())).isEqualByComparingTo("400");
        assertThat(negatives(f)).isZero();
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.gateway_refund_failed' AND entity_id = ?::uuid",
                f.e().tenant().id(), first.toString())).isEqualTo(1);

        // retry: a part goes back to the gateway again
        ResponseEntity<Map> retry = toSource(f.manager(), req, f.paymentId(), 150);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(retry.getBody().get("gatewayRefundId")).isNotEqualTo(first);
        webhook(f.e(), f.secret(), FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", providerId(retry.getBody().get("gatewayRefundId")), 15000, null));
        assertThat(negatives(f)).isEqualTo(1);

        // the rest in cash at the desk
        HttpEntity<?> body = authedJsonBody(f.manager(), Map.of("paymentId", f.paymentId(), "amount", 250));
        HttpHeaders h = new HttpHeaders();
        h.putAll(body.getHeaders());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Map> cash = exchange("/v1/billing/refund-requests/" + req + "/cash-refund", HttpMethod.POST, new HttpEntity<>(body.getBody(), h), Map.class);
        assertThat(cash.getStatusCode()).as(String.valueOf(cash.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(new BigDecimal(source0(cash.getBody()).get("remaining").toString())).isEqualByComparingTo("0");
        assertThat(count("SELECT count(*) FROM invoice_payments WHERE invoice_id = ?::uuid AND method = 'cash' AND amount = -250", f.inv())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.refund_paid_cash' AND entity_id = ?::uuid",
                f.e().tenant().id(), req)).isEqualTo(1);
    }

    @Test
    void aGatewayThatRefusesOutrightFailsTheAttemptWithItsReason() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        FakePaymentGateway.refuseRefunds = "Refunds are disabled for this account";
        try {
            ResponseEntity<Map> r = toSource(f.manager(), req, f.paymentId(), 400);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(r.getBody()).containsEntry("status", "failed").containsEntry("failureReason", "Refunds are disabled for this account");
        } finally {
            FakePaymentGateway.refuseRefunds = null;
        }
        assertThat(toSource(f.manager(), req, f.paymentId(), 400).getBody().get("status")).isEqualTo("processing"); // retry works
        assertThat(negatives(f)).isZero();
    }

    @Test
    void moreThanIsRefundableIs422IncludingAfterAPartialRefund() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        assertThat(toSource(f.manager(), req, f.paymentId(), 400.01).getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
        Object part = toSource(f.manager(), req, f.paymentId(), 150).getBody().get("gatewayRefundId");
        ResponseEntity<Map> inFlight = toSource(f.manager(), req, f.paymentId(), 250.01); // 150 still processing counts
        assertThat(inFlight.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(inFlight.getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
        webhook(f.e(), f.secret(), FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", providerId(part), 15000, null));
        assertThat(toSource(f.manager(), req, f.paymentId(), 250.01).getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE"); // 150 refunded counts
        assertThat(toSource(f.manager(), req, f.paymentId(), 250).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(toSource(f.manager(), req, f.paymentId(), 0.01).getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
    }

    @Test
    void aCashPaymentIs409NotGatewayPayment() {
        Env e = env();
        String inv = invoice(e, patient(e), "CONS");
        assertThat(pay(e, inv, 400).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String pay = su().queryForObject("SELECT id::text FROM invoice_payments WHERE invoice_id = ?::uuid", String.class, inv);
        Fx f = new Fx(e, null, inv, pay, billingToken(e, "Approver", true, false, true));
        String req = approved(f, pay, 100);
        ResponseEntity<Map> r = toSource(f.manager(), req, pay, 100);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("NOT_GATEWAY_PAYMENT");
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", e.tenant().id())).isZero();
    }

    @Test
    void theSameIdempotencyKeyStartsOneRefund() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        String key = UUID.randomUUID().toString();
        Object a = toSource(f.manager(), req, f.paymentId(), 100, key).getBody().get("gatewayRefundId");
        Object b = toSource(f.manager(), req, f.paymentId(), 100, key).getBody().get("gatewayRefundId");
        assertThat(b).isEqualTo(a);
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isEqualTo(1);
    }

    @Test
    void withoutBillingApproveIs403AndAnotherClinicSeesNothing() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        String clerk = billingToken(f.e(), "Clerk", true, true, false);
        assertThat(toSource(clerk, req, f.paymentId(), 400).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isZero();
        toSource(f.manager(), req, f.paymentId(), 400);

        Env other = env();
        assertThat(toSource(other.ownerToken(), req, f.paymentId(), 400).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/billing/refund-requests/" + req + "/sources", HttpMethod.GET, authed(other.ownerToken()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // RLS: the other clinic's session sees no gateway_refunds rows, this clinic's sees its one
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM gateway_refunds", Long.class))).isZero();
        assertThat(inTenantTx(f.e().tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM gateway_refunds", Long.class))).isEqualTo(1);
    }

    // FIN-021-D5: the gateway accepts, then the call times out. The attempt stays processing (still counts), a retry cannot refund
    // the same money again, and the webhook naming our receipt settles it: one gateway refund, one negative payment.
    @Test
    void aTimeoutAfterTheGatewayAcceptedRefundsOnceEvenWhenRetried() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        UUID tenant = f.e().tenant().id();
        ResponseEntity<Map> first;
        FakePaymentGateway.acceptThenFail = true;
        try {
            first = toSource(f.manager(), req, f.paymentId(), 400);
        } finally {
            FakePaymentGateway.acceptThenFail = false;
        }
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(first.getBody()).containsEntry("status", "processing");
        Object id = first.getBody().get("gatewayRefundId");

        ResponseEntity<Map> retry = toSource(f.manager(), req, f.paymentId(), 400);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(retry.getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", tenant)).isEqualTo(1);
        assertThat(FakePaymentGateway.ACCEPTED.values().stream().filter(tenant::equals).count()).isEqualTo(1);

        String body = FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", providerId(id), 40000, null,
                UUID.fromString(id.toString()));
        assertThat(webhook(f.e(), f.secret(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT status FROM gateway_refunds WHERE id = ?::uuid", String.class, id)).isEqualTo("processed");
        assertThat(negatives(f)).isEqualTo(1);

        webhook(f.e(), f.secret(), body); // redelivery
        assertThat(toSource(f.manager(), req, f.paymentId(), 400).getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
        assertThat(negatives(f)).isEqualTo(1);
        assertThat(FakePaymentGateway.ACCEPTED.values().stream().filter(tenant::equals).count()).isEqualTo(1);
    }
}
