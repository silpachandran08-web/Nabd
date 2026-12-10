package com.nabd.hms.billing.gateway;

import com.nabd.hms.billing.PaymentGatewayPort;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-020: the production Razorpay adapter of the payment-intent port, against the local fake Razorpay server. */
class Fin020RazorpayPortTest extends S16E16FakeServicesBase {

    @Autowired RazorpayPaymentPort port;

    private UUID connectedTenant() {
        UUID t = seedTenant().id();
        String ref = "gateway-razorpay-" + UUID.randomUUID();
        new JdbcTemplate(superuserDataSource()).update("INSERT INTO payment_gateway_accounts (tenant_id, provider, secret_ref, status) VALUES (?, 'razorpay', ?, 'verified')", t, ref);
        VAULT.put(t + "/" + ref, "{\"keyId\":\"" + KEY_ID + "\",\"keySecret\":\"" + KEY_SECRET + "\"}");
        return t;
    }

    @Test
    void createsAQrAndALinkForTheExactAmountOutsideATransactionWithoutPhi() {
        UUID t = connectedTenant();
        assertThat(inTenantTx(t, () -> port.connected(t))).isTrue();
        assertThat(inTenantTx(seedTenant().id(), () -> port.connected(t))).as("another clinic is not connected").isFalse();
        RAZORPAY_SEEN.clear();
        UUID intent = UUID.randomUUID();
        Instant exp = Instant.now().plus(10, ChronoUnit.MINUTES);
        PaymentGatewayPort.Order qr = port.createOrder(t, intent, 123450, "INR", "qr", exp);
        assertThat(qr.providerOrderId()).isEqualTo("qr_test1");
        assertThat(qr.qrPayload()).isEqualTo("https://rzp.io/qr/test1");
        PaymentGatewayPort.Order link = port.createOrder(t, intent, 50000, "INR", "link", exp);
        assertThat(link.url()).isEqualTo("https://rzp.io/i/test1");
        assertThat(RAZORPAY_SEEN).anyMatch(s -> s.startsWith("POST /v1/payments/qr_codes") && s.contains("\"payment_amount\":123450") && s.contains("\"fixed_amount\":true")
                && s.contains("\"close_by\":" + exp.getEpochSecond()));
        assertThat(RAZORPAY_SEEN).anyMatch(s -> s.startsWith("POST /v1/payment_links") && s.contains("\"amount\":50000") && s.contains("\"expire_by\":" + exp.getEpochSecond())
                && s.contains("\"reference_id\":\"" + intent + "\""));
    }

    @Test
    void reconciliationReadsAPaidQrAndAPaidLinkAndWebhookSecretNeedsRegistration() {
        UUID t = connectedTenant();
        assertThat(port.fetchOrder(t, "qr_test1")).isEqualTo(new PaymentGatewayPort.OrderState(true, false, "pay_qr1"));
        assertThat(port.fetchOrder(t, "plink_test1")).isEqualTo(new PaymentGatewayPort.OrderState(true, false, "pay_link1"));
        assertThat(inTenantTx(t, () -> port.webhookSecret(t))).as("no webhook registered yet: every webhook is refused").isEmpty();
        String ref = new JdbcTemplate(superuserDataSource()).queryForObject("SELECT secret_ref FROM payment_gateway_accounts WHERE tenant_id = ?", String.class, t);
        VAULT.put(t + "/" + ref + "-webhook", "whsec");
        assertThat(inTenantTx(t, () -> port.webhookSecret(t))).hasValueSatisfying(b -> assertThat(new String(b)).isEqualTo("whsec"));
    }

    @Test
    void parsesRazorpayWebhooksIntoTheNeutralEventsAndDedupesOnTheProviderIds() {
        RazorpayPaymentPort p = new RazorpayPaymentPort(null, null, null);
        var paid = p.parse(("{\"event\":\"payment_link.paid\",\"payload\":{\"payment_link\":{\"entity\":{\"id\":\"plink_1\"}},\"payment\":{\"entity\":{\"id\":\"pay_1\",\"amount\":50000}}}}").getBytes());
        assertThat(paid.type()).isEqualTo("order.paid");
        assertThat(paid.providerOrderId()).isEqualTo("plink_1");
        assertThat(paid.gatewayRef()).isEqualTo("pay_1");
        assertThat(paid.amountMinor()).isEqualTo(50000L);
        var again = p.parse(("{\"event\":\"payment_link.paid\",\"payload\":{\"payment_link\":{\"entity\":{\"id\":\"plink_1\"}},\"payment\":{\"entity\":{\"id\":\"pay_1\",\"amount\":50000}}}}").getBytes());
        assertThat(again.eventId()).as("a redelivery has the same event id").isEqualTo(paid.eventId());
        var qr = p.parse("{\"event\":\"qr_code.credited\",\"payload\":{\"qr_code\":{\"entity\":{\"id\":\"qr_1\"}},\"payment\":{\"entity\":{\"id\":\"pay_2\",\"amount\":100}}}}".getBytes());
        assertThat(qr.type()).isEqualTo("payment.captured");
        assertThat(qr.providerOrderId()).isEqualTo("qr_1");
        var refund = p.parse("{\"event\":\"refund.processed\",\"payload\":{\"refund\":{\"entity\":{\"id\":\"rfnd_1\",\"amount\":10,\"receipt\":\"r-1\",\"status\":\"processed\"}}}}".getBytes());
        assertThat(refund.type()).isEqualTo("refund.processed");
        assertThat(refund.gatewayRef()).isEqualTo("rfnd_1");
        assertThat(refund.refundRef()).isEqualTo("r-1");
        assertThat(p.parse("{\"event\":\"order.something\"}".getBytes()).type()).isEqualTo("order.something");
    }
}
