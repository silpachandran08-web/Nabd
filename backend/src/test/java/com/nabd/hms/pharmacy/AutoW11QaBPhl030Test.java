package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 11 QA-B: independent PHL-030 / PHL-018 probes (auto-w11-qa-b-testcases.md P1-P10). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW11QaBPhl030Test extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 500_000);

    @Autowired StockCommands stock;

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9194" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic(String mode) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "qb30" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        if (!"external".equals(mode)) {
            assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "QA-B")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        return new Clinic(tenant, staff, token);
    }

    private UUID item(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", false, "price", 10.00,
                "taxRatePercent", 12, "scheduleClass", "OTC", "inHouse", true, "hsnCode", "3004")), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receive(Clinic c, UUID item, int qty, int expiresInDays, String cost) {
        return inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(expiresInDays),
                new BigDecimal("12.00"), new BigDecimal(cost), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    private ResponseEntity<Map> get(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    private String viewerToken(Clinic c) {
        UUID role = seedRole(c.t(), "QaBViewer " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, false, false, false));
        return loginAndGetAccessToken(seedStaff(c.tenant(), role, "qbv" + SEQ.incrementAndGet() + "@q.com", phone(), false));
    }

    @Test
    void p1EmptyClinicReportsAreZeroNotErrors() {
        Clinic c = clinic("in_house");
        Map v = get(c.token(), "/v1/reports/pharmacy/valuation").getBody();
        assertThat(((List) v.get("rows"))).isEmpty();
        assertThat(new BigDecimal(v.get("valueAtCost").toString())).isEqualByComparingTo("0");
        Map s = get(c.token(), "/v1/reports/pharmacy/sales").getBody();
        assertThat(((List) s.get("rows"))).isEmpty();
        assertThat(new BigDecimal(((Map) s.get("totals")).get("netSales").toString())).isEqualByComparingTo("0");
        for (String g : List.of("supplier", "day")) assertThat(get(c.token(), "/v1/reports/pharmacy/sales?groupBy=" + g).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map a = get(c.token(), "/v1/reports/pharmacy/attach-rate").getBody();
        assertThat(((Map) a.get("totals")).get("rate")).as("0 signed -> null rate, not NaN or divide-by-zero").isNull();
    }

    @Test
    void p2p3AccessMatrix() {
        Clinic c = clinic("hybrid");
        String viewer = viewerToken(c);
        for (String p : List.of("valuation", "sales", "attach-rate")) {
            assertThat(get(c.token(), "/v1/reports/pharmacy/" + p).getStatusCode()).as("owner hybrid " + p).isEqualTo(HttpStatus.OK);
            assertThat(get(viewer, "/v1/reports/pharmacy/" + p).getStatusCode()).as("viewer " + p).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(http.exchange(url("/v1/reports/pharmacy/" + p), HttpMethod.GET, null, Map.class).getStatusCode()).as("anon " + p).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        UUID it = item(c, "QaB perm");
        assertThat(get(viewer, "/v1/pharmacy/items/" + it + "/stock-movements").getStatusCode()).as("viewer reads movements (pharmacy view)").isEqualTo(HttpStatus.OK);
    }

    @Test
    void p4DateBoundaries() {
        Clinic c = clinic("in_house");
        LocalDate today = LocalDate.now();
        String base = "/v1/reports/pharmacy/sales?";
        assertThat(get(c.token(), base + "from=2026-12-05&to=2026-12-01").getStatusCode()).as("from>to").isEqualTo(HttpStatus.BAD_REQUEST);
        LocalDate end = LocalDate.of(2026, 12, 5);
        assertThat(get(c.token(), base + "from=" + end.minusDays(366) + "&to=" + end).getStatusCode()).as("366 days apart (= max)").isEqualTo(HttpStatus.OK);
        assertThat(get(c.token(), base + "from=" + end.minusDays(367) + "&to=" + end).getStatusCode()).as("367 days apart").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(c.token(), base + "from=banana").getStatusCode()).as("bad date text").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(c.token(), base + "from=2026-13-45").getStatusCode()).as("impossible date").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(c.token(), base + "to=" + today.plusDays(30)).getStatusCode()).as("future to").isEqualTo(HttpStatus.OK);
        assertThat(get(c.token(), "/v1/reports/pharmacy/attach-rate?from=2026-12-05&to=2026-12-01").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(c.token(), "/v1/reports/pharmacy/attach-rate?from=2020-01-01").getStatusCode()).as("attach 6y range").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void p5BadGroupByIsA400WithProblemJson() {
        Clinic c = clinic("in_house");
        ResponseEntity<Map> v = get(c.token(), "/v1/reports/pharmacy/valuation?groupBy=supplier");
        assertThat(v.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(v.getBody().get("type"))).contains("validation");
        assertThat(get(c.token(), "/v1/reports/pharmacy/sales?groupBy=class").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(c.token(), "/v1/reports/pharmacy/sales?groupBy='; drop table x;--").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void p6ValuationExactnessAndWhichBatchesCount() {
        Clinic c = clinic("in_house");
        UUID it = item(c, "QaB val");
        for (int i = 0; i < 3; i++) receive(c, it, 1, 100, "0.10");
        BigDecimal cost = new BigDecimal(get(c.token(), "/v1/reports/pharmacy/valuation").getBody().get("valueAtCost").toString());
        assertThat(cost).as("3 x 0.10 exact").isEqualByComparingTo("0.30");
        // an expired-date batch and a quarantined batch: spec says "saleable batches"
        UUID expired = receive(c, it, 10, 100, "5.00");
        su().update("UPDATE stock_batches SET expiry_date = current_date - 3 WHERE id = ?", expired);
        UUID quarantined = receive(c, it, 10, 100, "5.00");
        su().update("UPDATE stock_batches SET status = 'quarantined' WHERE id = ?", quarantined);
        Map v = get(c.token(), "/v1/reports/pharmacy/valuation?groupBy=batch").getBody();
        Set<String> keys = new HashSet<>();
        for (Map r : (List<Map>) v.get("rows")) keys.add((String) r.get("key"));
        System.out.println("QAB P6 expired batch valued=" + keys.contains(expired.toString()) + " quarantined valued=" + keys.contains(quarantined.toString())
                + " total cost=" + v.get("valueAtCost"));
        assertThat(keys).as("expired-date batch is not saleable stock").doesNotContain(expired.toString());
        assertThat(keys).as("quarantined batch is not saleable stock").doesNotContain(quarantined.toString());
    }

    @Test
    void p7MovementsBadInputs() {
        Clinic c = clinic("in_house"), other = clinic("in_house");
        UUID it = item(c, "QaB mov");
        receive(c, it, 3, 100, "1.00");
        String base = "/v1/pharmacy/items/" + it + "/stock-movements";
        for (String bad : List.of("limit=abc", "cursor=garbage", "cursor=%00%00", "cursor=-1x"))
            assertThat(get(c.token(), base + "?" + bad).getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
        for (String clamp : List.of("limit=0", "limit=101", "limit=-1")) // PLT-027 convention is 400; this endpoint silently clamps
            System.out.println("QAB P7 stock-movements?" + clamp + " -> " + get(c.token(), base + "?" + clamp).getStatusCode());
        assertThat(get(c.token(), base + "?limit=101").getStatusCode()).as("limit above 100 is refused like every other list (PageRequest rule)").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(c.token(), "/v1/pharmacy/items/" + UUID.randomUUID() + "/stock-movements").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(other.token(), base).getStatusCode()).as("other tenant's item").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(c.token(), "/v1/pharmacy/items/not-a-uuid/stock-movements").getStatusCode().is5xxServerError()).isFalse();
        // a cursor from another item/tenant must not leak rows
        UUID it2 = item(other, "QaB mov2");
        receive(other, it2, 3, 100, "1.00");
        String cursor = (String) get(other.token(), "/v1/pharmacy/items/" + it2 + "/stock-movements?limit=1").getBody().get("nextCursor");
        if (cursor != null) {
            ResponseEntity<Map> r = get(c.token(), base + "?cursor=" + cursor);
            for (Map row : (List<Map>) r.getBody().getOrDefault("items", List.of())) assertThat(row.toString()).doesNotContain(it2.toString());
        }
    }

    @Test
    void p8MovementsKeysetWalk() {
        Clinic c = clinic("in_house");
        UUID it = item(c, "QaB walk");
        for (int i = 0; i < 5; i++) receive(c, it, 1, 100, "1.00");
        String base = "/v1/pharmacy/items/" + it + "/stock-movements";
        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            Map body = get(c.token(), base + "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor)).getBody();
            for (Map row : (List<Map>) body.get("items")) seen.add(String.valueOf(row.get("id")));
            cursor = (String) body.get("nextCursor");
            pages++;
        } while (cursor != null && pages < 10);
        assertThat(pages).isEqualTo(3);
        assertThat(seen).hasSize(5).doesNotHaveDuplicates();
        Map one = get(c.token(), base + "?limit=100").getBody();
        assertThat(((List) one.get("items"))).hasSize(5);
        assertThat(one.get("nextCursor")).isNull();
        List<Map> all = (List<Map>) one.get("items");
        for (int i = 1; i < all.size(); i++)
            assertThat(String.valueOf(all.get(i - 1).get("at") != null ? all.get(i - 1).get("at") : all.get(i - 1).get("createdAt")))
                    .as("newest first").isGreaterThanOrEqualTo(String.valueOf(all.get(i).get("at") != null ? all.get(i).get("at") : all.get(i).get("createdAt")));
    }

    @Test
    void p9ReportReadsDoNotLeakPhiInErrors() {
        Clinic c = clinic("in_house");
        String body = String.valueOf(get(c.token(), "/v1/reports/pharmacy/sales?from=banana").getBody());
        assertThat(body).doesNotContain("Exception").doesNotContain("at com.nabd").doesNotContain("SELECT");
    }
}
