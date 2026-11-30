package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Sprint 28 QA of PHL-025 (independent of Phl025ReorderSuggestionsApiTest): suppliers, 30-day reorder suggestions, draft POs. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S28QaPhl025PurchaseApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(5370000);

    @Autowired
    private ClinicClock clock;
    @Autowired
    private PurchaseRepository purchaseRepo;
    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;

    private record Clinic(SeededTenant tenant, String token, UUID staffId) {
        UUID t() {
            return tenant.id();
        }
    }

    private Clinic clinic(String tag) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), tag + "@q25.test", "+9197" + String.format("%08d", PHONE.incrementAndGet()), false);
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-025 QA")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, token, staff.id());
    }

    private String tokenWith(Clinic c, String tag, ModuleGrant pharmacy) {
        UUID role = seedRole(c.t(), "QA25 " + tag + " " + UUID.randomUUID().toString().substring(0, 5), false, pharmacy);
        return loginAndGetAccessToken(seedStaff(c.tenant(), role, tag + UUID.randomUUID().toString().substring(0, 4) + "@q25.test",
                "+9197" + String.format("%08d", PHONE.incrementAndGet()), false));
    }

    private String json(Object v) {
        try {
            return objectMapper.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID item(Clinic c, String name, int reorderLevel, int onHand) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", name, "isRx", false, "price", 50.00, "taxRatePercent", 12.00)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        su().update("UPDATE pharmacy_item_profiles SET reorder_level = ? WHERE item_id = ?", reorderLevel, id);
        su().update("UPDATE charge_catalogue SET stock_qty = ? WHERE id = ?", onHand, id);
        return id;
    }

    private ResponseEntity<Map> postSupplier(Clinic c, Map<String, Object> body) {
        return exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private UUID supplier(Clinic c, String name, int leadTime) {
        ResponseEntity<Map> r = postSupplier(c, Map.of("name", name, "leadTimeDays", leadTime, "paymentTermsDays", 30));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private HttpStatus link(Clinic c, UUID item, UUID supplier, Integer pack) {
        Map<String, Object> body = new HashMap<>();
        body.put("supplierId", supplier);
        body.put("supplierPackSize", pack);
        return (HttpStatus) exchange("/v1/pharmacy/items/" + item + "/supplier", HttpMethod.PUT, authedJsonBody(c.token(), body), Map.class).getStatusCode();
    }

    private void soldPerDay(Clinic c, UUID item, int perDay) {
        su().update("INSERT INTO pharmacy_item_daily_sales (tenant_id, day, item_id, qty_out) SELECT ?, ?::date - g, ?, ? FROM generate_series(0, 29) g",
                c.t(), java.sql.Date.valueOf(clock.clinicDate(c.t())), item, perDay);
    }

    /** A movement at clinic noon of the given day (the log is immutable, so only inserts). */
    private void movement(Clinic c, UUID item, String kind, int delta, LocalDate day) {
        su().update("INSERT INTO pharmacy_stock_movements (tenant_id, item_id, kind, delta, qty_before, qty_after, reason, occurred_at) VALUES (?,?,?,?,?,?,?,?)",
                c.t(), item, kind, delta, 10000, 10000 + delta, "QA25 " + kind, Timestamp.from(clock.dayStart(c.t(), day).plusSeconds(12 * 3600)));
    }

    private List<Map> groups(Clinic c, String query) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/reorder-suggestions" + query, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map>) r.getBody().get("groups");
    }

    private static Map line(List<Map> groups, UUID item) {
        return groups.stream().flatMap(g -> ((List<Map>) g.get("lines")).stream()).filter(l -> item.toString().equals(l.get("itemId"))).findFirst().orElse(null);
    }

    /** What the screen's orderLines() sends: every line of every group that has a supplier, at the suggested quantity. */
    private static List<Map<String, Object>> uiLines(List<Map> groups) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map g : groups) {
            if (g.get("supplierId") == null) continue;
            for (Map l : (List<Map>) g.get("lines")) {
                out.add(Map.of("supplierId", g.get("supplierId"), "itemId", l.get("itemId"), "qty", l.get("suggestedQty"), "suggestedQty", l.get("suggestedQty")));
            }
        }
        return out;
    }

    private ResponseEntity<Map> postOrders(Clinic c, Object lines, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(c.token());
        h.set("Idempotency-Key", key);
        return exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, new HttpEntity<>(json(Map.of("lines", lines)), h), Map.class);
    }

    private int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    // ---- AC1 ----

    @Test
    void ac1EndToEndFromMovementsThirtyDayWindowGivesVelocity3AndSuggestion11RoundedUpToPack() {
        Clinic c = clinic("ac1");
        UUID sup = supplier(c, "QA Ac1 Pharma", 2);
        UUID loose = item(c, "QA ac1 loose", 20, 15);
        UUID packed = item(c, "QA ac1 pack4", 20, 15);
        UUID exact = item(c, "QA ac1 pack11", 20, 15);
        assertThat(link(c, loose, sup, null)).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(link(c, packed, sup, 4)).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(link(c, exact, sup, 11)).isEqualTo(HttpStatus.NO_CONTENT);
        LocalDate today = clock.clinicDate(c.t());
        for (UUID it : List.of(loose, packed, exact)) {
            for (int d = 0; d < 30; d++) {
                movement(c, it, d % 2 == 0 ? "dispense" : "sale", -3, today.minusDays(d)); // 3/day over the last 30 clinic days
            }
            movement(c, it, "sale", -500, today.minusDays(30)); // 30 and 31 days ago: outside the window
            movement(c, it, "dispense", -500, today.minusDays(31));
            movement(c, it, "receipt", 400, today.minusDays(3)); // stock in, write-off and return to supplier are not sales
            movement(c, it, "write_off", -7, today.minusDays(4));
            movement(c, it, "return_out", -9, today.minusDays(5));
            inTenantTx(c.t(), () -> {
                for (int d = 0; d <= 31; d++) {
                    LocalDate day = today.minusDays(d);
                    purchaseRepo.recomputeDailySales(c.t(), it, day, clock.dayStart(c.t(), day), clock.dayStart(c.t(), day.plusDays(1)));
                }
            });
        }
        List<Map> g = groups(c, "");
        Map l = line(g, loose);
        assertThat(new BigDecimal(l.get("velocity").toString())).isEqualByComparingTo("3");
        assertThat(l).containsEntry("suggestedQty", 11).containsEntry("onHand", 15).containsEntry("onOrder", 0).containsEntry("leadTimeDays", 2);
        assertThat(line(g, packed)).containsEntry("suggestedQty", 12);
        assertThat(line(g, exact)).containsEntry("suggestedQty", 11);
    }

    @Test
    void realDispenseReachesTheRollupThroughTheOutbox() {
        Clinic c = clinic("evt");
        UUID it = item(c, "QA evt item", 20, 0);
        inTenantTx(c.t(), () -> {
            stock.receiveBatch(it, new BatchReceipt("Q1", clock.today(c.t()).plusDays(300), new BigDecimal("12.00"), new BigDecimal("7.5000"), 40,
                    null, null, null), c.staffId(), "GRN Q1");
            stock.issue(it, 4, null, "Dispensed");
        });
        for (int i = 0; i < 8; i++) dispatcher.poll();
        assertThat(su().queryForList("SELECT qty_out FROM pharmacy_item_daily_sales WHERE tenant_id = ? AND item_id = ? AND day = ?", Integer.class,
                c.t(), it, java.sql.Date.valueOf(clock.clinicDate(c.t())))).containsExactly(4);
    }

    @Disabled("PHL-025-D2 open: a return/void on a later day than its sale is floored to 0 per day, so 30-day velocity still counts the reversed sale")
    @Test
    void d2ASaleReversedTheNextDayDoesNotCountInVelocity() {
        Clinic c = clinic("d2");
        UUID it = item(c, "QA d2 item", 20, 0);
        LocalDate today = clock.clinicDate(c.t());
        movement(c, it, "sale", -10, today.minusDays(1));
        movement(c, it, "restock", 10, today); // the invoice was voided today
        inTenantTx(c.t(), () -> {
            for (LocalDate day : List.of(today.minusDays(1), today)) {
                purchaseRepo.recomputeDailySales(c.t(), it, day, clock.dayStart(c.t(), day), clock.dayStart(c.t(), day.plusDays(1)));
            }
        });
        assertThat(count("SELECT COALESCE(SUM(qty_out), 0)::int FROM pharmacy_item_daily_sales WHERE tenant_id = ? AND item_id = ?", c.t(), it))
                .as("net units out over the window").isZero();
    }

    // ---- on-order ----

    @Test
    void draftAndSentOrdersReduceTheSuggestionCancelledAndReceivedDoNot() {
        Clinic c = clinic("ord");
        UUID sup = supplier(c, "QA Ord Meds", 2);
        UUID it = item(c, "QA ord item", 20, 15);
        link(c, it, sup, null);
        soldPerDay(c, it, 3);
        assertThat(line(groups(c, ""), it)).containsEntry("suggestedQty", 11);
        postOrders(c, List.of(Map.of("supplierId", sup, "itemId", it, "qty", 5)), UUID.randomUUID().toString());
        assertThat(line(groups(c, ""), it)).containsEntry("onOrder", 5).containsEntry("suggestedQty", 6);
        String second = (String) ((List<Map>) postOrders(c, List.of(Map.of("supplierId", sup, "itemId", it, "qty", 6)), UUID.randomUUID().toString())
                .getBody().get("orders")).get(0).get("id");
        assertThat(line(groups(c, ""), it)).as("fully on order").isNull();
        su().update("UPDATE purchase_orders SET status = 'cancelled' WHERE id = ?::uuid", second);
        assertThat(line(groups(c, ""), it)).containsEntry("onOrder", 5);
        su().update("UPDATE purchase_orders SET status = 'received' WHERE tenant_id = ?", c.t());
        assertThat(line(groups(c, ""), it)).containsEntry("onOrder", 0).containsEntry("suggestedQty", 11);
    }

    // ---- AC2 + AC3 ----

    @Test
    void ac2CreatePosFromTheScreenLinesGivesThreeDraftsAndTheNoSupplierGroupIsLeftOut() {
        Clinic c = clinic("ac2");
        UUID[] sups = {supplier(c, "QA Alpha", 1), supplier(c, "QA Beta", 2), supplier(c, "QA Gamma", 3)};
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 2; j++) {
                UUID it = item(c, "QA ac2 " + i + "-" + j, 10, 0);
                link(c, it, sups[i], 6);
            }
        }
        UUID orphan = item(c, "QA ac2 orphan", 10, 0);
        List<Map> g = groups(c, "");
        assertThat(g).hasSize(4);
        Map none = g.stream().filter(x -> x.get("supplierId") == null).findFirst().orElseThrow();
        assertThat(line(List.of(none), orphan)).containsEntry("leadTimeDays", 0).containsEntry("suggestedQty", 10);
        assertThat(groups(c, "?supplierId=" + sups[0])).singleElement().satisfies(x -> assertThat(x).containsEntry("supplierId", sups[0].toString()));

        ResponseEntity<Map> r = postOrders(c, uiLines(g), UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map> orders = (List<Map>) r.getBody().get("orders");
        assertThat(orders).hasSize(3).allSatisfy(o -> {
            assertThat(o).containsEntry("status", "draft");
            assertThat((List<Map>) o.get("lines")).hasSize(2).allSatisfy(l -> assertThat(l).containsEntry("qty", 12).containsEntry("suggestedQty", 12));
        });
        assertThat(count("SELECT count(*) FROM purchase_orders WHERE tenant_id = ?", c.t())).isEqualTo(3);
        List<Map> after = groups(c, "");
        assertThat(after).singleElement().satisfies(x -> assertThat(x.get("supplierId")).isNull());
    }

    @Test
    void doubleClickWithTheSameKeyMakesThreeOrdersNotSix() {
        Clinic c = clinic("dbl");
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            UUID s = supplier(c, "QA Dbl " + i, 2);
            UUID it = item(c, "QA dbl " + i, 10, 0);
            link(c, it, s, null);
            lines.add(Map.of("supplierId", s, "itemId", it, "qty", 10));
        }
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = postOrders(c, lines, key);
        ResponseEntity<Map> again = postOrders(c, lines, key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("orders").toString()).isEqualTo(first.getBody().get("orders").toString());
        assertThat(count("SELECT count(*) FROM purchase_orders WHERE tenant_id = ?", c.t())).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.purchase_order_drafted'", c.t())).isEqualTo(3);
        HttpHeaders noKey = new HttpHeaders();
        noKey.setContentType(MediaType.APPLICATION_JSON);
        noKey.setBearerAuth(c.token());
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, new HttpEntity<>(json(Map.of("lines", lines)), noKey), Map.class)
                .getStatusCode()).as("no Idempotency-Key").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void ac3VatAndGstinLicenceAndTermsAreStoredShownAndSnapshottedOnThePo() {
        Clinic c = clinic("ac3");
        ResponseEntity<Map> r = postSupplier(c, Map.of("name", "QA Riyadh Medical", "vatNo", "300012345600003", "drugLicence", "SFDA-77",
                "paymentTermsDays", 60, "leadTimeDays", 5));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("vatNo", "300012345600003").containsEntry("drugLicence", "SFDA-77").containsEntry("paymentTermsDays", 60)
                .containsEntry("leadTimeDays", 5).containsEntry("active", true);
        UUID sup = UUID.fromString((String) r.getBody().get("id"));
        UUID it = item(c, "QA ac3 item", 5, 0);
        String po = (String) ((List<Map>) postOrders(c, List.of(Map.of("supplierId", sup, "itemId", it, "qty", 3)), UUID.randomUUID().toString())
                .getBody().get("orders")).get(0).get("id");
        su().update("UPDATE suppliers SET vat_no = '399999999999993', drug_licence = 'NEW', payment_terms_days = 7 WHERE id = ?", sup);
        Map got = exchange("/v1/pharmacy/purchase-orders/" + po, HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(got).containsEntry("vatNo", "300012345600003").containsEntry("drugLicence", "SFDA-77").containsEntry("paymentTermsDays", 60)
                .containsEntry("supplierName", "QA Riyadh Medical").containsEntry("status", "draft");
    }

    @Disabled("PHL-025-D1 open: supplier phone and email from the spec request are not accepted, stored or returned")
    @Test
    void d1SupplierPhoneAndEmailFromTheSpecAreStoredAndReturned() {
        Clinic c = clinic("d1");
        ResponseEntity<Map> r = postSupplier(c, Map.of("name", "QA Phone Meds", "phone", "+919812345678", "email", "orders@qa-phone.test",
                "paymentTermsDays", 30, "leadTimeDays", 2));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("phone", "+919812345678").containsEntry("email", "orders@qa-phone.test");
    }

    // ---- POST /suppliers contract ----

    @Test
    void supplierDuplicateIsCaseInsensitivePerTenantAndASameKeyRetryReplays() {
        Clinic c = clinic("dupe");
        supplier(c, "QA Alpha Meds", 2);
        ResponseEntity<Map> dup = postSupplier(c, Map.of("name", "qa ALPHA meds"));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dup.getBody()).containsEntry("type", "https://api.nabd.health/errors/duplicate-supplier");
        assertThat(supplier(clinic("dupe2"), "QA Alpha Meds", 2)).as("another clinic may use the name").isNotNull();

        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(c.token());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        HttpEntity<String> e = new HttpEntity<>(json(Map.of("name", "QA Retry Meds")), h);
        ResponseEntity<Map> a = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, e, Map.class);
        ResponseEntity<Map> b = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, e, Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("id")).isEqualTo(a.getBody().get("id"));
        assertThat(a.getBody()).containsEntry("paymentTermsDays", 30).containsEntry("leadTimeDays", 2);
        assertThat(count("SELECT count(*) FROM suppliers WHERE tenant_id = ? AND lower(name) = 'qa retry meds'", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.supplier_created' AND entity_id = ?::uuid AND actor_id = ?",
                c.t(), a.getBody().get("id"), c.staffId())).isEqualTo(1);
    }

    @Test
    void badInputIs400AtTheBoundaryNever500() {
        Clinic c = clinic("val");
        List<Map<String, Object>> bad = List.of(
                Map.of("leadTimeDays", 2),
                Map.of("name", "   "),
                Map.of("name", "x".repeat(201)),
                Map.of("name", "QA v1", "leadTimeDays", -1),
                Map.of("name", "QA v2", "leadTimeDays", 91),
                Map.of("name", "QA v3", "paymentTermsDays", -5),
                Map.of("name", "QA v4", "paymentTermsDays", 366),
                Map.of("name", "QA v5", "gstin", "G".repeat(21)),
                Map.of("name", "QA v6", "drugLicence", "L".repeat(61)));
        for (Map<String, Object> b : bad) {
            assertThat(postSupplier(c, b).getStatusCode()).as(b.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(count("SELECT count(*) FROM suppliers WHERE tenant_id = ?", c.t())).isZero();
        UUID sup = supplier(c, "QA Val Meds", 2);
        UUID it = item(c, "QA val item", 5, 0);
        assertThat(link(c, it, sup, 0)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(link(c, it, sup, -3)).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> negLead = new HashMap<>(Map.of("supplierId", sup, "leadTimeDays", -1));
        assertThat(exchange("/v1/pharmacy/items/" + it + "/supplier", HttpMethod.PUT, authedJsonBody(c.token(), negLead), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postOrders(c, List.of(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postOrders(c, List.of(Map.of("supplierId", sup, "itemId", it, "qty", -2)), UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postOrders(c, List.of(Map.of("itemId", it, "qty", 2)), UUID.randomUUID().toString()).getStatusCode())
                .as("no supplier").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/pharmacy/reorder-suggestions?supplierId=not-a-uuid", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Disabled("PHL-025-D3 open: an item whose preferred supplier is inactive is still suggested under it, and Create POs with the screen's lines is 404 for every supplier")
    @Test
    void d3InactiveSupplierIsNotOfferedAsOrderable() {
        Clinic c = clinic("d3");
        UUID live = supplier(c, "QA Live Meds", 2);
        UUID gone = supplier(c, "QA Gone Meds", 2);
        UUID a = item(c, "QA d3 a", 10, 0);
        UUID b = item(c, "QA d3 b", 10, 0);
        link(c, a, live, null);
        link(c, b, gone, null);
        su().update("UPDATE suppliers SET active = false WHERE id = ?", gone);
        List<Map> g = groups(c, "");
        assertThat(postOrders(c, uiLines(g), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Disabled("PHL-025-D4 open: Create POs sends every orderable line in one request and the API caps lines at 2,000, so a large list is 400")
    @Test
    void d4CreatePosForMoreThan2000SuggestedLinesSucceeds() {
        Clinic c = clinic("d4");
        UUID sup = supplier(c, "QA Bulk Meds", 2);
        su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent, stock_qty, active) " +
                "SELECT ?, 'QB-' || g, 'QA bulk ' || lpad(g::text, 5, '0'), 'Pharmacy', 10, 0, 0, true FROM generate_series(1, 2100) g", c.t());
        su().update("INSERT INTO pharmacy_item_profiles (item_id, tenant_id, schedule_class, reorder_level, preferred_supplier_id) " +
                "SELECT c.id, c.tenant_id, 'OTC', 10, ? FROM charge_catalogue c WHERE c.tenant_id = ? AND c.code LIKE 'QB-%'", sup, c.t());
        List<Map> g = groups(c, "");
        List<Map<String, Object>> lines = uiLines(g);
        assertThat(lines).hasSize(2100);
        assertThat(postOrders(c, lines, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // ---- permissions and tenancy ----

    @Test
    void withoutPharmacyEditEverySixEndpointIs403AndEditAloneIsEnough() {
        Clinic c = clinic("perm");
        UUID sup = supplier(c, "QA Perm Meds", 2);
        UUID it = item(c, "QA perm item", 10, 0);
        String po = (String) ((List<Map>) postOrders(c, List.of(Map.of("supplierId", sup, "itemId", it, "qty", 1)), UUID.randomUUID().toString())
                .getBody().get("orders")).get(0).get("id");
        String noEdit = tokenWith(c, "noedit", new ModuleGrant("pharmacy", true, true, false, true, true, true, true));
        assertThat(exchange("/v1/pharmacy/suppliers", HttpMethod.GET, authed(noEdit), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(noEdit, Map.of("name", "QA X")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/items/" + it + "/supplier", HttpMethod.PUT, authedJsonBody(noEdit, Map.of("supplierId", sup)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/reorder-suggestions", HttpMethod.GET, authed(noEdit), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(noEdit, Map.of("lines",
                List.of(Map.of("supplierId", sup, "itemId", it, "qty", 1)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po, HttpMethod.GET, authed(noEdit), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/reorder-suggestions", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(count("SELECT count(*) FROM suppliers WHERE tenant_id = ?", c.t())).isEqualTo(1);

        String editOnly = tokenWith(c, "edit", new ModuleGrant("pharmacy", true, false, true, false, false, false, false));
        assertThat(exchange("/v1/pharmacy/reorder-suggestions", HttpMethod.GET, authed(editOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po, HttpMethod.GET, authed(editOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anotherClinicCannotUseMySupplierOrSeeMyNumbers() {
        Clinic a = clinic("xa");
        UUID supA = supplier(a, "QA Shared Name", 2);
        UUID itA = item(a, "QA xa item", 20, 0);
        link(a, itA, supA, null);
        soldPerDay(a, itA, 9);
        Clinic b = clinic("xb");
        UUID supB = supplier(b, "QA Shared Name", 4);
        UUID itB = item(b, "QA xb item", 20, 0);
        assertThat(link(b, itB, supA, null)).as("b links its item to a's supplier").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(postOrders(b, List.of(Map.of("supplierId", supA, "itemId", itB, "qty", 1)), UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(postOrders(b, List.of(Map.of("supplierId", supB, "itemId", itA, "qty", 1)), UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(groups(b, "?supplierId=" + supA)).isEmpty();
        link(b, itB, supB, null);
        Map lb = line(groups(b, ""), itB);
        assertThat(new BigDecimal(lb.get("velocity").toString())).as("a's sales do not leak").isEqualByComparingTo("0");
        assertThat(lb).containsEntry("suggestedQty", 20).containsEntry("leadTimeDays", 4);
        assertThat(count("SELECT count(*) FROM purchase_orders WHERE tenant_id = ?", b.t())).isZero();
        // RLS is enabled and forced on all four tables, and the app role in b's session sees none of a's rows
        assertThat(su().queryForList("SELECT relname FROM pg_class WHERE relname IN ('suppliers', 'pharmacy_item_daily_sales', 'purchase_orders', " +
                "'purchase_order_lines') AND relkind = 'r' AND relrowsecurity AND relforcerowsecurity", String.class)).hasSize(4);
        assertThat(inTenantTx(b.t(), () -> jdbc.queryForObject("SELECT count(*) FROM suppliers WHERE tenant_id = ?", Integer.class, a.t()))).isZero();
        assertThat(inTenantTx(b.t(), () -> jdbc.queryForObject("SELECT count(*) FROM pharmacy_item_daily_sales WHERE tenant_id = ?", Integer.class, a.t())))
                .isZero();
    }

    // ---- AC4 ----

    @Test
    void ac4FiveThousandItemsWithOpenOrdersAndANoisyNeighbourUnderTwoSeconds() {
        Clinic c = clinic("perf");
        Clinic noise = clinic("perfn");
        UUID[] sups = {supplier(c, "QA Perf A", 2), supplier(c, "QA Perf B", 3), supplier(c, "QA Perf C", 4)};
        LocalDate today = clock.clinicDate(c.t());
        for (Clinic k : List.of(c, noise)) {
            su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent, stock_qty, active) " +
                    "SELECT ?, 'QP-' || g, 'QA perf ' || lpad(g::text, 5, '0'), 'Pharmacy', 10, 0, 40, true FROM generate_series(1, 5000) g", k.t());
            su().update("INSERT INTO pharmacy_item_daily_sales (tenant_id, day, item_id, qty_out) SELECT c.tenant_id, ?::date - d, c.id, 2 " +
                    "FROM charge_catalogue c, generate_series(0, 44) d WHERE c.tenant_id = ? AND c.code LIKE 'QP-%'", java.sql.Date.valueOf(today), k.t());
        }
        su().update("INSERT INTO pharmacy_item_profiles (item_id, tenant_id, schedule_class, reorder_level, preferred_supplier_id, supplier_pack_size) " +
                "SELECT c.id, c.tenant_id, 'OTC', 50, (ARRAY[?::uuid, ?::uuid, ?::uuid])[1 + (row_number() OVER (ORDER BY c.code))::int % 3], 10 " +
                "FROM charge_catalogue c WHERE c.tenant_id = ? AND c.code LIKE 'QP-%'", sups[0], sups[1], sups[2], c.t());
        // 300 open drafts x 50 lines of history: on-order is read from all draft/sent lines
        su().update("INSERT INTO purchase_orders (tenant_id, supplier_id, supplier_name, payment_terms_days, line_count, created_by) " +
                "SELECT ?, ?, 'QA Perf A', 30, 50, ? FROM generate_series(1, 300)", c.t(), sups[0], c.staffId());
        su().update("INSERT INTO purchase_order_lines (tenant_id, po_id, line_order, item_id, qty) " +
                "SELECT o.tenant_id, o.id, g, (SELECT id FROM charge_catalogue WHERE tenant_id = o.tenant_id AND code = 'QP-' || (1 + (abs(hashtext(o.id::text || g)) % 5000))), 1 " +
                "FROM purchase_orders o, generate_series(1, 50) g WHERE o.tenant_id = ?", c.t());
        for (String t : List.of("pharmacy_item_daily_sales", "pharmacy_item_profiles", "charge_catalogue", "purchase_orders", "purchase_order_lines")) {
            su().execute("ANALYZE " + t);
        }
        groups(c, "");
        long worst = 0;
        List<Map> g = null;
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            g = groups(c, "");
            worst = Math.max(worst, (System.nanoTime() - t0) / 1_000_000);
        }
        System.out.println("QA25 AC4 worst ms=" + worst);
        assertThat(worst).as("worst of 5, ms").isLessThan(2000);
        assertThat(g.stream().mapToInt(x -> ((List) x.get("lines")).size()).sum()).isEqualTo(5000);
    }
}
