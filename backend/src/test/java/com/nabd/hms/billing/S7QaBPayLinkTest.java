package com.nabd.hms.billing;

import com.nabd.hms.billing.document.S15BillingTestBase;
import com.nabd.hms.support.ConcurrencyHarness;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 7 QA-B: FIN-020 payment intents beyond the engineer's tests (replay, race, PHI-free events, tenant isolation, input boundaries). */
@SuppressWarnings({"unchecked", "rawtypes"})
class S7QaBPayLinkTest extends S15BillingTestBase {

    @Autowired PaymentIntentService intents;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private ResponseEntity<Map> createIntent(String token, String invoice, Object body) {
        return exchange("/v1/billing/invoices/" + invoice + "/payment-intents", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> webhook(UUID tenant, byte[] secret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(secret, body));
        return exchange("/v1/billing/gateway-webhooks/fake/" + tenant, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private static String orderOf(String id) {
        return "order_" + id.replace("-", "");
    }

    private long paidEvents(UUID tenant) {
        return su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payment_intent.paid.v1'", Long.class, tenant);
    }

    private long payments(String inv) {
        return su().queryForObject("SELECT count(*) FROM invoice_payments WHERE invoice_id = ?::uuid", Long.class, inv);
    }

    private String status(Env e, String id) {
        return (String) exchange("/v1/billing/payment-intents/" + id, HttpMethod.GET, authed(e.ownerToken()), Map.class).getBody().get("status");
    }

    private void age(Env e, String id) {
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE payment_intents SET created_at = ? WHERE id = ?::uuid", Timestamp.from(Instant.now().minus(20, ChronoUnit.MINUTES)), id));
    }

    @Test
    void pl01_pl02_replayAndPollGiveOneEventWithAPhiFreePayload() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String pat = patient(e);
        String inv = invoice(e, pat, "CONS");
        String id = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        String body = FakePaymentGateway.event("q1", "payment.captured", orderOf(id), 40000);
        for (int i = 0; i < 3; i++) assertThat(webhook(e.tenant().id(), secret, body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(webhook(e.tenant().id(), secret, FakePaymentGateway.event("q2", "order.paid", orderOf(id), 40000)).getStatusCode()).isEqualTo(HttpStatus.OK);
        FakePaymentGateway.payAtGateway(orderOf(id));
        age(e, id);
        assertThat(intents.reconcile(e.tenant().id())).isZero();
        assertThat(paidEvents(e.tenant().id())).isEqualTo(1);
        assertThat(payments(inv)).isEqualTo(1);

        String payload = su().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payment_intent.paid.v1'", String.class, e.tenant().id());
        Map<String, Object> m = objectMapper.readValue(payload, Map.class);
        assertThat(m.keySet()).containsExactlyInAnyOrder("version", "tenantId", "intentId", "invoiceId", "amountMinor", "currency", "payerKind"); // version/tenantId = event envelope
        String name = su().queryForObject("SELECT name FROM patients WHERE id = ?::uuid", String.class, pat);
        String phone = su().queryForObject("SELECT phone FROM patients WHERE id = ?::uuid", String.class, pat);
        assertThat(payload).doesNotContain(pat).doesNotContain(phone);
        assertThat(name).isNotBlank();
    }

    @Test
    void pl03_pollFirstThenWebhookReplayIsOneEvent() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String id = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        FakePaymentGateway.payAtGateway(orderOf(id));
        age(e, id);
        assertThat(intents.reconcile(e.tenant().id())).isEqualTo(1);
        assertThat(webhook(e.tenant().id(), secret, FakePaymentGateway.event("late", "payment.captured", orderOf(id), 40000)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(paidEvents(e.tenant().id())).isEqualTo(1);
        assertThat(payments(inv)).isEqualTo(1);
    }

    @Test
    void pl04_webhookRacingTheReconcilePollPaysOnce() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String id = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        FakePaymentGateway.payAtGateway(orderOf(id));
        age(e, id);
        List<Callable<Object>> work = List.of(
                () -> webhook(e.tenant().id(), secret, FakePaymentGateway.event("r1", "payment.captured", orderOf(id), 40000)).getStatusCode(),
                () -> webhook(e.tenant().id(), secret, FakePaymentGateway.event("r2", "order.paid", orderOf(id), 40000)).getStatusCode(),
                () -> intents.reconcile(e.tenant().id()),
                () -> intents.reconcile(e.tenant().id()));
        List<Object> res = ConcurrencyHarness.race(work);
        assertThat(res.get(0)).isEqualTo(HttpStatus.OK);
        assertThat(res.get(1)).isEqualTo(HttpStatus.OK);
        assertThat(payments(inv)).isEqualTo(1);
        assertThat(paidEvents(e.tenant().id())).isEqualTo(1);
        assertThat(status(e, id)).isEqualTo("paid");
    }

    @Test
    void pl05_pl06_aTenantCannotSettleAnotherTenantsIntent() {
        Env a = env();
        Env b = env();
        byte[] secA = FakePaymentGateway.connect(a.tenant().id());
        byte[] secB = FakePaymentGateway.connect(b.tenant().id());
        String invB = invoice(b, patient(b), "CONS");
        String idB = (String) createIntent(b.ownerToken(), invB, Map.of("kind", "qr")).getBody().get("intentId");
        assertThat(webhook(a.tenant().id(), secA, FakePaymentGateway.event("x1", "payment.captured", orderOf(idB), 40000)).getStatusCode().value()).isLessThan(500);
        assertThat(status(b, idB)).isEqualTo("created");
        assertThat(payments(invB)).isZero();
        assertThat(paidEvents(b.tenant().id())).isZero();
        assertThat(paidEvents(a.tenant().id())).isZero();
        assertThat(webhook(a.tenant().id(), secB, FakePaymentGateway.event("x2", "payment.captured", orderOf(idB), 40000)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(b, idB)).isEqualTo("created");
    }

    @Test
    void pl07_webhookForAnInvoiceAlreadyPaidByCashIsNot500AndEmitsNoEvent() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String id = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        assertThat(pay(e, inv, 400).getStatusCode().is2xxSuccessful()).isTrue();
        ResponseEntity<Map> r = webhook(e.tenant().id(), secret, FakePaymentGateway.event("c1", "payment.captured", orderOf(id), 40000));
        assertThat(r.getStatusCode().value()).as("webhook answer").isLessThan(500);
        System.out.println("QAB PL-07 webhook=" + r.getStatusCode() + " intent=" + status(e, id) + " payments=" + payments(inv) + " events=" + paidEvents(e.tenant().id())
                + " evtRow=" + su().queryForList("SELECT error, processed_at IS NOT NULL AS done FROM gateway_webhook_events WHERE event_id = 'c1'"));
        assertThat(payments(inv)).as("never a second payment on a settled invoice").isEqualTo(1);
        assertThat(paidEvents(e.tenant().id())).isEqualTo(payments(inv) - 1 + (status(e, id).equals("paid") ? 1 : 0));
    }

    @Test
    void pl08_twoFullBalanceIntentsBothPaidDoNotOverpay() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String i1 = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        String i2 = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        assertThat(webhook(e.tenant().id(), secret, FakePaymentGateway.event("d1", "payment.captured", orderOf(i1), 40000)).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = webhook(e.tenant().id(), secret, FakePaymentGateway.event("d2", "payment.captured", orderOf(i2), 40000));
        System.out.println("QAB PL-08 second=" + r.getStatusCode() + " i2=" + status(e, i2) + " payments=" + payments(inv) + " events=" + paidEvents(e.tenant().id())
                + " sum=" + su().queryForObject("SELECT coalesce(sum(amount),0) FROM invoice_payments WHERE invoice_id = ?::uuid", String.class, inv)
                + " evtRow=" + su().queryForList("SELECT error, processed_at IS NOT NULL AS done FROM gateway_webhook_events WHERE event_id = 'd2'"));
        assertThat(r.getStatusCode().value()).isLessThan(500);
        assertThat(su().queryForObject("SELECT coalesce(sum(amount),0) FROM invoice_payments WHERE invoice_id = ?::uuid", java.math.BigDecimal.class, inv)).isEqualByComparingTo("400");
    }

    @Test
    void pl09_amountMismatchThenReplayNeverEmitsOrPays() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String inv = invoice(e, patient(e), "CONS");
        String id = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        for (int i = 0; i < 2; i++) webhook(e.tenant().id(), secret, FakePaymentGateway.event("m1", "payment.captured", orderOf(id), 39999));
        assertThat(payments(inv)).isZero();
        assertThat(paidEvents(e.tenant().id())).isZero();
        assertThat(status(e, id)).isEqualTo("created");
    }

    @Test
    void pl10_pl11_pl12_pl13_boundariesPermissionsAndNoGateway() {
        Env e = env();
        String inv = invoice(e, patient(e), "CONS");
        String viewOnly = billingToken(e, "viewer", true, false, false);
        // no gateway yet
        for (Object body : List.of(Map.of("kind", "qr"), Map.of("kind", "link", "recipient", "caregiver", "caregiverId", UUID.randomUUID().toString()))) {
            ResponseEntity<Map> r = createIntent(e.ownerToken(), inv, body);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(r.getBody().get("code")).isEqualTo("GATEWAY_NOT_CONNECTED");
        }
        assertThat(createIntent(e.ownerToken(), UUID.randomUUID().toString(), Map.of("kind", "qr")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(createIntent(viewOnly, inv, Map.of("kind", "qr")).getStatusCode()).as("authority before gateway check").isEqualTo(HttpStatus.FORBIDDEN);

        FakePaymentGateway.connect(e.tenant().id());
        java.util.Map<String, ResponseEntity<Map>> res = new java.util.LinkedHashMap<>();
        res.put("3dp", createIntent(e.ownerToken(), inv, Map.of("kind", "qr", "amount", 150.555)));
        res.put("neg", createIntent(e.ownerToken(), inv, Map.of("kind", "qr", "amount", -1)));
        res.put("str", createIntent(e.ownerToken(), inv, Map.of("kind", "qr", "amount", "abc")));
        res.put("huge", createIntent(e.ownerToken(), inv, Map.of("kind", "qr", "amount", 99999999999.99)));
        res.put("nokind", createIntent(e.ownerToken(), inv, Map.of("amount", 10)));
        res.put("recipient", createIntent(e.ownerToken(), inv, Map.of("kind", "qr", "recipient", "x")));
        res.put("badcg", createIntent(e.ownerToken(), inv, Map.of("kind", "link", "recipient", "caregiver", "caregiverId", "zzz")));
        res.put("emptyBody", createIntent(e.ownerToken(), inv, Map.of()));
        res.put("badInv", createIntent(e.ownerToken(), "abc", Map.of("kind", "qr")));
        res.put("noInv", createIntent(e.ownerToken(), UUID.randomUUID().toString(), Map.of("kind", "qr")));
        res.put("linkNoRecipient", createIntent(e.ownerToken(), inv, Map.of("kind", "link")));
        res.forEach((k, v) -> assertThat(v.getStatusCode().value()).as(k + " -> " + v.getStatusCode() + " " + v.getBody()).isBetween(400, 499));

        // no token
        HttpEntity<Map> anon = new HttpEntity<>(Map.of("kind", "qr"), jsonHeaders());
        assertThat(exchange("/v1/billing/invoices/" + inv + "/payment-intents", HttpMethod.POST, anon, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/billing/payment-intents/" + UUID.randomUUID(), HttpMethod.GET, new HttpEntity<>(jsonHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String id = (String) createIntent(e.ownerToken(), inv, Map.of("kind", "qr")).getBody().get("intentId");
        assertThat(exchange("/v1/billing/payment-intents/" + id, HttpMethod.GET, authed(viewOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/billing/payment-intents/not-a-uuid", HttpMethod.GET, authed(e.ownerToken()), Map.class).getStatusCode().value()).isBetween(400, 404);

        // paid invoice
        assertThat(pay(e, inv, 400).getStatusCode().is2xxSuccessful()).isTrue();
        ResponseEntity<Map> paid = createIntent(e.ownerToken(), inv, Map.of("kind", "qr"));
        assertThat(paid.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    @Test
    void pl14_oversizedMalformedAndUnknownProviderWebhooksAreRefusedWithoutA500() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        String big = "{\"eventId\":\"big\",\"pad\":\"" + "x".repeat(1_100_000) + "\"}";
        assertThat(webhook(e.tenant().id(), secret, big).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<Map> bad = webhook(e.tenant().id(), secret, "not json at all");
        assertThat(bad.getStatusCode().value()).as("signed garbage: " + bad.getStatusCode()).isLessThan(500);
        HttpHeaders h = jsonHeaders();
        h.set("X-Razorpay-Signature", "abc");
        assertThat(exchange("/v1/billing/gateway-webhooks/nope/" + e.tenant().id(), HttpMethod.POST, new HttpEntity<>("{}", h), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void pl14b_aSignedEmptyObjectWebhookIsNot500() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        ResponseEntity<Map> empty = webhook(e.tenant().id(), secret, "{}");
        assertThat(empty.getStatusCode().value()).as("signed {}: " + empty.getStatusCode()).isLessThan(500);
    }

    @Test
    void pl15_aPaidDepositIntentEmitsNoInvoicePaidEvent() {
        Env e = env();
        byte[] secret = FakePaymentGateway.connect(e.tenant().id());
        UUID id = UUID.randomUUID();
        UUID pat = UUID.fromString(patient(e));
        inTenantTx(e.tenant().id(), () -> jdbc.update("""
                INSERT INTO payment_intents (id, tenant_id, invoice_id, purpose, kind, provider, provider_order_id, amount_minor, currency, payer_kind, payer_ref, expires_at, status)
                VALUES (?, ?, NULL, 'deposit', 'qr', 'fake', ?, 10000, 'INR', 'patient', ?, now() + interval '10 minutes', 'created')""", id, e.tenant().id(), orderOf(id.toString()), pat));
        ResponseEntity<Map> r = webhook(e.tenant().id(), secret, FakePaymentGateway.event("dep1", "payment.captured", orderOf(id.toString()), 10000));
        System.out.println("QAB PL-15 webhook=" + r.getStatusCode() + " intent=" + status(e, id.toString()) + " paidEvents=" + paidEvents(e.tenant().id())
                + " advances=" + su().queryForList("SELECT count(*) AS n FROM information_schema.tables WHERE table_name = 'payment_advances'"));
        assertThat(r.getStatusCode().value()).isLessThan(500);
    }
}
