package com.nabd.hms.billing;

import com.nabd.hms.billing.document.S15BillingTestBase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-021 QA (independent of the engineer's tests): refund to source money rules, webhook hardening, isolation, audit, event contract. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S28QaFin021RefundApiTest extends S15BillingTestBase {

    private record Fx(Env e, byte[] secret, String inv, String paymentId, String approver) {
    }

    private static final String UUID_RE = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$";

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private long count(String sql, Object... args) {
        return su().queryForObject(sql, Long.class, args);
    }

    private ResponseEntity<Map> webhook(UUID tenantPath, byte[] secret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(secret, body));
        return exchange("/v1/billing/gateway-webhooks/fake/" + tenantPath, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private Fx paidByGateway() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String intent = (String) exchange("/v1/billing/invoices/" + inv + "/payment-intents", HttpMethod.POST,
                authedJsonBody(e.ownerToken(), Map.of("kind", "qr")), Map.class).getBody().get("intentId");
        assertThat(webhook(e.tenant().id(), secret, FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + intent.replace("-", ""), 40000))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String pay = su().queryForObject("SELECT id::text FROM invoice_payments WHERE invoice_id = ?::uuid", String.class, inv);
        return new Fx(e, secret, inv, pay, billingToken(e, "QaApprover", true, false, true));
    }

    private String request(Fx f, String paymentId, double amount) {
        Map<String, Object> b = new HashMap<>(Map.of("amount", amount, "reasonCode", "goodwill", "note", "qa",
                "refundTo", List.of(Map.of("paymentId", paymentId, "amount", amount))));
        ResponseEntity<Map> r = exchange("/v1/billing/invoices/" + f.inv() + "/refund-requests", HttpMethod.POST, authedJsonBody(f.e().ownerToken(), b), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String approved(Fx f, String paymentId, double amount) {
        String id = request(f, paymentId, amount);
        ResponseEntity<Map> a = exchange("/v1/billing/refund-requests/" + id + "/approve", HttpMethod.POST,
                authedJsonBody(f.approver(), Map.of("expectedAmount", amount)), Map.class);
        assertThat(a.getStatusCode()).as(String.valueOf(a.getBody())).isEqualTo(HttpStatus.OK);
        return id;
    }

    private ResponseEntity<Map> post(String token, String requestId, String action, String paymentId, Object amount) {
        HttpEntity<?> req = authedJsonBody(token, Map.of("paymentId", paymentId, "amount", amount));
        HttpHeaders h = new HttpHeaders();
        h.putAll(req.getHeaders());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange("/v1/billing/refund-requests/" + requestId + "/" + action, HttpMethod.POST, new HttpEntity<>(req.getBody(), h), Map.class);
    }

    private ResponseEntity<Map> toSource(String token, String requestId, String paymentId, Object amount) {
        return post(token, requestId, "gateway-refund", paymentId, amount);
    }

    private static String providerId(Object gatewayRefundId) {
        return "rfnd_" + gatewayRefundId.toString().replace("-", "");
    }

    private String processed(Fx f, Object grId, long minor) {
        String body = FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", providerId(grId), minor, null);
        assertThat(webhook(f.e().tenant().id(), f.secret(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        return body;
    }

    private List<BigDecimal> negatives(Fx f) {
        return su().queryForList("SELECT amount FROM invoice_payments WHERE invoice_id = ?::uuid AND amount < 0 ORDER BY amount", BigDecimal.class, f.inv());
    }

    private String status(Object grId) {
        return su().queryForObject("SELECT status FROM gateway_refunds WHERE id = ?::uuid", String.class, grId.toString());
    }

    // money: exact minor units survive end to end; partial refunds and in-flight ones both count against the room
    @Test
    void exactMinorUnitsAndPartialRefundsThenExceedsIs422() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        ResponseEntity<Map> a = toSource(f.approver(), req, f.paymentId(), new BigDecimal("123.45"));
        assertThat(a.getStatusCode()).as(String.valueOf(a.getBody())).isEqualTo(HttpStatus.ACCEPTED);
        Object grA = a.getBody().get("gatewayRefundId");
        assertThat(count("SELECT amount_minor FROM gateway_refunds WHERE id = ?::uuid", grA.toString())).isEqualTo(12345L);
        processed(f, grA, 12345);
        assertThat(negatives(f)).singleElement().satisfies(n -> assertThat(n).isEqualByComparingTo("-123.45"));

        ResponseEntity<Map> over = toSource(f.approver(), req, f.paymentId(), new BigDecimal("276.56"));
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(over.getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
        Object grB = toSource(f.approver(), req, f.paymentId(), new BigDecimal("276.55")).getBody().get("gatewayRefundId");
        assertThat(toSource(f.approver(), req, f.paymentId(), new BigDecimal("0.01")).getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE"); // in flight counts
        processed(f, grB, 27655);
        assertThat(negatives(f)).hasSize(2);
        assertThat(negatives(f).stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("-400.00");
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isEqualTo(2);
    }

    // money: two refunds racing (different idempotency keys) that together exceed the allocation: exactly one starts
    @Test
    void twoConcurrentRefundsThatTogetherExceedTheRoomStartOnlyOne() throws Exception {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> out = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                out.add(pool.submit(() -> {
                    go.await();
                    return toSource(f.approver(), req, f.paymentId(), 300);
                }));
            }
            go.countDown();
            List<Integer> codes = new ArrayList<>();
            for (Future<ResponseEntity<Map>> r : out) codes.add(r.get().getStatusCode().value());
            assertThat(codes).containsExactlyInAnyOrder(202, 422);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isEqualTo(1);
        assertThat(count("SELECT COALESCE(SUM(amount_minor),0) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isEqualTo(30000L);
    }

    // money: zero, negative, sub-minor and missing amounts are 4xx and start nothing
    @Test
    void zeroNegativeAndMissingAmountsAre4xxAndStartNothing() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        for (Object amt : new Object[]{0, -5, new BigDecimal("0.001"), "abc"}) {
            ResponseEntity<Map> r = toSource(f.approver(), req, f.paymentId(), amt);
            assertThat(r.getStatusCode().is4xxClientError()).as(amt + " -> " + r.getStatusCode() + " " + r.getBody()).isTrue();
        }
        ResponseEntity<Map> noAmount = exchange("/v1/billing/refund-requests/" + req + "/gateway-refund", HttpMethod.POST,
                authedJsonBodyWithHeader(f.approver(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("paymentId", f.paymentId())), Map.class);
        assertThat(noAmount.getStatusCode().is4xxClientError()).isTrue();
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isZero();
    }

    // FIN-021-D3: an amount too large for a long (minor units) is a 500 (ArithmeticException from Money.of), not 4xx
    @Test
    @Disabled("FIN-021-D3 open") // Low: 500 instead of 4xx on an out-of-range amount
    void aHugeAmountIs4xxNot500() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        ResponseEntity<Map> r = toSource(f.approver(), req, f.paymentId(), new BigDecimal("100000000000000000000"));
        assertThat(r.getStatusCode().is4xxClientError()).as(r.getStatusCode() + " " + r.getBody()).isTrue();
    }

    // a request that is not approved, or a payment the request did not allocate to, starts nothing
    @Test
    void aPendingRequestIs409AndAnUnallocatedPaymentIs422() {
        Fx f = paidByGateway();
        String pending = request(f, f.paymentId(), 100);
        ResponseEntity<Map> r = toSource(f.approver(), pending, f.paymentId(), 100);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("REQUEST_NOT_APPROVED");
        ResponseEntity<Map> other = toSource(f.approver(), pending, UUID.randomUUID().toString(), 100);
        assertThat(other.getStatusCode().is4xxClientError()).isTrue();
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isZero();
    }

    // webhooks: unknown refund id, another clinic's refund id, a bad signature, a wrong-tenant secret: 200/401, no state change, no 500
    @Test
    void webhooksThatMatchNothingChangeNothing() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        Object gr = toSource(f.approver(), req, f.paymentId(), 400).getBody().get("gatewayRefundId");
        UUID a = f.e().tenant().id();

        ResponseEntity<Map> unknown = webhook(a, f.secret(), FakePaymentGateway.refundEvent("u" + UUID.randomUUID(), "refund.processed", "rfnd_nope", 40000, null));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.OK);

        Env b = env();
        byte[] secretB = FakePaymentGateway.connect(b.tenant().id());
        String foreign = FakePaymentGateway.refundEvent("x" + UUID.randomUUID(), "refund.processed", providerId(gr), 40000, null);
        assertThat(webhook(b.tenant().id(), secretB, foreign).getStatusCode()).isEqualTo(HttpStatus.OK); // B's endpoint cannot see A's refund
        assertThat(webhook(a, secretB, foreign).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED); // B's secret on A's endpoint

        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", "deadbeef");
        String forged = FakePaymentGateway.refundEvent("f" + UUID.randomUUID(), "refund.processed", providerId(gr), 40000, null);
        assertThat(exchange("/v1/billing/gateway-webhooks/fake/" + a, HttpMethod.POST, new HttpEntity<>(forged, h), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(status(gr)).isEqualTo("processing");
        assertThat(negatives(f)).isEmpty();
        assertThat(count("SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'billing.gateway_refund.processed.v1' AND tenant_id IN (?, ?)",
                a, b.tenant().id())).isZero();

        processed(f, gr, 40000); // the genuine one still lands once
        assertThat(negatives(f)).hasSize(1);
        assertThat(status(gr)).isEqualTo("processed");
        // a late refund.failed for an already processed refund is ignored
        webhook(a, f.secret(), FakePaymentGateway.refundEvent("lf" + UUID.randomUUID(), "refund.failed", providerId(gr), 40000, "late"));
        assertThat(status(gr)).isEqualTo("processed");
        assertThat(negatives(f)).hasSize(1);
    }

    // failure then retry: one refund only, and a stray "processed" for the failed attempt does not pay twice
    @Test
    void aFailureThenARetryGivesASingleRefund() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        Object first = toSource(f.approver(), req, f.paymentId(), 400).getBody().get("gatewayRefundId");
        String failed = FakePaymentGateway.refundEvent("rf" + UUID.randomUUID(), "refund.failed", providerId(first), 40000, "Bank declined");
        webhook(f.e().tenant().id(), f.secret(), failed);
        webhook(f.e().tenant().id(), f.secret(), failed);
        assertThat(status(first)).isEqualTo("failed");
        ResponseEntity<Map> retry = toSource(f.approver(), req, f.paymentId(), 400);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        Object second = retry.getBody().get("gatewayRefundId");
        processed(f, second, 40000);
        processed(f, first, 40000); // stray success for the failed attempt
        assertThat(negatives(f)).singleElement().satisfies(n -> assertThat(n).isEqualByComparingTo("-400"));
        assertThat(status(first)).isEqualTo("failed");
        assertThat(toSource(f.approver(), req, f.paymentId(), 0.01).getBody().get("code")).isEqualTo("EXCEEDS_REFUNDABLE");
    }

    // NFR: the gateway refund call runs with no DB transaction open on the thread
    @Test
    void theGatewayRefundCallRunsOutsideADbTransaction() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        FakePaymentGateway.refundCalledInTx = null;
        assertThat(toSource(f.approver(), req, f.paymentId(), 100).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(FakePaymentGateway.refundCalledInTx).isFalse();
    }

    // access: billing:approve for both payouts, billing:view for the sources; another clinic sees 404 and no rows
    @Test
    void permissionsAndIsolation() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        String clerk = billingToken(f.e(), "QaClerk", true, true, false);
        assertThat(post(clerk, req, "cash-refund", f.paymentId(), 10).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(toSource(clerk, req, f.paymentId(), 10).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID noBilling = seedRole(f.e().tenant().id(), "QaNoBilling", false, fullGrant("queue"));
        String nb = loginAndGetAccessToken(seedStaff(f.e().tenant(), noBilling, "nb" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(exchange("/v1/billing/refund-requests/" + req + "/sources", HttpMethod.GET, authed(nb), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/billing/refund-requests/" + req + "/sources", HttpMethod.GET, authed(clerk), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ?", f.e().tenant().id())).isZero();
        assertThat(negatives(f)).isEmpty();

        Object gr = toSource(f.approver(), req, f.paymentId(), 400).getBody().get("gatewayRefundId");
        Env other = env();
        assertThat(post(other.ownerToken(), req, "cash-refund", f.paymentId(), 10).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM gateway_refunds WHERE id = ?::uuid", Long.class, gr.toString()))).isZero();
        // RLS WITH CHECK: another clinic's session cannot write a row for this clinic
        UUID a = f.e().tenant().id();
        String refused;
        try {
            inTenantTx(other.tenant().id(), () -> jdbc.update("INSERT INTO gateway_refunds (tenant_id, payment_id, provider, amount_minor, currency) VALUES (?, ?::uuid, 'fake', 1, 'INR')",
                    a, f.paymentId()));
            refused = "inserted";
        } catch (RuntimeException e) {
            refused = String.valueOf(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e).getMessage()); // Spring maps 42501 to BadSqlGrammarException
        }
        assertThat(refused).contains("row-level security");
    }

    // audit + event: every state change audited; the event carries ids and amounts only, exactly as its schema says
    @Test
    void auditRowsAndTheProcessedEventMatchItsSchema() {
        Fx f = paidByGateway();
        String req = approved(f, f.paymentId(), 400);
        Object gr = toSource(f.approver(), req, f.paymentId(), 400).getBody().get("gatewayRefundId");
        processed(f, gr, 40000);
        UUID t = f.e().tenant().id();
        assertThat(su().queryForList("SELECT action FROM audit_log WHERE tenant_id = ? AND action LIKE 'billing.gateway_refund_%'", String.class, t))
                .containsExactlyInAnyOrder("billing.gateway_refund_requested", "billing.gateway_refund_processed");

        List<Map<String, Object>> rows = su().queryForList("SELECT envelope::text AS env FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'billing.gateway_refund.processed.v1'", t);
        assertThat(rows).hasSize(1);
        Map<String, Object> env = objectMapper.readValue((String) rows.get(0).get("env"), Map.class);
        Map<String, Object> data = (Map<String, Object>) env.get("data");
        assertThat(Set.of("tenantId", "gatewayRefundId", "refundRequestId", "amountMinor", "source", "version")).containsAll(data.keySet());
        assertThat(data.keySet()).contains("tenantId", "gatewayRefundId", "amountMinor", "source", "version");
        assertThat((String) data.get("tenantId")).matches(UUID_RE).isEqualTo(t.toString());
        assertThat((String) data.get("gatewayRefundId")).matches(UUID_RE).isEqualTo(gr.toString());
        assertThat((String) data.get("refundRequestId")).isEqualTo(req);
        assertThat(((Number) data.get("amountMinor")).longValue()).isEqualTo(40000L);
        assertThat(data.get("source")).isEqualTo("payment");
        assertThat(data.get("version")).isInstanceOf(Number.class);

        // the cash path is audited as well
        Fx g = paidByGateway();
        String req2 = approved(g, g.paymentId(), 400);
        assertThat(post(g.approver(), req2, "cash-refund", g.paymentId(), 50).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.refund_paid_cash'", g.e().tenant().id())).isEqualTo(1);
    }
}
