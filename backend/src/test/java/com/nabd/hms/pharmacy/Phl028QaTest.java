package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import com.nabd.hms.support.ConcurrencyHarness;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Independent QA of PHL-028 (supplier payables). Cases P-01..P-18 in auto-w13-qa-a-testcases.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl028QaTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9197" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "q28" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-028 QA")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    private UUID supplier(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("name", "QaSup" + SEQ.incrementAndGet(), "paymentTermsDays", 30, "leadTimeDays", 2)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receipt(Clinic c, UUID supplier, String subtotal, int daysAgo, String snapshotName) {
        return su().queryForObject("INSERT INTO goods_receipts (tenant_id, supplier_id, supplier_name_snapshot, supplier_key, bill_number, bill_date, subtotal, line_count, posted_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?::numeric, 1, ?) RETURNING id", UUID.class, c.t(), supplier, snapshotName, supplier.toString(), "QB" + SEQ.incrementAndGet(),
                java.sql.Date.valueOf(LocalDate.now().minusDays(daysAgo)), subtotal, c.staff().id());
    }

    private UUID receipt(Clinic c, UUID supplier, String subtotal, int daysAgo) {
        return receipt(c, supplier, subtotal, daysAgo, "QaSupplier");
    }

    private ResponseEntity<Map> bill(Clinic c, UUID receipt, Object total) {
        return exchange("/v1/pharmacy/receipts/" + receipt + "/supplier-bill", HttpMethod.PUT, authedJsonBody(c.token(), Map.of("billTotal", total)), Map.class);
    }

    private Map<String, Object> payBody(UUID supplier, Object amount, Object allocations) {
        Map<String, Object> b = new HashMap<>();
        b.put("supplierId", supplier);
        b.put("amount", amount);
        b.put("method", "bank");
        b.put("reference", "UTR-QA");
        b.put("allocations", allocations);
        return b;
    }

    private ResponseEntity<Map> pay(Clinic c, Map<String, Object> body) {
        return exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private static Map<String, Object> alloc(UUID receipt, String amount) {
        return Map.of("receiptId", receipt, "amount", new BigDecimal(amount));
    }

    private List<Map> payables(Clinic c, String query) {
        ResponseEntity<List> r = exchange("/v1/pharmacy/payables" + query, HttpMethod.GET, authed(c.token()), List.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private static BigDecimal n(Object o) {
        return new BigDecimal(String.valueOf(o));
    }

    private int count(String sql, Object... a) {
        return su().queryForObject(sql, Integer.class, a);
    }

    @Test
    void p01_p02_tolerance_boundaries_are_strict() {
        Clinic c = clinic();
        UUID s = supplier(c);
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("10350.00", "mismatch"); // the spec example, 3.50%
        cases.put("10100.00", "matched");  // exactly +1%
        cases.put("9900.00", "matched");   // exactly -1%
        cases.put("10100.50", "mismatch");
        cases.put("9899.00", "mismatch");
        cases.put("10100.01", "mismatch"); // 1.0001% is over a 1% tolerance
        cases.put("9899.99", "mismatch");  // -1.0001%
        List<String> wrong = new java.util.ArrayList<>();
        for (var e : cases.entrySet()) {
            ResponseEntity<Map> r = bill(c, receipt(c, s, "10000.00", 0), new BigDecimal(e.getKey()));
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
            if (!e.getValue().equals(r.getBody().get("matchStatus"))) wrong.add(e.getKey() + " -> " + r.getBody().get("matchStatus") + " var " + r.getBody().get("variancePct"));
        }
        assertThat(wrong).as("boundary results that differ from 'over 1% is a mismatch'").isEmpty();
    }

    @Test
    void p01b_the_spec_variance_is_3_50_percent() {
        Clinic c = clinic();
        ResponseEntity<Map> r = bill(c, receipt(c, supplier(c), "10000.00", 0), new BigDecimal("10350.00"));
        assertThat(n(r.getBody().get("variancePct"))).isEqualByComparingTo("3.5");
        assertThat(n(r.getBody().get("amount"))).isEqualByComparingTo("10350");
    }

    @Test
    void p03_the_clinic_tolerance_setting_moves_the_flag() {
        Clinic c = clinic();
        su().update("UPDATE pharmacy_settings SET payables_tolerance_pct = 5 WHERE tenant_id = ?", c.t());
        UUID s = supplier(c);
        assertThat(bill(c, receipt(c, s, "10000.00", 0), new BigDecimal("10350.00")).getBody().get("matchStatus")).isEqualTo("matched");
        assertThat(bill(c, receipt(c, s, "10000.00", 0), new BigDecimal("10600.00")).getBody().get("matchStatus")).isEqualTo("mismatch");
        su().update("UPDATE pharmacy_settings SET payables_tolerance_pct = 0 WHERE tenant_id = ?", c.t());
        assertThat(bill(c, receipt(c, s, "10000.00", 0), new BigDecimal("10000.01")).getBody().get("matchStatus")).as("zero tolerance").isEqualTo("mismatch");
    }

    @Test
    void p04_ageing_bucket_edges_debit_notes_and_cancelled_returns() {
        Clinic c = clinic();
        UUID s = supplier(c);
        Map<Integer, String> bills = new java.util.LinkedHashMap<>();
        bills.put(30, "100.00");
        bills.put(31, "200.00");
        bills.put(60, "400.00");
        bills.put(61, "800.00");
        bills.put(90, "1600.00");
        bills.put(91, "3200.00");
        bills.forEach((d, a) -> receipt(c, s, a, d));
        Map row = payables(c, "").get(0);
        Map b = (Map) row.get("buckets");
        assertThat(n(row.get("due"))).isEqualByComparingTo("6300");
        assertThat(n(b.get("days0to30"))).as("30 days old").isEqualByComparingTo("100");
        assertThat(n(b.get("days31to60"))).as("31 and 60").isEqualByComparingTo("600");
        assertThat(n(b.get("days61to90"))).as("61 and 90").isEqualByComparingTo("2400");
        assertThat(n(b.get("days90plus"))).as("91").isEqualByComparingTo("3200");
        // asOf 40 days back: only the bills that already existed, aged from that day
        Map past = payables(c, "?asOf=" + LocalDate.now().minusDays(40)).get(0);
        Map pb = (Map) past.get("buckets");
        assertThat(n(past.get("due"))).isEqualByComparingTo("6000");
        assertThat(n(pb.get("days0to30"))).isEqualByComparingTo("1200"); // 60 and 61 days old -> 20 and 21
        assertThat(n(pb.get("days31to60"))).isEqualByComparingTo("4800"); // 90 and 91 days old -> 50 and 51
        // a posted debit note offsets the oldest bill, a cancelled one does not, another supplier's does not
        UUID other = supplier(c);
        su().update("INSERT INTO supplier_returns (tenant_id, supplier_id, supplier_name_snapshot, debit_note_number, value, created_by) VALUES (?,?,?,?,500,?)",
                c.t(), s, "S", "DN-Q" + SEQ.incrementAndGet(), c.staff().id());
        su().update("INSERT INTO supplier_returns (tenant_id, supplier_id, supplier_name_snapshot, debit_note_number, value, status, created_by) VALUES (?,?,?,?,999,'cancelled',?)",
                c.t(), s, "S", "DN-Q" + SEQ.incrementAndGet(), c.staff().id());
        su().update("INSERT INTO supplier_returns (tenant_id, supplier_id, supplier_name_snapshot, debit_note_number, value, created_by) VALUES (?,?,?,?,777,?)",
                c.t(), other, "S", "DN-Q" + SEQ.incrementAndGet(), c.staff().id());
        List<Map> rows = payables(c, "");
        Map mine = rows.stream().filter(x -> s.toString().equals(x.get("supplierId"))).findFirst().orElseThrow();
        assertThat(n(mine.get("due"))).isEqualByComparingTo("5800");
        assertThat(n(((Map) mine.get("buckets")).get("days90plus"))).as("oldest bill takes the credit").isEqualByComparingTo("2700");
        Map credit = rows.stream().filter(x -> other.toString().equals(x.get("supplierId"))).findFirst().orElseThrow();
        assertThat(n(credit.get("due"))).as("a debit note with no bills is paid ahead (negative)").isEqualByComparingTo("-777");
        assertThat(payables(c, "?asOf=" + LocalDate.now().minusDays(40)).stream().filter(x -> s.toString().equals(x.get("supplierId"))).findFirst().orElseThrow().get("due"))
                .as("a debit note raised today is not in the past view").isNotNull();
        Map pastAgain = payables(c, "?asOf=" + LocalDate.now().minusDays(40)).stream().filter(x -> s.toString().equals(x.get("supplierId"))).findFirst().orElseThrow();
        assertThat(n(pastAgain.get("due"))).isEqualByComparingTo("6000");
    }

    @Test
    void p05_money_is_exact() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID r1 = receipt(c, s, "0.10", 1), r2 = receipt(c, s, "0.20", 1);
        assertThat(n(payables(c, "").get(0).get("due"))).isEqualByComparingTo("0.30"); // JSON number: scale is not carried
        ResponseEntity<Map> p = pay(c, payBody(s, new BigDecimal("0.30"), List.of(alloc(r1, "0.10"), alloc(r2, "0.20"))));
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(n(p.getBody().get("unallocated"))).isEqualByComparingTo("0");
        assertThat(payables(c, "")).as("settled supplier drops off").isEmpty();
        // 33.33 against 33.34
        ResponseEntity<Map> r = bill(c, receipt(c, s, "33.33", 1), new BigDecimal("33.34"));
        assertThat(n(r.getBody().get("variancePct"))).isEqualByComparingTo("0.03");
        assertThat(n(r.getBody().get("outstanding"))).isEqualByComparingTo("33.34");
        // limit of numeric(12,2)
        UUID big = receipt(c, s, "999999999999.99", 1);
        assertThat(pay(c, payBody(s, new BigDecimal("999999999999.99"), List.of(alloc(big, "999999999999.99")))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void p06_bad_money_and_shape_is_400_and_persists_nothing() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID r = receipt(c, s, "1000.00", 1);
        List<Object> amounts = List.of(0, -5, "0.001", "10.005", "1000000000000.00", "abc");
        for (Object a : amounts) {
            ResponseEntity<Map> x = pay(c, payBody(s, a, List.of()));
            assertThat(x.getStatusCode().value()).as("amount %s -> %s", a, x.getBody()).isEqualTo(400);
        }
        Map<String, Object> noAmount = payBody(s, 1, List.of());
        noAmount.remove("amount");
        assertThat(pay(c, noAmount).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> card = payBody(s, 10, List.of());
        card.put("method", "card");
        assertThat(pay(c, card).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        card.put("method", null);
        assertThat(pay(c, card).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> longRef = payBody(s, 10, List.of());
        longRef.put("reference", "x".repeat(101));
        assertThat(pay(c, longRef).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> noSupplier = payBody(s, 10, List.of());
        noSupplier.remove("supplierId");
        assertThat(pay(c, noSupplier).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(pay(c, payBody(s, 10, List.of(alloc(r, "0.00")))).getStatusCode()).as("zero allocation").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(pay(c, payBody(s, 10, List.of(alloc(r, "-1.00")))).getStatusCode()).as("negative allocation").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(pay(c, payBody(s, 10, List.of(alloc(r, "1.001")))).getStatusCode()).as("3 decimals allocation").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", c.t())).isZero();
        for (Object t : List.of(-1, "-0.01", "12.345", "9999999999999.00")) {
            ResponseEntity<Map> x = bill(c, r, t);
            assertThat(x.getStatusCode().value()).as("billTotal %s -> %s", t, x.getBody()).isEqualTo(400);
        }
        assertThat(exchange("/v1/pharmacy/receipts/" + r + "/supplier-bill", HttpMethod.PUT, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).as("no billTotal").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/pharmacy/receipts/" + r + "/supplier-bill", HttpMethod.PUT, authedJsonBody(c.token(), Map.of("billTotal", 5, "dueDate", "31/12/2026")), Map.class).getStatusCode())
                .as("bad date").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE id = ? AND bill_total IS NOT NULL", r)).isZero();
        List<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 101; i++) many.add(alloc(UUID.randomUUID(), "0.01"));
        assertThat(pay(c, payBody(s, 10, many)).getStatusCode()).as("101 allocations").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void p07_over_allocation_variants_are_refused() {
        Clinic c = clinic();
        UUID s = supplier(c), s2 = supplier(c);
        UUID r = receipt(c, s, "1000.00", 1), foreign = receipt(c, s2, "1000.00", 1);
        assertThat(pay(c, payBody(s, "1000.00", List.of(alloc(r, "1000.01")))).getStatusCode().value()).as("alloc over bill").isEqualTo(422);
        assertThat(pay(c, payBody(s, "100.00", List.of(alloc(r, "60.00"), alloc(r, "40.00")))).getStatusCode()).as("same bill twice").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(pay(c, payBody(s, "1000.00", List.of(alloc(foreign, "10.00")))).getStatusCode()).as("other supplier's bill").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(pay(c, payBody(s, "1000.00", List.of(alloc(UUID.randomUUID(), "10.00")))).getStatusCode()).as("unknown bill").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(c, payBody(UUID.randomUUID(), "10.00", List.of())).getStatusCode()).as("unknown supplier").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", c.t())).isZero();
        // a bill total recorded below the receipt lowers what can be allocated
        assertThat(bill(c, r, new BigDecimal("900.00")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pay(c, payBody(s, "900.01", List.of(alloc(r, "900.01")))).getStatusCode().value()).isEqualTo(422);
        assertThat(pay(c, payBody(s, "900.00", List.of(alloc(r, "900.00")))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(pay(c, payBody(s, "0.01", List.of(alloc(r, "0.01")))).getStatusCode().value()).as("bill fully paid").isEqualTo(422);
        // raising the bill again reopens it
        assertThat(bill(c, r, new BigDecimal("950.00")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pay(c, payBody(s, "50.00", List.of(alloc(r, "50.00")))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(bill(c, r, new BigDecimal("949.99")).getStatusCode().value()).as("below what is paid").isEqualTo(422);
    }

    @Test
    void p08_parallel_payments_cannot_over_allocate_one_bill() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID r = receipt(c, s, "1000.00", 1);
        List<ResponseEntity<Map>> rs = ConcurrencyHarness.race(List.of(() -> pay(c, payBody(s, "600.00", List.of(alloc(r, "600.00")))), () -> pay(c, payBody(s, "600.00", List.of(alloc(r, "600.00")))),
                () -> pay(c, payBody(s, "600.00", List.of(alloc(r, "600.00"))))));
        assertThat(rs.stream().map(x -> x.getStatusCode().value()).sorted().toList()).containsExactly(201, 422, 422);
        assertThat(su().queryForObject("SELECT coalesce(sum(amount),0) FROM supplier_payment_allocations WHERE receipt_id = ?", BigDecimal.class, r)).isEqualByComparingTo("600");
    }

    @Test
    void p09_idempotency_key_rules() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID r = receipt(c, s, "1000.00", 1);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = payBody(s, "100.00", List.of(alloc(r, "100.00")));
        ResponseEntity<Map> a = exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> b = exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("id")).isEqualTo(a.getBody().get("id"));
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, payBody(s, "200.00", List.of(alloc(r, "200.00")))), Map.class)
                .getStatusCode().value()).as("same key, other body").isEqualTo(422);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(c.token());
        assertThat(exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, new HttpEntity<>(jsonBody(body).getBody(), h), Map.class).getStatusCode()).as("no key").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", c.t())).isEqualTo(1);
    }

    @Test
    void p10_permission_gates_every_endpoint() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID r = receipt(c, s, "100.00", 1);
        UUID pharmRole = seedRole(c.t(), "Pharm " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, false, false, false));
        String pharmacist = loginAndGetAccessToken(seedStaff(c.tenant(), pharmRole, "ph" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        UUID noPharmRole = seedRole(c.t(), "Recep " + SEQ.incrementAndGet(), false, fullGrant("patients"));
        String recep = loginAndGetAccessToken(seedStaff(c.tenant(), noPharmRole, "rc" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        for (String tok : List.of(pharmacist, recep)) {
            assertThat(exchange("/v1/pharmacy/payables", HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/pharmacy/payables/" + s + "/bills", HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/pharmacy/payables/export", HttpMethod.GET, authed(tok), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/pharmacy/receipts/" + r + "/supplier-bill", HttpMethod.PUT, authedJsonBody(tok, Map.of("billTotal", 100)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBody(tok, payBody(s, 10, List.of())), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange("/v1/pharmacy/payables", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, jsonBody(payBody(s, 10, List.of())), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", c.t())).isZero();
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE id = ? AND bill_total IS NOT NULL", r)).isZero();
    }

    @Test
    void p11_another_clinic_sees_and_changes_nothing() {
        Clinic a = clinic(), b = clinic();
        UUID sa = supplier(a), sb = supplier(b);
        UUID ra = receipt(a, sa, "500.00", 5);
        assertThat(exchange("/v1/pharmacy/payables/" + sa + "/bills", HttpMethod.GET, authed(b.token()), List.class).getBody()).as("other clinic's supplier has no bills here").isEmpty();
        assertThat(payables(b, "")).isEmpty();
        assertThat(bill(b, ra, new BigDecimal("500.00")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(b, payBody(sb, "10.00", List.of(alloc(ra, "10.00")))).getStatusCode().is4xxClientError()).isTrue();
        assertThat(pay(b, payBody(sa, "10.00", List.of())).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        String csv = exchange("/v1/pharmacy/payables/export", HttpMethod.GET, authed(b.token()), String.class).getBody();
        assertThat(csv.trim().split("\n")).as("header only").hasSize(1);
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", b.t())).isZero();
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE id = ? AND bill_total IS NOT NULL", ra)).isZero();
    }

    @Test
    void p12_bad_ids_and_dates_are_4xx() {
        Clinic c = clinic();
        assertThat(exchange("/v1/pharmacy/payables?asOf=yesterday", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/pharmacy/payables/not-a-uuid/bills", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/pharmacy/payables/" + UUID.randomUUID() + "/bills", HttpMethod.GET, authed(c.token()), List.class).getStatusCode().value()).as("unknown supplier").isIn(200, 404);
        assertThat(bill(c, UUID.randomUUID(), 5).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/receipts/not-a-uuid/supplier-bill", HttpMethod.PUT, authedJsonBody(c.token(), Map.of("billTotal", 5)), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/pharmacy/payables?asOf=2999-01-01", HttpMethod.GET, authed(c.token()), List.class).getStatusCode()).as("future asOf").isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/supplier-payments", HttpMethod.POST, authedJsonBody(c.token(), "[]"), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }

    @Test
    void p14_payment_on_account_runs_ahead_and_still_shows() {
        Clinic c = clinic();
        UUID s = supplier(c);
        ResponseEntity<Map> p = pay(c, payBody(s, "500.00", List.of()));
        assertThat(p.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(n(p.getBody().get("unallocated"))).isEqualByComparingTo("500");
        List<Map> rows = payables(c, "");
        assertThat(rows).hasSize(1);
        assertThat(n(rows.get(0).get("due"))).isEqualByComparingTo("-500");
        UUID r = receipt(c, s, "300.00", 2);
        assertThat(n(payables(c, "").get(0).get("due"))).as("the new bill is covered by the advance").isEqualByComparingTo("-200");
        assertThat(n(((Map) payables(c, "").get(0).get("buckets")).get("days0to30"))).isEqualByComparingTo("0");
    }

    @Test
    void p15_export_filters_the_month_and_neutralises_formulas() {
        Clinic c = clinic();
        UUID s = supplier(c);
        YearMonth now = YearMonth.now();
        UUID inMonth = receipt(c, s, "100.00", 0, "+evil,\"name\"\nline2");
        UUID old = receipt(c, s, "200.00", 0, "Old");
        su().update("UPDATE goods_receipts SET bill_date = ? WHERE id = ?", java.sql.Date.valueOf(now.minusMonths(2).atDay(10)), old);
        String oldNo = su().queryForObject("SELECT bill_number FROM goods_receipts WHERE id = ?", String.class, old);
        Map<String, Object> pb = payBody(s, "10.00", List.of());
        pb.put("reference", "@SUM(A1)");
        assertThat(pay(c, pb).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String csv = exchange("/v1/pharmacy/payables/export?month=" + now, HttpMethod.GET, authed(c.token()), String.class).getBody();
        assertThat(csv).contains("\"'+evil,\"\"name\"\"\nline2\"").contains("\"'@SUM(A1)\"");
        assertThat(csv).doesNotContain(oldNo);
        for (String line : csv.split("\n")) {
            assertThat(line).as("no raw formula cell").doesNotContain(",+evil").doesNotContain(",@SUM").doesNotContain(",=");
        }
        String older = exchange("/v1/pharmacy/payables/export?month=" + now.minusMonths(2), HttpMethod.GET, authed(c.token()), String.class).getBody();
        assertThat(older).contains(oldNo).doesNotContain("+evil");
        for (String bad : List.of("2026-13", "2026-1", "garbage", "2026/12", "20261")) {
            assertThat(exchange("/v1/pharmacy/payables/export?month=" + bad, HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().value()).as(bad).isEqualTo(400);
        }
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.payables_exported'", c.t())).isEqualTo(2);
    }

    @Test
    void p16_every_write_is_audited_with_ids_and_amounts_only() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID r = receipt(c, s, "100.00", 1);
        bill(c, r, new BigDecimal("100.00"));
        pay(c, payBody(s, "40.00", List.of(alloc(r, "40.00"))));
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('pharmacy.supplier_bill_recorded','pharmacy.supplier_payment_recorded')", c.t())).isEqualTo(2);
        String after = su().queryForList("SELECT coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action LIKE 'pharmacy.supplier_%'", String.class, c.t()).toString();
        assertThat(after).doesNotContain("UTR-QA").doesNotContain("QaSup");
        // a refused payment leaves no audit row
        pay(c, payBody(s, "1000.00", List.of(alloc(r, "1000.00"))));
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.supplier_payment_recorded'", c.t())).isEqualTo(1);
    }

    @Test
    void p17_zero_subtotal_receipt_does_not_divide_by_zero() {
        Clinic c = clinic();
        UUID s = supplier(c);
        ResponseEntity<Map> zero = bill(c, receipt(c, s, "0.00", 0), BigDecimal.ZERO);
        assertThat(zero.getStatusCode()).as("%s", zero.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(zero.getBody().get("matchStatus")).isEqualTo("matched");
        ResponseEntity<Map> some = bill(c, receipt(c, s, "0.00", 0), new BigDecimal("5.00"));
        assertThat(some.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(some.getBody().get("matchStatus")).isEqualTo("mismatch");
    }

    @Test
    void p18_reversed_receipts_and_receipts_without_a_supplier_are_not_payable() {
        Clinic c = clinic();
        UUID s = supplier(c);
        UUID rev = receipt(c, s, "700.00", 3);
        su().update("UPDATE goods_receipts SET status = 'reversed' WHERE id = ?", rev);
        UUID nosup = su().queryForObject("INSERT INTO goods_receipts (tenant_id, supplier_name_snapshot, supplier_key, bill_number, bill_date, subtotal, line_count, posted_by) " +
                "VALUES (?, 'Typed', 'typed', 'T1', current_date, 50, 1, ?) RETURNING id", UUID.class, c.t(), c.staff().id());
        assertThat(payables(c, "")).isEmpty();
        assertThat(bill(c, rev, new BigDecimal("700.00")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(bill(c, nosup, new BigDecimal("50.00")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(c, payBody(s, "10.00", List.of(alloc(rev, "10.00")))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT count(*) FROM supplier_payments WHERE tenant_id = ?", c.t())).isZero();
    }
}
