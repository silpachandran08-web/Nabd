package com.nabd.hms.billing;

import com.nabd.hms.billing.document.S15BillingTestBase;
import com.nabd.hms.billing.gateway.PaymentGateway.SettlementLine;
import com.nabd.hms.billing.gateway.PaymentGateway.SettlementReport;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.TenantScope;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-022: the daily settlement report: 120 matched lines tie out, and mismatch / unknown / unsettled are listed, never auto-corrected. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin022SettlementApiTest extends S15BillingTestBase {

    @Autowired SettlementService settlements;
    @Autowired TenantScope scope;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Kolkata"));
    }

    /** A gateway payment row on the invoice (what the webhook writes), {@code daysAgo} days old. */
    private void gatewayPayment(Env e, String invoice, String ref, String amount, int daysAgo) {
        su().update("INSERT INTO invoice_payments (tenant_id, invoice_id, method, amount, recorded_by, gateway, gateway_ref, recorded_at) VALUES (?,?::uuid,'upi',?::numeric,?,'razorpay',?, now() - make_interval(days => ?))",
                e.tenant().id(), invoice, amount, e.owner().id(), ref, daysAgo);
    }

    private void persist(Env e, SettlementReport r) {
        scope.run(e.tenant().id(), () -> settlements.persist(e.tenant().id(), r));
    }

    private Map<String, Object> get(String token, String path) {
        ResponseEntity<Map> r = exchange(path, HttpMethod.GET, authedJsonBody(token, null), Map.class);
        assertThat(r.getStatusCode()).as(path + " " + r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @Test
    void ac1_120UpiPaymentsMatchAndGrossFeesTaxNetTieToTheBankCredit() {
        Env e = env();
        String inv = invoice(e, patient(e), "CONS");
        List<SettlementLine> lines = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            gatewayPayment(e, inv, "pay_ok" + i, "10.00", 0);
            lines.add(new SettlementLine("pay_ok" + i, "payment", 1000, 20, 4));
        }
        persist(e, new SettlementReport("razorpay", "setl_1", today(), "INR", 120_000, 2_400, 480, 117_120, lines));

        Map<String, Object> page = get(e.ownerToken(), "/v1/billing/settlements");
        List<Map> items = (List<Map>) page.get("items");
        assertThat(items).hasSize(1);
        Map s = items.get(0);
        assertThat(s.get("matched")).isEqualTo(120);
        assertThat(s.get("exceptions")).isEqualTo(0);
        long gross = ((Number) s.get("grossMinor")).longValue(), fees = ((Number) s.get("feesMinor")).longValue(),
                tax = ((Number) s.get("taxOnFeesMinor")).longValue(), net = ((Number) s.get("netMinor")).longValue();
        assertThat(gross - fees - tax).isEqualTo(net).isEqualTo(117_120);

        // FRD reconciliation test: the day's gateway collections (day close) equal the gateway report's gross, shown apart from cash.
        Map gw = (Map) get(e.ownerToken(), "/v1/billing/day-close").get("gateway");
        assertThat(((Number) gw.get("collectedMinor")).longValue()).isEqualTo(gross);
        assertThat(gw.get("collectedCount")).isEqualTo(120);
        assertThat(((Number) gw.get("settledNetMinor")).longValue()).isEqualTo(net);
        assertThat(gw.get("exceptions")).isEqualTo(0);

        // idempotent per settlement id: a repeat run stores nothing twice
        persist(e, new SettlementReport("razorpay", "setl_1", today(), "INR", 120_000, 2_400, 480, 117_120, lines));
        assertThat(su().queryForObject("SELECT count(*) FROM gateway_settlements WHERE tenant_id = ?", Long.class, e.tenant().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM gateway_settlement_lines WHERE tenant_id = ?", Long.class, e.tenant().id())).isEqualTo(120);
    }

    @Test
    void sameAmountInAnotherCurrencyIsAMismatchNotAMatch() {
        Env e = env();
        String inv = invoice(e, patient(e), "CONS");
        gatewayPayment(e, inv, "pay_inr", "5.00", 0);
        persist(e, new SettlementReport("razorpay", "setl_cur", today(), "USD", 500, 10, 2, 488, List.of(new SettlementLine("pay_inr", "payment", 500, 10, 2))));
        assertThat(su().queryForObject("SELECT match_status FROM gateway_settlement_lines WHERE tenant_id = ? AND gateway_ref = 'pay_inr'", String.class, e.tenant().id())).isEqualTo("mismatch");
    }

    @Test
    void mismatchUnknownRefundAndAdjustmentAreListedAndALatePaymentIsPickedUpOnTheNextRun() {
        Env e = env();
        String inv = invoice(e, patient(e), "CONS");
        gatewayPayment(e, inv, "pay_same", "5.00", 0);
        gatewayPayment(e, inv, "pay_diff", "5.00", 0);
        UUID payId = su().queryForObject("SELECT id FROM invoice_payments WHERE tenant_id = ? AND gateway_ref = 'pay_same'", UUID.class, e.tenant().id());
        su().update("INSERT INTO gateway_refunds (tenant_id, payment_id, provider, provider_refund_id, amount_minor, currency, status) VALUES (?,?,'razorpay','rfnd_1',100,'INR','processed')", e.tenant().id(), payId);
        List<SettlementLine> lines = List.of(
                new SettlementLine("pay_same", "payment", 500, 10, 2),
                new SettlementLine("pay_diff", "payment", 450, 9, 2),            // Nabd recorded 500
                new SettlementLine("pay_unknown", "payment", 300, 6, 1),         // a credit Nabd has no payment for
                new SettlementLine("rfnd_1", "refund", 100, 0, 0),
                new SettlementLine("adj_1", "adjustment", -50, 0, 0));
        SettlementReport r = new SettlementReport("razorpay", "setl_2", today(), "INR", 500 + 450 + 300 - 100 - 50, 25, 5, 1100 - 30, lines);
        persist(e, r);

        Map<String, Object> page = get(e.ownerToken(), "/v1/billing/settlements?status=exceptions");
        Map s = ((List<Map>) page.get("items")).get(0);
        assertThat(s.get("matched")).isEqualTo(2);
        assertThat(s.get("exceptions")).isEqualTo(3);
        assertThat((List<Map>) get(e.ownerToken(), "/v1/billing/settlements?status=matched").get("items")).isEmpty();
        String id = (String) s.get("settlementId");

        Map<String, Map> byRef = new java.util.HashMap<>();
        ((List<Map>) get(e.ownerToken(), "/v1/billing/settlements/" + id + "/lines").get("items")).forEach(l -> byRef.put((String) l.get("gatewayRef"), l));
        assertThat(byRef.get("pay_same").get("matchStatus")).isEqualTo("matched");
        assertThat(byRef.get("pay_diff").get("matchStatus")).isEqualTo("mismatch");
        assertThat(byRef.get("pay_diff").get("nabdAmountMinor")).isEqualTo(500);
        assertThat(byRef.get("pay_unknown").get("matchStatus")).isEqualTo("unknown");
        assertThat(byRef.get("pay_unknown").get("paymentId")).isNull();
        assertThat(byRef.get("rfnd_1").get("matchStatus")).isEqualTo("matched");
        assertThat(byRef.get("adj_1").get("matchStatus")).isEqualTo("unknown");
        assertThat((List<Map>) get(e.ownerToken(), "/v1/billing/settlements/" + id + "/lines?status=unknown").get("items")).hasSize(2);

        // nothing auto-corrects money: the Nabd payments are exactly as they were
        assertThat(su().queryForObject("SELECT sum(amount_minor) FROM invoice_payments WHERE tenant_id = ? AND kind = 'payment'", Long.class, e.tenant().id())).isEqualTo(1000);

        // the payment Nabd was missing arrives late: the next run (same settlement) matches the line
        gatewayPayment(e, inv, "pay_unknown", "3.00", 0);
        persist(e, r);
        Map<String, Map> again = new java.util.HashMap<>();
        ((List<Map>) get(e.ownerToken(), "/v1/billing/settlements/" + id + "/lines").get("items")).forEach(l -> again.put((String) l.get("gatewayRef"), l));
        assertThat(again.get("pay_unknown").get("matchStatus")).isEqualTo("matched");
        assertThat(su().queryForObject("SELECT count(*) FROM gateway_settlement_lines WHERE tenant_id = ?", Long.class, e.tenant().id())).isEqualTo(5);
    }

    @Test
    void ac2_aPaymentNoSettlementNamesAfterThreeDaysIsUnsettled() {
        Env e = env();
        String inv = invoice(e, patient(e), "CONS");
        gatewayPayment(e, inv, "pay_old_missing", "7.00", 4);   // 4 days old, no settlement line
        gatewayPayment(e, inv, "pay_old_settled", "8.00", 4);   // 4 days old, settled
        gatewayPayment(e, inv, "pay_fresh", "9.00", 1);         // inside the 3 days
        persist(e, new SettlementReport("razorpay", "setl_3", today(), "INR", 800, 0, 0, 800, List.of(new SettlementLine("pay_old_settled", "payment", 800, 0, 0))));

        Map<String, Object> u = get(e.ownerToken(), "/v1/billing/settlements/unsettled");
        assertThat(u.get("total")).isEqualTo(1);
        assertThat(u.get("graceDays")).isEqualTo(3);
        Map row = ((List<Map>) u.get("items")).get(0);
        assertThat(row.get("gatewayRef")).isEqualTo("pay_old_missing");
        assertThat(((Number) row.get("amountMinor")).longValue()).isEqualTo(700);
        assertThat(row.get("invoiceId")).isEqualTo(inv);
        assertThat(((Map) get(e.ownerToken(), "/v1/billing/day-close").get("gateway")).get("unsettled")).isEqualTo(1);
    }

    @Test
    void ac3_aSettlementLineWithNoNabdPaymentIsAnUnknownCreditWithItsGatewayReference() {
        Env e = env();
        persist(e, new SettlementReport("razorpay", "setl_4", today(), "INR", 1234, 0, 0, 1234, List.of(new SettlementLine("pay_ghost", "payment", 1234, 0, 0))));
        Map s = ((List<Map>) get(e.ownerToken(), "/v1/billing/settlements").get("items")).get(0);
        Map line = ((List<Map>) get(e.ownerToken(), "/v1/billing/settlements/" + s.get("settlementId") + "/lines").get("items")).get(0);
        assertThat(line.get("matchStatus")).isEqualTo("unknown");
        assertThat(line.get("gatewayRef")).isEqualTo("pay_ghost");
        assertThat(((Map) get(e.ownerToken(), "/v1/billing/day-close").get("gateway")).get("exceptions")).isEqualTo(1);
    }

    @Test
    void aClinicWithNoConnectedGatewayFetchesNothing() {
        Env e = env();
        assertThat(settlements.sync(e.tenant().id(), today().minusDays(1))).isZero();
        assertThat(get(e.ownerToken(), "/v1/billing/settlements").get("items")).isEqualTo(List.of());
    }

    @Test
    void onlyTheOwnerSideSeesItAndAnotherClinicSeesNothing() {
        Env e = env();
        Env other = env();
        persist(e, new SettlementReport("razorpay", "setl_5", today(), "INR", 100, 0, 0, 100, List.of(new SettlementLine("pay_x", "payment", 100, 0, 0))));
        String id = (String) ((List<Map>) get(e.ownerToken(), "/v1/billing/settlements").get("items")).get(0).get("settlementId");

        String receptionist = billingToken(e, "Desk", true, true, true);                       // billing:approve, no reports:view
        UUID docRole = seedRole(e.tenant().id(), "Doc", false, new ModuleGrant("reports", true, false, false, false, false, false, false));
        String reportsOnly = loginAndGetAccessToken(seedStaff(e.tenant(), docRole, "doc" + e.tenant().id() + "@a.com", phone(), false)); // reports:view, no billing:approve
        for (String t : new String[]{receptionist, reportsOnly}) {
            assertThat(exchange("/v1/billing/settlements", HttpMethod.GET, authedJsonBody(t, null), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/billing/settlements/" + id + "/lines", HttpMethod.GET, authedJsonBody(t, null), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/billing/settlements/unsettled", HttpMethod.GET, authedJsonBody(t, null), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange("/v1/billing/settlements", HttpMethod.GET, authedJsonBody(null, null), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat((List<Map>) get(other.ownerToken(), "/v1/billing/settlements").get("items")).isEmpty();
        assertThat(exchange("/v1/billing/settlements/" + id + "/lines", HttpMethod.GET, authedJsonBody(other.ownerToken(), null), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM gateway_settlements", Long.class))).isZero();
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM gateway_settlement_lines", Long.class))).isZero();
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM gateway_settlement_lines", Long.class))).isEqualTo(1);
        assertThat(exchange("/v1/billing/settlements?status=bogus", HttpMethod.GET, authedJsonBody(e.ownerToken(), null), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
