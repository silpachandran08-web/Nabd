package com.nabd.hms.pharmacy;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-038: an offline bill takes cash or "UPI - verify later" only; the pending UPI is never collected money; controlled items are refused; H1 register rows are written late with the sale time. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl038OfflinePaymentsApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(3800000);
    private static final String SYNC = "/v1/pharmacy/sync/bills";

    private record Clinic(SeededTenant tenant, String token, SeededStaff staff) {
        UUID t() {
            return tenant.id();
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9196" + String.format("%08d", PHONE.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@p38.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "PHL-038 test")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(t, token, staff);
    }

    private String item(Clinic c, boolean rx, String scheduleClass) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "P38 item " + UUID.randomUUID().toString().substring(0, 6), "isRx", rx, "price", 100.00,
                "taxRatePercent", 0, "stockQty", 20));
        if (rx) body.put("hsnCode", "3004");
        if (scheduleClass != null) body.put("scheduleClass", scheduleClass);
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("item %s", r.getBody()).isTrue();
        return (String) r.getBody().get("code");
    }

    private static Map<String, Object> bill(String code, int seq, Instant at, Map<String, Object>... pay) {
        Map<String, Object> b = new HashMap<>();
        b.put("clientId", UUID.randomUUID().toString());
        b.put("provisionalNo", "PH-OFF-D1-" + String.format("%04d", seq));
        b.put("createdAt", at.toString());
        b.put("lines", List.of(new HashMap<>(Map.of("chargeCode", code, "quantity", 1, "scheduleAckReason", "Checked"))));
        b.put("payments", List.of(pay));
        return b;
    }

    private static Map<String, Object> pay(String method, double amount, String ref) {
        Map<String, Object> p = new HashMap<>(Map.of("method", method, "amount", amount));
        if (ref != null) p.put("reference", ref);
        return p;
    }

    private Map<String, Object> sync(Clinic c, Map<String, Object> bill) {
        ResponseEntity<Map> r = exchange(SYNC, HttpMethod.POST, authedJsonBody(c.token(), Map.of("deviceId", "D1", "bills", List.of(bill))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return ((List<Map<String, Object>>) r.getBody().get("results")).get(0);
    }

    private int invoices(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ?", Integer.class, c.t());
    }

    @Test
    void cashOfflineBillIsAnOrdinaryPayment() {
        Clinic c = clinic();
        Map<String, Object> r = sync(c, bill(item(c, false, null), 1, Instant.now().minusSeconds(600), pay("cash", 100.00, null)));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        assertThat(su().queryForObject("SELECT sum(amount) FROM invoice_payments WHERE invoice_id = ?::uuid", BigDecimal.class, r.get("invoiceId"))).isEqualByComparingTo("100");
    }

    // AC2: UPI verify later is not collected money: no payment row, the invoice stays due, the claim is kept with the customer's reference
    @Test
    void upiVerifyLaterIsPendingNotCollected() {
        Clinic c = clinic();
        Map<String, Object> r = sync(c, bill(item(c, false, null), 1, Instant.now().minusSeconds(600), pay("upi_unverified", 100.00, "UTR123456")));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        assertThat(su().queryForObject("SELECT count(*) FROM invoice_payments WHERE tenant_id = ?", Integer.class, c.t())).isZero();
        Map<String, Object> inv = su().queryForMap("SELECT paid, total, status FROM invoices WHERE id = ?::uuid", r.get("invoiceId"));
        assertThat((BigDecimal) inv.get("paid")).isEqualByComparingTo("0");
        assertThat((BigDecimal) inv.get("total")).isEqualByComparingTo("100");
        assertThat(inv.get("status")).isNotEqualTo("paid");
        Map<String, Object> p = su().queryForMap("SELECT amount, external_ref, status FROM invoice_pending_payments WHERE tenant_id = ?", c.t());
        assertThat((BigDecimal) p.get("amount")).isEqualByComparingTo("100");
        assertThat(p).containsEntry("external_ref", "UTR123456").containsEntry("status", "pending");
        // the unpaid invoice is open on the invoice list with its full balance (the patient-grouped dues list has no row for a walk-in counter sale)
        ResponseEntity<Map> list = exchange("/v1/billing/invoices?status=" + inv.get("status"), HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(list.getStatusCode()).as("%s", list.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(String.valueOf(list.getBody())).contains(String.valueOf(r.get("invoiceNumber")));
    }

    @Test
    void cashPlusUpiVerifyLaterCollectsOnlyTheCash() {
        Clinic c = clinic();
        Map<String, Object> r = sync(c, bill(item(c, false, null), 1, Instant.now().minusSeconds(600), pay("cash", 40.00, null), pay("upi_unverified", 60.00, "UTR777")));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        assertThat(su().queryForObject("SELECT paid FROM invoices WHERE id = ?::uuid", BigDecimal.class, r.get("invoiceId"))).isEqualByComparingTo("40");
        assertThat(su().queryForObject("SELECT sum(amount) FROM invoice_payments WHERE tenant_id = ?", BigDecimal.class, c.t())).isEqualByComparingTo("40");
        assertThat(su().queryForObject("SELECT sum(amount) FROM invoice_pending_payments WHERE tenant_id = ?", BigDecimal.class, c.t())).isEqualByComparingTo("60");
    }

    // AC1: card, confirmed UPI and other are refused offline; a UPI claim needs the reference; amounts must add up. Nothing is left behind.
    @Test
    void methodsTheDeviceCannotConfirmAreRefusedAndLeaveNothing() {
        Clinic c = clinic();
        String code = item(c, false, null);
        int n = 1;
        for (Map<String, Object> bad : List.of(pay("card", 100.00, "x"), pay("upi", 100.00, "x"), pay("other", 100.00, null), pay("upi_unverified", 100.00, "  "))) {
            Map<String, Object> r = sync(c, bill(code, n++, Instant.now().minusSeconds(600), bad));
            assertThat(r.get("status")).as("%s", r).isEqualTo("conflict");
            assertThat(String.valueOf(r.get("error"))).startsWith("offline-");
        }
        Map<String, Object> mismatch = sync(c, bill(code, n, Instant.now().minusSeconds(600), pay("cash", 40.00, null), pay("upi_unverified", 50.00, "U1")));
        assertThat(mismatch).containsEntry("status", "conflict").containsEntry("error", "payment-mismatch");
        assertThat(invoices(c)).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM invoice_pending_payments WHERE tenant_id = ?", Integer.class, c.t())).isZero();
        assertThat(su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE tenant_id = ? AND code = ?", Integer.class, c.t(), code)).isEqualTo(20);
    }

    // Opus gate #7: the device time becomes the register's occurred_at, so it is bounded (now+5 min, 90 days back) with a 422
    @Test
    void deviceTimeIsBounded() {
        Clinic c = clinic();
        String code = item(c, false, null);
        for (Instant bad : List.of(Instant.now().plusSeconds(600), Instant.now().minus(java.time.Duration.ofDays(91)))) {
            assertThat(sync(c, bill(code, 1, bad, pay("cash", 100.00, null)))).containsEntry("status", "conflict").containsEntry("error", "offline-bill-time");
        }
        Map<String, Object> ok = sync(c, bill(code, 2, Instant.now().plusSeconds(120), pay("cash", 100.00, null)));
        assertThat(ok.get("status")).as("%s", ok).isEqualTo("created");
    }

    // AC4: a controlled-register item cannot be on an offline bill
    @Test
    void controlledItemIsRefusedOffline() {
        Clinic c = clinic();
        String code = item(c, true, "IN_NDPS");
        Map<String, Object> r = sync(c, bill(code, 1, Instant.now().minusSeconds(600), pay("cash", 100.00, null)));
        assertThat(r).containsEntry("status", "conflict").containsEntry("error", "offline-controlled-item");
        assertThat(invoices(c)).isZero();
    }

    // AC3: an H1 item sold offline at T and synced later: the register row keeps the sale time T and says it was recorded late
    @Test
    void h1SoldOfflineIsEnteredLateWithTheSaleTime() {
        Clinic c = clinic();
        String code = item(c, true, "IN_H1");
        Instant soldAt = Instant.now().minusSeconds(2 * 3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // PHL-037 gate: a controlled class is never sold offline without a signed Rx link, so the bill carries one
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "H1 Patient", "phone", phone(),
                "dob", "1970-01-01", "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(Map.of(
                "drugName", "H1 item", "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", 2, "quantityUnit", "tablets")))), Map.class);
        String rxItem = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> b = bill(code, 1, soldAt, pay("cash", 100.00, null));
        b.put("lines", List.of(new HashMap<>(Map.of("chargeCode", code, "quantity", 1, "scheduleAckReason", "Checked", "prescriptionItemId", rxItem))));
        Map<String, Object> r = sync(c, b);
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        Map<String, Object> e = su().queryForMap("SELECT recorded_late, occurred_at, recorded_at FROM controlled_register_entries WHERE tenant_id = ? AND register_type = 'IN_H1'", c.t());
        assertThat(e).containsEntry("recorded_late", true);
        assertThat(((java.sql.Timestamp) e.get("occurred_at")).toInstant()).isEqualTo(soldAt);
        assertThat(((java.sql.Timestamp) e.get("recorded_at")).toInstant()).isAfter(soldAt.plusSeconds(3600));
        ResponseEntity<Map> reg = exchange("/v1/pharmacy/registers/IN_H1", HttpMethod.GET, authed(c.token()), Map.class);
        Map<String, Object> entry = ((List<Map<String, Object>>) reg.getBody().get("entries")).get(0);
        assertThat(entry).containsEntry("recordedLate", true);
        assertThat(Instant.parse((String) entry.get("occurredAt"))).isEqualTo(soldAt);
    }
}
