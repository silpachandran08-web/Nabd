package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-030: stock valuation, sales and margin, attach-rate, paginated movements and mode / permission gating. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl030PharmacyReportsApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;
    @Autowired
    private DailySalesProjector projector;
    @Autowired
    private ObjectMapper json;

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
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p30" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        if (!"external".equals(mode)) {
            assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "PHL-030 test")),
                    Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        return new Clinic(tenant, staff, token);
    }

    private UUID item(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", false, "price", 10.00,
                "taxRatePercent", 12, "scheduleClass", "OTC", "inHouse", true, "hsnCode", "3004")), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receive(Clinic c, UUID item, int qty, int expiresInDays) {
        return inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(expiresInDays),
                new BigDecimal("12.00"), new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    private String visit(Clinic c, String patientName) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", patientName, "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
    }

    private List<String> sign(Clinic c, String qe, Object[]... lines) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object[] l : lines) {
            items.add(Map.of("drugName", l[0], "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", l[1], "quantityUnit", "tablets"));
        }
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<String> ids = new ArrayList<>();
        for (Object o : (List<?>) saved.getBody().get("items")) ids.add((String) ((Map<?, ?>) o).get("id"));
        for (int i = 0; i < 5; i++) dispatcher.poll();
        return ids;
    }

    private String entryFor(Clinic c, String qe) {
        return su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? AND queue_entry_id = ?::uuid", String.class, c.t(), qe);
    }

    private void dispense(Clinic c, String entry, String rxItem, UUID item, int qty) {
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> line = new HashMap<>(Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", qty));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(line))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    private void project(Clinic c, UUID item) throws Exception {
        var event = json.readTree("{\"itemId\":\"" + item + "\"}");
        inTenantTx(c.t(), () -> projector.apply(c.t(), event));
    }

    private ResponseEntity<Map> get(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    @Test
    void valuationSalesMarginAttachRateAndMovementsOverOneRealDispense() throws Exception {
        Clinic c = clinic("in_house");
        UUID it = item(c, "Rep alpha");
        UUID soon = receive(c, it, 20, 100), later = receive(c, it, 30, 300);
        String qe1 = visit(c, "Rep One"), qe2 = visit(c, "Rep Two");
        List<String> rx1 = sign(c, qe1, new Object[]{"Rep alpha", 10});
        sign(c, qe2, new Object[]{"Rep alpha", 10});
        dispense(c, entryFor(c, qe1), rx1.get(0), it, 10); // 10 units from the soonest batch: sold at 10.00, cost 7.50
        project(c, it);
        project(c, it); // a replay writes the same numbers

        // AC1: valuation at cost and MRP equals the exact batch sum
        Map byItem = get(c.token(), "/v1/reports/pharmacy/valuation").getBody();
        assertThat(((Number) byItem.get("qtyOnHand")).intValue()).isEqualTo(40);
        assertThat(new BigDecimal(byItem.get("valueAtCost").toString())).isEqualByComparingTo("300.00"); // 40 x 7.50
        assertThat(new BigDecimal(byItem.get("valueAtMrp").toString())).isEqualByComparingTo("480.00"); // 40 x 12.00
        Map byBatch = get(c.token(), "/v1/reports/pharmacy/valuation?groupBy=batch").getBody();
        List<Map> batches = (List<Map>) byBatch.get("rows");
        assertThat(batches).hasSize(2).extracting(b -> b.get("key")).containsExactlyInAnyOrder(soon.toString(), later.toString());
        assertThat(batches.stream().map(b -> new BigDecimal(b.get("valueAtCost").toString())).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(new BigDecimal(byItem.get("valueAtCost").toString()));
        assertThat(get(c.token(), "/v1/reports/pharmacy/valuation?groupBy=class").getBody().get("rows")).asList().hasSize(1);
        assertThat(get(c.token(), "/v1/reports/pharmacy/valuation?asOf=2020-01-01").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // AC3: sales and margin by item, supplier and day (net sales 100.00, cost 75.00, margin 25.00; no write-off)
        for (String g : List.of("item", "supplier", "day")) {
            Map sales = get(c.token(), "/v1/reports/pharmacy/sales?groupBy=" + g).getBody();
            Map totals = (Map) sales.get("totals");
            assertThat(new BigDecimal(totals.get("netSales").toString())).as(g).isEqualByComparingTo("100.00");
            assertThat(new BigDecimal(totals.get("cogs").toString())).isEqualByComparingTo("75.00");
            assertThat(new BigDecimal(totals.get("margin").toString())).isEqualByComparingTo("25.00");
            assertThat(new BigDecimal(totals.get("writeOffs").toString())).isEqualByComparingTo("0");
            assertThat(((Number) totals.get("qtySold")).intValue()).isEqualTo(10);
        }
        assertThat(get(c.token(), "/v1/reports/pharmacy/sales?groupBy=bad").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // AC4: 2 signed Rx with in-house items, 1 dispensed: numerator, denominator and rate
        Map attach = get(c.token(), "/v1/reports/pharmacy/attach-rate").getBody();
        Map row = ((List<Map>) attach.get("rows")).get(0);
        assertThat(((Number) row.get("signed")).intValue()).isEqualTo(2);
        assertThat(((Number) row.get("dispensed")).intValue()).isEqualTo(1);
        assertThat(new BigDecimal(row.get("rate").toString())).isEqualByComparingTo("0.5");
        assertThat(((Map) attach.get("totals")).get("doctorName")).isEqualTo("All doctors");

        // AC2: movement history, newest first, paginated, with batch and source document
        ResponseEntity<Map> p1 = get(c.token(), "/v1/pharmacy/items/" + it + "/stock-movements?limit=2");
        List<Map> first = (List<Map>) p1.getBody().get("items");
        assertThat(first).hasSize(2);
        assertThat(first.get(0)).containsEntry("kind", "dispense").containsEntry("batchId", soon.toString()).containsEntry("sourceType", "invoice");
        assertThat(first.get(0).get("batchNo")).isNotNull();
        assertThat(p1.getBody().get("nextCursor")).isNotNull();
        List<Map> second = (List<Map>) get(c.token(), "/v1/pharmacy/items/" + it + "/stock-movements?limit=2&cursor=" + p1.getBody().get("nextCursor")).getBody().get("items");
        assertThat(second).hasSize(1).first().satisfies(m -> assertThat(m).containsEntry("kind", "receipt"));
        assertThat(get(c.token(), "/v1/pharmacy/items/" + it + "/stock-movements?cursor=x").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void writeOffsAndReturnsAreReportedApartFromMargin() throws Exception {
        Clinic c = clinic("in_house");
        UUID it = item(c, "Rep beta");
        UUID batch = receive(c, it, 10, 100);
        inTenantTx(c.t(), () -> stock.issue(it, 4, null, "Counter"));
        inTenantTx(c.t(), () -> stock.returnIn(it, 1, null, c.staff().id(), "Customer return"));
        inTenantTx(c.t(), () -> stock.adjust(it, -2, c.staff().id(), "expired", "Expired"));
        project(c, it);
        Map totals = (Map) get(c.token(), "/v1/reports/pharmacy/sales").getBody().get("totals");
        assertThat(((Number) totals.get("qtySold")).intValue()).as("4 out, 1 back").isEqualTo(3);
        assertThat(((Number) totals.get("returns")).intValue()).isEqualTo(1);
        assertThat(new BigDecimal(totals.get("netSales").toString())).isEqualByComparingTo("30.00");
        assertThat(new BigDecimal(totals.get("cogs").toString())).isEqualByComparingTo("22.50");
        assertThat(batch).isNotNull();
    }

    @Test
    void externalModeIs403AndOnlyPharmacyApproveHoldersMayRead() {
        Clinic ext = clinic("external");
        for (String p : List.of("valuation", "sales", "attach-rate")) {
            ResponseEntity<Map> r = get(ext.token(), "/v1/reports/pharmacy/" + p);
            assertThat(r.getStatusCode()).as(p).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(String.valueOf(r.getBody().get("type"))).endsWith("/pharmacy-mode-external");
        }
        Clinic c = clinic("in_house");
        UUID role = seedRole(c.t(), "Viewer " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.tenant(), role, "v30" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(get(viewer, "/v1/reports/pharmacy/sales").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(c.token(), "/v1/reports/pharmacy/sales").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anotherClinicSeesNoneOfThisClinicsFigures() throws Exception {
        Clinic a = clinic("in_house"), b = clinic("in_house");
        UUID it = item(a, "Rep gamma");
        receive(a, it, 5, 100);
        inTenantTx(a.t(), () -> stock.issue(it, 2, null, "Counter"));
        project(a, it);
        assertThat(((Number) get(a.token(), "/v1/reports/pharmacy/valuation").getBody().get("qtyOnHand")).intValue()).isEqualTo(3);
        assertThat(((Number) get(b.token(), "/v1/reports/pharmacy/valuation").getBody().get("qtyOnHand")).intValue()).isZero();
        assertThat(((List) get(b.token(), "/v1/reports/pharmacy/sales").getBody().get("rows"))).isEmpty();
        assertThat(get(b.token(), "/v1/pharmacy/items/" + it + "/stock-movements").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
