package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W17 QA-A, PHL-036: concurrency, replay across devices, Rx gate, oversell, input and permission edges of the offline-bill sync. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S17QaPhl036ApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(5700000);
    private static final String URL = "/v1/pharmacy/sync/bills";

    private record Clinic(SeededTenant tenant, String token, Object code, Object itemId) {
        UUID t() {
            return tenant.id();
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9194" + String.format("%08d", PHONE.incrementAndGet());
    }

    private Clinic clinic(int stock, boolean rx) {
        SeededTenant t = seedTenant();
        String token = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@q36.test", phone(), false));
        ResponseEntity<Map> st = exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "W17 QA offline sync test")), Map.class);
        assertThat(st.getStatusCode()).as("%s", st.getBody()).isEqualTo(HttpStatus.OK);
        Map item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Q36 item " + UUID.randomUUID().toString().substring(0, 6),
                "isRx", rx, "price", 100.00, "taxRatePercent", 0, "stockQty", stock)), Map.class).getBody();
        return new Clinic(t, token, item.get("code"), item.get("id"));
    }

    private static Map<String, Object> bill(Clinic c, String device, int seq, int qty, Object pay, String createdAt) {
        Map<String, Object> b = new HashMap<>();
        b.put("clientId", UUID.randomUUID().toString());
        b.put("provisionalNo", "PH-OFF-" + device + "-" + String.format("%04d", seq));
        b.put("createdAt", createdAt);
        b.put("lines", List.of(Map.of("chargeCode", c.code(), "quantity", qty)));
        if (pay != null) b.put("payments", List.of(Map.of("method", "cash", "amount", pay)));
        return b;
    }

    private static Map<String, Object> bill(Clinic c, String device, int seq, int qty) {
        return bill(c, device, seq, qty, null, Instant.now().minusSeconds(3600).toString());
    }

    private ResponseEntity<Map> sync(String token, String device, List<Map<String, Object>> bills) {
        return exchange(URL, HttpMethod.POST, authedJsonBody(token, Map.of("deviceId", device, "bills", bills)), Map.class);
    }

    private static List<Map<String, Object>> results(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("results");
    }

    private int stock(Clinic c) {
        return su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?::uuid", Integer.class, c.itemId());
    }

    private int invoices(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ?", Integer.class, c.t());
    }

    // ---- S36-01: two devices upload the same batch at the same instant ----
    @Test
    void concurrentIdenticalBatchesBillOnceAndMoveStockOnce() throws Exception {
        Clinic c = clinic(100, false);
        List<Map<String, Object>> bills = new ArrayList<>();
        for (int i = 1; i <= 8; i++) bills.add(bill(c, "D1", i, 1));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> f1 = pool.submit(() -> sync(c.token(), "D1", bills)), f2 = pool.submit(() -> sync(c.token(), "D1", bills));
            for (ResponseEntity<Map> r : List.of(f1.get(), f2.get())) {
                for (Map<String, Object> x : results(r)) assertThat(x.get("status")).as("%s", x).isIn("created", "duplicate", "conflict");
            }
        } finally {
            pool.shutdownNow();
        }
        // the answer to a conflict can be lost, so the device retries until it is settled
        for (int i = 0; i < 2; i++) results(sync(c.token(), "D1", bills));
        assertThat(invoices(c)).as("one invoice per bill").isEqualTo(8);
        assertThat(stock(c)).as("stock moved once per bill").isEqualTo(92);
        assertThat(su().queryForObject("SELECT count(*) FROM offline_bill_receipts WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(8);
        assertThat(results(sync(c.token(), "D1", bills))).allSatisfy(x -> assertThat(x.get("status")).isEqualTo("duplicate"));
    }

    // ---- S36-02: the last unit sold on two devices ----
    @Test
    void lastUnitIsSoldOnce() throws Exception {
        Clinic c = clinic(1, false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> f1 = pool.submit(() -> sync(c.token(), "D1", List.of(bill(c, "D1", 1, 1))));
            Future<ResponseEntity<Map>> f2 = pool.submit(() -> sync(c.token(), "D2", List.of(bill(c, "D2", 1, 1))));
            List<Object> st = new ArrayList<>();
            for (ResponseEntity<Map> r : List.of(f1.get(), f2.get())) st.add(results(r).get(0).get("status"));
            assertThat(st).as("PHL-037: both sales happened, the second one is an oversold conflict for review").containsExactly("created", "created");
        } finally {
            pool.shutdownNow();
        }
        assertThat(stock(c)).isZero();
        assertThat(invoices(c)).isEqualTo(2);
        assertThat(su().queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ? AND type = 'oversold'", Integer.class, c.t())).isEqualTo(1);
    }

    // ---- S36-03: a retry from a different device id is not billed twice ----
    @Test
    void sameClientIdFromAnotherDeviceIsADuplicate() {
        Clinic c = clinic(10, false);
        Map<String, Object> b = bill(c, "D1", 1, 1);
        String no = (String) results(sync(c.token(), "D1", List.of(b))).get(0).get("invoiceNumber");
        Map<String, Object> moved = new HashMap<>(b);
        moved.put("provisionalNo", "PH-OFF-D2-0001");
        Map<String, Object> r = results(sync(c.token(), "D2", List.of(moved))).get(0);
        assertThat(r.get("status")).isEqualTo("duplicate");
        assertThat(r.get("invoiceNumber")).isEqualTo(no);
        assertThat(invoices(c)).isEqualTo(1);
        assertThat(stock(c)).isEqualTo(9);
    }

    // ---- S36-05: oversell inside one batch ----
    @Test
    void secondBillOfABatchCannotOversell() {
        Clinic c = clinic(10, false);
        List<Map<String, Object>> r = results(sync(c.token(), "D1", List.of(bill(c, "D1", 1, 6), bill(c, "D1", 2, 6))));
        assertThat(r).extracting(x -> x.get("status")).containsExactly("created", "created"); // PHL-037: the bill stands, stock stops at 0, 2 units go to review
        assertThat(stock(c)).isZero();
        assertThat(invoices(c)).isEqualTo(2);
        assertThat(su().queryForObject("SELECT (details->>'totalShort')::int FROM sync_conflicts WHERE tenant_id = ? AND type = 'oversold'", Integer.class, c.t())).isEqualTo(2);
    }

    // ---- S36-06/07 (PHL-037): an Rx-only item without a valid link is no longer refused offline: the sale stands and a high-priority rx_unlinked conflict is raised ----
    @Test
    void anRxOnlyItemWithoutAValidLinkStandsAndRaisesAnRxUnlinkedConflict() {
        Clinic c = clinic(10, true);
        List<Map<String, Object>> r = results(sync(c.token(), "D1", List.of(bill(c, "D1", 1, 1))));
        assertThat(r.get(0).get("status")).as("%s", r.get(0)).isEqualTo("created");
        Map<String, Object> forged = bill(c, "D1", 2, 1);
        forged.put("lines", List.of(Map.of("chargeCode", c.code(), "quantity", 1, "prescriptionItemId", UUID.randomUUID().toString())));
        assertThat(results(sync(c.token(), "D1", List.of(forged))).get(0).get("status")).as("unknown prescription item").isEqualTo("created");
        assertThat(invoices(c)).isEqualTo(2);
        assertThat(stock(c)).isEqualTo(8);
        assertThat(su().queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ? AND type = 'rx_unlinked' AND severity = 'high'", Integer.class, c.t())).isEqualTo(2);
    }

    // ---- S36-04: the same client id in another clinic is that clinic's own bill (covered by Phl036); here B cannot use A's invoice ----
    @Test
    void anotherClinicsPrescriptionItemIsNotUsable() {
        Clinic a = clinic(10, true), b = clinic(10, true);
        UUID foreignItem = su().queryForList("SELECT id FROM prescription_items LIMIT 1", UUID.class).stream().findFirst().orElse(UUID.randomUUID());
        Map<String, Object> x = bill(b, "D1", 1, 1);
        x.put("lines", List.of(Map.of("chargeCode", b.code(), "quantity", 1, "prescriptionItemId", foreignItem.toString())));
        assertThat(results(sync(b.token(), "D1", List.of(x))).get(0).get("status")).isEqualTo("created"); // PHL-037: the foreign line is "no valid link": flagged, never used
        assertThat(su().queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ? AND type = 'rx_unlinked'", Integer.class, b.t())).isEqualTo(1);
        assertThat(invoices(a)).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ?", Integer.class, a.t())).isZero();
    }

    // ---- S36-08: a device clock far in the future or past must not date a GST invoice ----
    @Test
    void extremeDeviceClocksAreNotAcceptedAsTheInvoiceDate() {
        Clinic c = clinic(10, false);
        List<Map<String, Object>> r = results(sync(c.token(), "D1", List.of(
                bill(c, "D1", 1, 1, null, "2099-01-01T00:00:00Z"), bill(c, "D1", 2, 1, null, "1970-01-01T00:00:00Z"))));
        assertThat(r).extracting(x -> x.get("status")).as("createdAt far in the future or past: %s", r).doesNotContain("created");
    }

    // ---- S36-09/10/11/12 ----
    @Test
    void permissionsPaymentsAndMalformedInput() {
        Clinic c = clinic(10, false);
        String noPay = loginAndGetAccessToken(seedStaff(c.tenant(), seedRole(c.t(), "Seller", false, fullGrant("pharmacy"), new ModuleGrant("billing", true, true, false, false, false, false, false)),
                "s" + c.t() + "@q36.test", phone(), false));
        assertThat(results(sync(noPay, "D2", List.of(bill(c, "D2", 1, 1)))).get(0).get("status")).as("seller without payments").isEqualTo("created");
        ResponseEntity<Map> paid = sync(noPay, "D2", List.of(bill(c, "D2", 2, 1, 100.0, Instant.now().minusSeconds(60).toString())));
        assertThat(paid.getStatusCode()).as("payment without billing:edit: %s", paid.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        int before = invoices(c);

        ResponseEntity<Map> over = sync(c.token(), "D3", List.of(bill(c, "D3", 1, 1, 100000.0, Instant.now().minusSeconds(60).toString())));
        assertThat(over.getStatusCode().is5xxServerError()).as("overpayment %s", over.getBody()).isFalse();
        if (over.getStatusCode() == HttpStatus.OK && "created".equals(((List<Map>) over.getBody().get("results")).get(0).get("status"))) {
            Double paidSum = su().queryForObject("SELECT COALESCE(sum(amount),0)::float8 FROM payments WHERE tenant_id = ?", Double.class, c.t());
            assertThat(paidSum).as("payments recorded above the invoice total").isLessThanOrEqualTo(100.0);
        }
        assertThat(invoices(c)).isGreaterThanOrEqualTo(before);

        assertThat(sync(c.token(), "D1", List.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sync(c.token(), "bad device!", List.of(bill(c, "D1", 9, 1))).getStatusCode().is4xxClientError()).isTrue();
        for (int q : new int[]{0, -1}) {
            ResponseEntity<Map> r = sync(c.token(), "D1", List.of(bill(c, "D1", 20 + Math.abs(q), q)));
            boolean rejected = r.getStatusCode() == HttpStatus.BAD_REQUEST || (r.getStatusCode() == HttpStatus.OK && !"created".equals(((List<Map>) r.getBody().get("results")).get(0).get("status")));
            assertThat(rejected).as("quantity %d: %s", q, r.getBody()).isTrue();
        }
        assertThat(stock(c)).as("no negative or zero quantity moved stock upward").isLessThanOrEqualTo(9);
        assertThat(exchange(URL, HttpMethod.POST, jsonBody(Map.of("deviceId", "D1", "bills", List.of())), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
