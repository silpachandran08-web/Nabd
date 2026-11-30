package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-025: supplier list, reorder suggestions from 30-day sales, draft purchase orders per supplier. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl025ReorderSuggestionsApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(5250000);

    @Autowired
    private StockCommands stock;
    @Autowired
    private ClinicClock clock;
    @Autowired
    private DailySalesProjector projector;
    @Autowired
    private ObjectMapper json;

    private record Clinic(SeededTenant tenant, String token, UUID staffId) {
        UUID t() {
            return tenant.id();
        }
    }

    private Clinic clinic(String tag) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), tag + "@p25.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false);
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-025 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, token, staff.id());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID item(Clinic c, String name, int reorderLevel, int onHand) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", name, "isRx", false, "price", 100.00, "taxRatePercent", 12.00)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        su().update("UPDATE pharmacy_item_profiles SET reorder_level = ? WHERE item_id = ?", reorderLevel, id);
        su().update("UPDATE charge_catalogue SET stock_qty = ? WHERE id = ?", onHand, id);
        return id;
    }

    private UUID supplier(Clinic c, String name, int leadTime) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "gstin", "29ABCDE1234F1Z5", "drugLicence", "KA-B-20-123456",
                "paymentTermsDays", 45, "leadTimeDays", leadTime));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private void link(Clinic c, UUID item, UUID supplier, Integer pack) {
        Map<String, Object> body = new HashMap<>();
        body.put("supplierId", supplier);
        body.put("supplierPackSize", pack);
        assertThat(exchange("/v1/pharmacy/items/" + item + "/supplier", HttpMethod.PUT, authedJsonBody(c.token(), body), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    /** qty units out on each of the last 30 clinic days (today included). */
    private void sold(Clinic c, UUID item, int perDay) {
        LocalDate today = clock.clinicDate(c.t());
        su().update("INSERT INTO pharmacy_item_daily_sales (tenant_id, day, item_id, qty_out) SELECT ?, ?::date - g, ?, ? FROM generate_series(0, 29) g",
                c.t(), java.sql.Date.valueOf(today), item, perDay);
    }

    private List<Map> groups(Clinic c, String query) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/reorder-suggestions" + query, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map>) r.getBody().get("groups");
    }

    private static Map line(List<Map> groups, UUID item) {
        return groups.stream().flatMap(g -> ((List<Map>) g.get("lines")).stream()).filter(l -> item.toString().equals(l.get("itemId"))).findFirst().orElse(null);
    }

    @Test
    void formulaIsReorderPlusVelocityTimesLeadMinusOnHandAndOnOrderRoundedUpToThePack() {
        assertThat(PurchaseService.suggestedQty(20, 90, 2, 15, 0, 1)).isEqualTo(11);
        assertThat(PurchaseService.suggestedQty(20, 90, 2, 15, 0, 5)).isEqualTo(15);
        assertThat(PurchaseService.suggestedQty(20, 90, 2, 15, 0, 0)).as("pack unset = 1").isEqualTo(11);
        assertThat(PurchaseService.suggestedQty(20, 90, 2, 15, 11, 1)).as("on order covers it").isZero();
        assertThat(PurchaseService.suggestedQty(20, 90, 2, 40, 0, 1)).as("never negative").isZero();
        assertThat(PurchaseService.suggestedQty(10, 1, 1, 0, 0, 1)).as("a fraction of a unit rounds up").isEqualTo(11);
    }

    @Test
    void ac1SuggestionFromThirtyDaySalesIsElevenRoundedUpToTheSupplierPack() {
        Clinic c = clinic("ac1");
        UUID sup = supplier(c, "Ac1 Pharma", 2);
        UUID packed = item(c, "Ac1 packed", 20, 15);
        UUID loose = item(c, "Ac1 loose", 20, 15);
        link(c, packed, sup, 5);
        link(c, loose, sup, null);
        sold(c, packed, 3);
        sold(c, loose, 3);
        List<Map> g = groups(c, "");
        Map p = line(g, packed);
        assertThat(p).containsEntry("suggestedQty", 15).containsEntry("onHand", 15).containsEntry("onOrder", 0).containsEntry("leadTimeDays", 2)
                .containsEntry("packSize", 5).containsEntry("reorderLevel", 20);
        assertThat(new BigDecimal(p.get("velocity").toString())).isEqualByComparingTo("3");
        assertThat(line(g, loose)).containsEntry("suggestedQty", 11);
        assertThat(g).hasSize(1);
        assertThat(g.get(0)).containsEntry("supplierId", sup.toString()).containsEntry("supplierName", "Ac1 Pharma");
    }

    @Test
    void ac2And3ThreeSuppliersGiveThreeDraftOrdersCarryingTaxIdLicenceAndTerms() {
        Clinic c = clinic("ac2");
        UUID[] sups = {supplier(c, "Alpha Meds", 2), supplier(c, "Beta Meds", 3), supplier(c, "Gamma Meds", 1)};
        List<Map<String, Object>> lines = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            UUID it = item(c, "Ac2 item " + i, 20, 0);
            link(c, it, sups[i], null);
            Map l = line(groups(c, "?supplierId=" + sups[i]), it);
            assertThat(l).isNotNull();
            lines.add(Map.of("supplierId", sups[i], "itemId", it, "qty", l.get("suggestedQty"), "suggestedQty", l.get("suggestedQty")));
        }
        assertThat(groups(c, "")).hasSize(3);

        ResponseEntity<Map> r = exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines", lines)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map> orders = (List<Map>) r.getBody().get("orders");
        assertThat(orders).hasSize(3).allSatisfy(o -> assertThat(o).containsEntry("status", "draft"));
        assertThat(orders.stream().map(o -> o.get("supplierId")).distinct()).hasSize(3);

        Map po = exchange("/v1/pharmacy/purchase-orders/" + orders.get(0).get("id"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(po).containsEntry("gstin", "29ABCDE1234F1Z5").containsEntry("drugLicence", "KA-B-20-123456").containsEntry("paymentTermsDays", 45)
                .containsEntry("supplierName", "Alpha Meds");
        assertThat((List<Map>) po.get("lines")).singleElement().satisfies(l -> assertThat(l).containsEntry("qty", 20).containsEntry("itemName", "Ac2 item 0"));
        Map listed = ((List<Map>) exchange("/v1/pharmacy/suppliers", HttpMethod.GET, authed(c.token()), List.class).getBody()).get(0);
        assertThat(listed).containsEntry("gstin", "29ABCDE1234F1Z5").containsEntry("drugLicence", "KA-B-20-123456").containsEntry("paymentTermsDays", 45);

        assertThat(groups(c, "")).as("the drafts are on order now").isEmpty();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.purchase_order_drafted'", Integer.class, c.t()))
                .isEqualTo(3);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('pharmacy.supplier_created', 'pharmacy.item_supplier_set')",
                Integer.class, c.t())).isEqualTo(6);
    }

    @Test
    void duplicateSupplierIs409AndUnknownIdsAre404() {
        Clinic c = clinic("dup");
        UUID sup = supplier(c, "Dup Meds", 2);
        assertThat(exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", " dup meds ")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        UUID it = item(c, "Dup item", 5, 0);
        assertThat(exchange("/v1/pharmacy/items/" + it + "/supplier", HttpMethod.PUT, authedJsonBody(c.token(), Map.of("supplierId", UUID.randomUUID())), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/items/" + UUID.randomUUID() + "/supplier", HttpMethod.PUT, authedJsonBody(c.token(), Map.of("supplierId", sup)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines",
                List.of(Map.of("supplierId", UUID.randomUUID(), "itemId", it, "qty", 1)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines",
                List.of(Map.of("supplierId", sup, "itemId", UUID.randomUUID(), "qty", 1)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines",
                List.of(Map.of("supplierId", sup, "itemId", it, "qty", 0)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + UUID.randomUUID(), HttpMethod.GET, authed(c.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void withoutPharmacyPurchaseEveryEndpointIs403() {
        Clinic c = clinic("perm");
        UUID viewRole = seedRole(c.t(), "Pharmacy viewer " + UUID.randomUUID().toString().substring(0, 5), false,
                new ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "view@p25.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false));
        assertThat(exchange("/v1/pharmacy/suppliers", HttpMethod.GET, authed(viewer), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(viewer, Map.of("name", "X")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/reorder-suggestions", HttpMethod.GET, authed(viewer), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(viewer, Map.of("lines",
                List.of(Map.of("supplierId", UUID.randomUUID(), "itemId", UUID.randomUUID(), "qty", 1)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void anotherClinicSeesNoSupplierOrderOrRollupRow() {
        Clinic a = clinic("isoA");
        UUID sup = supplier(a, "Iso Meds", 2);
        UUID it = item(a, "Iso item", 20, 0);
        link(a, it, sup, null);
        sold(a, it, 1);
        String po = (String) ((List<Map>) exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(a.token(), Map.of("lines",
                List.of(Map.of("supplierId", sup, "itemId", it, "qty", 5)))), Map.class).getBody().get("orders")).get(0).get("id");

        Clinic b = clinic("isoB");
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po, HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/suppliers", HttpMethod.GET, authed(b.token()), List.class).getBody()).isEmpty();
        assertThat(groups(b, "")).isEmpty();
        assertThat(exchange("/v1/pharmacy/items/" + it + "/supplier", HttpMethod.PUT, authedJsonBody(b.token(), Map.of("supplierId", sup)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(b.token(), Map.of("lines",
                List.of(Map.of("supplierId", sup, "itemId", it, "qty", 1)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // RLS itself (ENABLE + FORCE): b's session reads none of a's rows even without a tenant filter
        for (String table : List.of("suppliers", "purchase_orders", "purchase_order_lines", "pharmacy_item_daily_sales")) {
            assertThat(inTenantTx(b.t(), () -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))).as(table).isZero();
            assertThat(inTenantTx(a.t(), () -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class))).as(table).isPositive();
        }
    }

    @Test
    void projectorRollsDispensesUpIdempotently() throws Exception {
        Clinic c = clinic("proj");
        UUID it = item(c, "Proj item", 20, 0);
        inTenantTx(c.t(), () -> {
            stock.receiveBatch(it, new BatchReceipt("P1", clock.today(c.t()).plusDays(300), new BigDecimal("12.00"), new BigDecimal("7.5000"), 50,
                    null, null, null), c.staffId(), "GRN P1");
            stock.issue(it, 7, null, "Dispensed");
            stock.issue(it, 3, null, "Dispensed");
        });
        var event = json.readTree("{\"itemId\":\"" + it + "\"}");
        for (int i = 0; i < 2; i++) {
            inTenantTx(c.t(), () -> projector.apply(c.t(), event));
        }
        assertThat(su().queryForList("SELECT qty_out FROM pharmacy_item_daily_sales WHERE item_id = ? AND day = ?", Integer.class, it,
                java.sql.Date.valueOf(clock.clinicDate(c.t())))).containsExactly(10);
    }

    @Test
    void ac4SuggestionListFor5000ItemsComputesUnderTwoSecondsFromRollups() {
        Clinic c = clinic("perf");
        UUID[] sups = {supplier(c, "Perf A", 2), supplier(c, "Perf B", 3), supplier(c, "Perf C", 4)};
        su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent, stock_qty, active) " +
                "SELECT ?, 'PF-' || g, 'Perf item ' || lpad(g::text, 5, '0'), 'Pharmacy', 10, 0, 40, true FROM generate_series(1, 5000) g", c.t());
        su().update("INSERT INTO pharmacy_item_profiles (item_id, tenant_id, schedule_class, reorder_level, preferred_supplier_id, supplier_pack_size) " +
                "SELECT c.id, c.tenant_id, 'OTC', 50, (ARRAY[?::uuid, ?::uuid, ?::uuid])[1 + (row_number() OVER (ORDER BY c.code))::int % 3], 10 " +
                "FROM charge_catalogue c WHERE c.tenant_id = ? AND c.code LIKE 'PF-%'", sups[0], sups[1], sups[2], c.t());
        su().update("INSERT INTO pharmacy_item_daily_sales (tenant_id, day, item_id, qty_out) SELECT c.tenant_id, ?::date - d, c.id, 2 " +
                "FROM charge_catalogue c, generate_series(0, 29) d WHERE c.tenant_id = ? AND c.code LIKE 'PF-%'",
                java.sql.Date.valueOf(clock.clinicDate(c.t())), c.t());
        su().execute("ANALYZE pharmacy_item_daily_sales");
        su().execute("ANALYZE pharmacy_item_profiles");
        su().execute("ANALYZE charge_catalogue");

        groups(c, ""); // warm-up
        long worst = 0;
        List<Map> g = null;
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            g = groups(c, "");
            worst = Math.max(worst, (System.nanoTime() - t0) / 1_000_000);
        }
        assertThat(worst).as("worst of 5 runs, ms").isLessThan(2000);
        assertThat(g).hasSize(3);
        assertThat(g.stream().mapToInt(x -> ((List) x.get("lines")).size()).sum()).isEqualTo(5000);
        // 50 + 2/day x lead - 40, rounded up to 10: lead 2 -> 14 -> 20
        Map first = (Map) ((List) g.stream().filter(x -> sups[0].toString().equals(x.get("supplierId"))).findFirst().orElseThrow().get("lines")).get(0);
        assertThat(first).containsEntry("suggestedQty", 20);
    }
}
