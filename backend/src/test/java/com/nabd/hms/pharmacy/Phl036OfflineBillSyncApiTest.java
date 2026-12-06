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
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-036: bills made offline sync exactly once (replay, two devices, conflicts, tenancy, chaos). */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl036OfflineBillSyncApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(3600000);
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
        return "+9195" + String.format("%08d", PHONE.incrementAndGet());
    }

    private Clinic clinic(int stock) {
        SeededTenant t = seedTenant();
        SeededStaff staff = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@p36.test", phone(), false);
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "PHL-036 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Offline item " + UUID.randomUUID().toString().substring(0, 6),
                "isRx", false, "price", 100.00, "taxRatePercent", 0, "stockQty", stock)), Map.class).getBody();
        return new Clinic(t, token, item.get("code"), item.get("id"));
    }

    private static Map<String, Object> bill(Clinic c, String device, int seq, int qty, boolean paid) {
        Map<String, Object> b = new HashMap<>();
        b.put("clientId", UUID.randomUUID().toString());
        b.put("provisionalNo", "PH-OFF-" + device + "-" + String.format("%04d", seq));
        b.put("createdAt", Instant.now().minusSeconds(3600).toString());
        b.put("lines", List.of(Map.of("chargeCode", c.code(), "quantity", qty)));
        if (paid) b.put("payments", List.of(Map.of("method", "cash", "amount", 100.00 * qty)));
        return b;
    }

    private ResponseEntity<Map> sync(String token, String device, List<Map<String, Object>> bills) {
        return exchange(URL, HttpMethod.POST, authedJsonBody(token, Map.of("deviceId", device, "bills", bills)), Map.class);
    }

    private int stockOf(Clinic c) {
        return su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?::uuid", Integer.class, c.itemId());
    }

    private int invoices(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ?", Integer.class, c.t());
    }

    private static List<Map<String, Object>> results(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("results");
    }

    @Test
    void fiftyOfflineBillsSyncOnceAndAReplayThreeTimesCreatesNothingMore() {
        Clinic c = clinic(200);
        List<Map<String, Object>> bills = new ArrayList<>();
        for (int i = 1; i <= 50; i++) bills.add(bill(c, "D1", i, 1, true));

        List<Map<String, Object>> first = results(sync(c.token(), "D1", bills));
        assertThat(first).hasSize(50).allSatisfy(r -> assertThat(r.get("status")).isEqualTo("created"));
        assertThat(first).extracting(r -> r.get("invoiceNumber")).doesNotContainNull().doesNotHaveDuplicates();
        assertThat(first).extracting(r -> r.get("clientId")).containsExactlyElementsOf(bills.stream().map(b -> b.get("clientId")).toList());
        assertThat(invoices(c)).isEqualTo(50);
        assertThat(stockOf(c)).isEqualTo(150);
        assertThat(su().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ? AND provisional_no LIKE 'PH-OFF-D1-%' AND device_id = 'D1' " +
                "AND created_offline_at IS NOT NULL", Integer.class, c.t())).isEqualTo(50);

        for (int i = 0; i < 3; i++) {
            List<Map<String, Object>> again = results(sync(c.token(), "D1", bills));
            assertThat(again).allSatisfy(r -> assertThat(r.get("status")).isEqualTo("duplicate"));
            assertThat(again).extracting(r -> r.get("invoiceNumber")).containsExactlyElementsOf(first.stream().map(r -> r.get("invoiceNumber")).toList());
        }
        assertThat(invoices(c)).as("0 duplicates").isEqualTo(50);
        assertThat(stockOf(c)).as("stock moved once").isEqualTo(150);
        assertThat(su().queryForObject("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND invoice_id IS NOT NULL", Integer.class, c.t())).isEqualTo(50);
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.offline_bill.synced.v1'", Integer.class, c.t())).isEqualTo(50);
    }

    @Test
    void sameBillTwiceInOneRequestIsBilledOnce() {
        Clinic c = clinic(20);
        Map<String, Object> b = bill(c, "D1", 1, 1, false);
        List<Map<String, Object>> r = results(sync(c.token(), "D1", List.of(b, b)));
        assertThat(r).extracting(x -> x.get("status")).containsExactly("created", "duplicate");
        assertThat(invoices(c)).isEqualTo(1);
    }

    @Test
    void twoDevicesNeverCollideAndAReusedNumberIsRefused() {
        Clinic c = clinic(50);
        assertThat(results(sync(c.token(), "D1", List.of(bill(c, "D1", 1, 1, false))))).extracting(r -> r.get("status")).containsExactly("created");
        assertThat(results(sync(c.token(), "D2", List.of(bill(c, "D2", 1, 1, false))))).extracting(r -> r.get("status")).containsExactly("created");

        Map<String, Object> other = bill(c, "D1", 1, 1, false); // another bill claiming D1's number 0001
        assertThat(results(sync(c.token(), "D1", List.of(other)))).singleElement().satisfies(r -> {
            assertThat(r.get("status")).isEqualTo("conflict");
            assertThat(r.get("error")).isEqualTo("provisional-no-reused");
        });
        Map<String, Object> wrong = bill(c, "D2", 2, 1, false); // D2's number sent as D1
        assertThat(results(sync(c.token(), "D1", List.of(wrong)))).singleElement().satisfies(r -> assertThat(r.get("error")).isEqualTo("provisional-no-invalid"));
        assertThat(invoices(c)).isEqualTo(2);
    }

    @Test
    void aBillThatCannotBeBilledIsAConflictWritesNothingAndDoesNotStopTheOthers() {
        Clinic c = clinic(5);
        Map<String, Object> unknown = bill(c, "D1", 2, 1, false); // PHL-037: a short shelf no longer refuses a bill (it becomes a review conflict); an item the price list does not know still does
        unknown.put("lines", List.of(Map.of("chargeCode", "NO-SUCH-ITEM", "quantity", 1)));
        List<Map<String, Object>> bills = List.of(bill(c, "D1", 1, 2, false), unknown, bill(c, "D1", 3, 2, false));
        List<Map<String, Object>> r = results(sync(c.token(), "D1", bills));
        assertThat(r).extracting(x -> x.get("status")).containsExactly("created", "conflict", "created");
        assertThat(r.get(1).get("error")).isEqualTo("unknown-charge");
        assertThat(invoices(c)).isEqualTo(2);
        assertThat(stockOf(c)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM offline_bill_receipts WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(2);
        // a retry of the whole batch: the two synced bills are duplicates, the conflict is still a conflict, still nothing written
        assertThat(results(sync(c.token(), "D1", bills))).extracting(x -> x.get("status")).containsExactly("duplicate", "conflict", "duplicate");
        assertThat(invoices(c)).isEqualTo(2);
    }

    @Test
    void batchOfMoreThan100Is413() {
        Clinic c = clinic(5);
        List<Map<String, Object>> bills = new ArrayList<>();
        for (int i = 1; i <= 101; i++) bills.add(bill(c, "D1", i, 1, false));
        assertThat(sync(c.token(), "D1", bills).getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
        assertThat(invoices(c)).isZero();
    }

    @Test
    void theClientIdIsScopedToTheClinicAndPermissionsAreChecked() {
        Clinic a = clinic(10);
        Clinic b = clinic(10);
        Map<String, Object> ba = bill(a, "D1", 1, 1, false);
        Map<String, Object> bb = new HashMap<>(bill(b, "D1", 1, 1, false));
        bb.put("clientId", ba.get("clientId")); // the same client id and number in another clinic is a new bill there
        assertThat(results(sync(a.token(), "D1", List.of(ba)))).extracting(x -> x.get("status")).containsExactly("created");
        assertThat(results(sync(b.token(), "D1", List.of(bb)))).extracting(x -> x.get("status")).containsExactly("created");
        assertThat(invoices(a)).isEqualTo(1);
        assertThat(invoices(b)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM offline_bill_receipts WHERE tenant_id = ?", Integer.class, a.t())).isEqualTo(1);

        // under clinic A's own tenant binding, clinic B's receipt is invisible (RLS)
        assertThat(inTenantTx(a.t(), () -> jdbc.queryForObject("SELECT count(*) FROM offline_bill_receipts WHERE tenant_id = ?", Integer.class, b.t()))).isZero();

        String viewer = loginAndGetAccessToken(seedStaff(a.tenant(), seedRole(a.t(), "Viewer", false, new ModuleGrant("pharmacy", true, true, false, false, false, false, false)),
                "v" + a.t() + "@p36.test", phone(), false));
        assertThat(sync(viewer, "D1", List.of(bill(a, "D1", 2, 1, false))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(invoices(a)).isEqualTo(1);
    }

    /** 500 bills, random batch sizes, and after every upload a random earlier batch is re-sent as if the answer was lost: 0 lost, 0 duplicate. */
    @Test
    void chaosFlapsNeverLoseOrDuplicateABill() {
        Clinic c = clinic(1000);
        Random rnd = new Random(36);
        List<Map<String, Object>> queue = new ArrayList<>();
        for (int i = 1; i <= 500; i++) queue.add(bill(c, "D9", i, 1, false));
        List<List<Map<String, Object>>> sent = new ArrayList<>();
        int at = 0;
        while (at < queue.size()) {
            int n = Math.min(1 + rnd.nextInt(40), queue.size() - at);
            List<Map<String, Object>> batch = queue.subList(at, at + n);
            at += n;
            sent.add(batch);
            if (rnd.nextInt(3) == 0) results(sync(c.token(), "D9", batch)); // the answer was lost: the device sends it again below
            results(sync(c.token(), "D9", batch));
            if (rnd.nextBoolean()) results(sync(c.token(), "D9", sent.get(rnd.nextInt(sent.size()))));
        }
        assertThat(invoices(c)).as("0 lost, 0 duplicate").isEqualTo(500);
        assertThat(stockOf(c)).isEqualTo(500);
        assertThat(su().queryForObject("SELECT count(DISTINCT provisional_no) FROM invoices WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(500);
        assertThat(su().queryForObject("SELECT count(DISTINCT invoice_number) FROM invoices WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(500);
    }
}
