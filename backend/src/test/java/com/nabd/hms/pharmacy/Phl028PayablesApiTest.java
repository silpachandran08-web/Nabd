package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-028: three-way match flag, payments with allocations, ageing, debit notes, the CSV export, permission, mode and tenant isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl028PayablesApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 400_000);

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic(String mode) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p28" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        if (!"external".equals(mode)) {
            assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "PHL-028 test")),
                    Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        return new Clinic(tenant, staff, token);
    }

    private UUID supplier(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("name", name + SEQ.incrementAndGet(), "paymentTermsDays", 30, "leadTimeDays", 2)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    /** A posted goods receipt (the supplier's bill) with the given receipt subtotal, dated daysAgo days back. */
    private UUID receipt(Clinic c, UUID supplier, String subtotal, int daysAgo) {
        return su().queryForObject("INSERT INTO goods_receipts (tenant_id, supplier_id, supplier_name_snapshot, supplier_key, bill_number, bill_date, subtotal, line_count, posted_by) " +
                "VALUES (?, ?, 'S', ?, ?, ?, ?::numeric, 1, ?) RETURNING id", UUID.class, c.t(), supplier, supplier.toString(), "B" + SEQ.incrementAndGet(),
                java.sql.Date.valueOf(LocalDate.now().minusDays(daysAgo)), subtotal, c.staff().id());
    }

    private ResponseEntity<Map> bill(Clinic c, UUID receipt, String total) {
        return exchange("/v1/pharmacy/receipts/" + receipt + "/supplier-bill", HttpMethod.PUT, authedJsonBody(c.token(), Map.of("billTotal", new BigDecimal(total))), Map.class);
    }

    private ResponseEntity<Map> pay(Clinic c, String key, UUID supplier, String amount, Object allocations) {
        return exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key,
                Map.of("supplierId", supplier, "amount", new BigDecimal(amount), "method", "bank", "reference", "UTR1", "allocations", allocations)), Map.class);
    }

    private List<Map> payables(Clinic c) {
        ResponseEntity<List> r = exchange("/v1/pharmacy/payables", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private static BigDecimal n(Object o) {
        return new BigDecimal(String.valueOf(o));
    }

    @Test
    void billAboveToleranceIsFlaggedMismatchAndWithinIsMatched() {
        Clinic c = clinic("in_house");
        UUID s = supplier(c, "Match");
        ResponseEntity<Map> over = bill(c, receipt(c, s, "10000.00", 0), "10350.00");
        assertThat(over.getStatusCode()).as("%s", over.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(over.getBody().get("matchStatus")).isEqualTo("mismatch");
        assertThat(n(over.getBody().get("variancePct"))).isEqualByComparingTo("3.5");
        Map ok = bill(c, receipt(c, s, "10000.00", 0), "10050.00").getBody();
        assertThat(ok.get("matchStatus")).isEqualTo("matched");
        Map under = bill(c, receipt(c, s, "10000.00", 0), "9000.00").getBody();
        assertThat(under.get("matchStatus")).isEqualTo("mismatch");
        assertThat(n(under.get("variancePct"))).isEqualByComparingTo("-10");
        assertThat(payables(c).get(0).get("mismatchCount")).isEqualTo(2);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.supplier_bill_recorded'", Integer.class, c.t())).isEqualTo(3);
    }

    @Test
    void partPaymentAgesTheRestAndADebitNoteReducesTheBalance() {
        Clinic c = clinic("in_house");
        UUID s = supplier(c, "Age");
        UUID r = receipt(c, s, "10000.00", 45);
        assertThat(bill(c, r, "10000.00").getBody().get("matchStatus")).isEqualTo("matched");
        ResponseEntity<Map> paid = pay(c, UUID.randomUUID().toString(), s, "6000.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("6000.00"))));
        assertThat(paid.getStatusCode()).as("%s", paid.getBody()).isEqualTo(HttpStatus.CREATED);
        Map row = payables(c).get(0);
        assertThat(n(row.get("due"))).isEqualByComparingTo("4000");
        Map b = (Map) row.get("buckets");
        assertThat(n(b.get("days31to60"))).isEqualByComparingTo("4000");
        assertThat(n(b.get("days0to30"))).isEqualByComparingTo("0");
        // PHL-009 debit note of 500 for the same supplier
        su().update("INSERT INTO supplier_returns (tenant_id, supplier_id, supplier_name_snapshot, debit_note_number, value, created_by) VALUES (?,?,?,?,500,?)",
                c.t(), s, "S", "DN-" + SEQ.incrementAndGet(), c.staff().id());
        row = payables(c).get(0);
        assertThat(n(row.get("due"))).isEqualByComparingTo("3500");
        assertThat(n(((Map) row.get("buckets")).get("days31to60"))).isEqualByComparingTo("3500");
        List<Map> bills = exchange("/v1/pharmacy/payables/" + s + "/bills?openOnly=true", HttpMethod.GET, authed(c.token()), List.class).getBody();
        assertThat(bills).hasSize(1);
        assertThat(n(bills.get(0).get("outstanding"))).isEqualByComparingTo("4000");
    }

    @Test
    void allocationsCannotExceedTheBillOrThePayment() {
        Clinic c = clinic("in_house");
        UUID s = supplier(c, "Over");
        UUID r = receipt(c, s, "1000.00", 1);
        ResponseEntity<Map> tooMuch = pay(c, UUID.randomUUID().toString(), s, "2000.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("1000.01"))));
        assertThat(tooMuch.getStatusCode()).isEqualTo(HttpStatus.valueOf(422));
        assertThat(String.valueOf(tooMuch.getBody().get("type"))).endsWith("/over-allocation");
        assertThat(pay(c, UUID.randomUUID().toString(), s, "500.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("600.00")))).getStatusCode())
                .isEqualTo(HttpStatus.valueOf(422));
        assertThat(su().queryForObject("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", Integer.class, c.t())).isZero();
        assertThat(pay(c, UUID.randomUUID().toString(), s, "700.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("700.00")))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // only 300 is left on the bill
        assertThat(pay(c, UUID.randomUUID().toString(), s, "400.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("400.00")))).getStatusCode())
                .isEqualTo(HttpStatus.valueOf(422));
        // lowering the invoice below what is already paid is refused too
        assertThat(bill(c, r, "600.00").getStatusCode()).isEqualTo(HttpStatus.valueOf(422));
        // a payment on account (no allocation) is allowed and reduces what is owed
        ResponseEntity<Map> onAccount = pay(c, UUID.randomUUID().toString(), s, "100.00", List.of());
        assertThat(onAccount.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(n(onAccount.getBody().get("unallocated"))).isEqualByComparingTo("100");
        assertThat(n(payables(c).get(0).get("due"))).isEqualByComparingTo("200");
    }

    @Test
    void aRepeatedPaymentRequestRecordsOnePayment() {
        Clinic c = clinic("in_house");
        UUID s = supplier(c, "Idem");
        UUID r = receipt(c, s, "1000.00", 1);
        String key = UUID.randomUUID().toString();
        pay(c, key, s, "300.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("300.00"))));
        pay(c, key, s, "300.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("300.00"))));
        assertThat(su().queryForObject("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.supplier_payment_recorded'", Integer.class, c.t())).isEqualTo(1);
    }

    @Test
    void theMonthExportHoldsBillsPaymentsAndDebitNotes() {
        Clinic c = clinic("in_house");
        UUID s = supplier(c, "Csv");
        UUID r = receipt(c, s, "1000.00", 0);
        bill(c, r, "1000.00");
        pay(c, UUID.randomUUID().toString(), s, "250.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("250.00"))));
        su().update("INSERT INTO supplier_returns (tenant_id, supplier_id, supplier_name_snapshot, debit_note_number, value, created_by) VALUES (?,?,?,?,?,?)",
                c.t(), s, "=cmd", "DN-" + SEQ.incrementAndGet(), new BigDecimal("40.00"), c.staff().id());
        ResponseEntity<String> csv = exchange("/v1/pharmacy/payables/export?month=" + java.time.YearMonth.from(LocalDate.now()), HttpMethod.GET, authed(c.token()), String.class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv.getHeaders().getContentType().toString()).startsWith("text/csv");
        String body = csv.getBody();
        assertThat(body).startsWith("type,date,supplier,reference,method,amount,match_status,variance_pct");
        assertThat(body).contains("bill,").contains("payment,").contains("debit_note,").contains("\"'=cmd\""); // formula cell neutralised
        assertThat(exchange("/v1/pharmacy/payables/export?month=2026-13", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void externalModeAndNonOwnersAreRefusedAndAnotherClinicSeesNothing() {
        Clinic ext = clinic("external");
        assertThat(exchange("/v1/pharmacy/payables", HttpMethod.GET, authed(ext.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        Clinic a = clinic("in_house"), b = clinic("in_house");
        UUID role = seedRole(a.t(), "Pharm " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, false, false, false));
        String pharmacist = loginAndGetAccessToken(seedStaff(a.tenant(), role, "ph28" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(exchange("/v1/pharmacy/payables", HttpMethod.GET, authed(pharmacist), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID s = supplier(a, "Iso");
        UUID r = receipt(a, s, "900.00", 40);
        assertThat(payables(a)).hasSize(1);
        assertThat(payables(b)).isEmpty();
        assertThat(bill(b, r, "900.00").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UUID sb = supplier(b, "IsoB");
        assertThat(pay(b, UUID.randomUUID().toString(), sb, "100.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("100.00")))).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(b, UUID.randomUUID().toString(), s, "100.00", List.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a bill of another supplier of the same clinic is refused
        UUID s2 = supplier(a, "IsoC");
        assertThat(pay(a, UUID.randomUUID().toString(), s2, "100.00", List.of(Map.of("receiptId", r, "amount", new BigDecimal("100.00")))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
