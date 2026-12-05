package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-027: a delivery is received against its purchase order: pre-filled lines, rate variance, damaged to quarantine, register receipt, atomic posting. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl027PoReceiptApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(7270000);

    @Autowired
    private ClinicClock clock;

    private record Clinic(SeededTenant tenant, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private Clinic clinic(String tag) {
        SeededTenant tenant = seedTenant();
        SeededStaff a = seedStaff(tenant, seedFullAccessRole(tenant.id()), tag + "@p27.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false);
        String token = loginAndGetAccessToken(a);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-027")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/purchase-orders/settings", HttpMethod.PUT, authedJsonBody(token, nullThreshold()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, token);
    }

    private static Map<String, Object> nullThreshold() {
        Map<String, Object> m = new HashMap<>();
        m.put("approvalThreshold", null);
        return m;
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID item(Clinic c, String name, String schedule) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 50.00, "taxRatePercent", 12.00, "stockQty", 0));
        if (schedule != null) {
            body.put("scheduleClass", schedule);
        }
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    /** A sent PO with one line per item (qty 10, rate 20.00); returns its body. */
    private Map sentPo(Clinic c, List<UUID> items) {
        ResponseEntity<Map> s = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Sup " + UUID.randomUUID().toString().substring(0, 6),
                "email", "s@sup.test", "leadTimeDays", 2)), Map.class);
        UUID sup = UUID.fromString((String) s.getBody().get("id"));
        List<Map<String, Object>> lines = new ArrayList<>();
        for (UUID it : items) {
            lines.add(Map.of("supplierId", sup, "itemId", it, "qty", 10, "rate", new BigDecimal("20.00")));
        }
        ResponseEntity<Map> r = exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines", lines)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map po = ((List<Map>) r.getBody().get("orders")).get(0);
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po.get("id") + "/send", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return exchange("/v1/pharmacy/purchase-orders/" + po.get("id"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
    }

    private Map<String, Object> line(Object poLineId, String batch, LocalDate expiry, int qty, int free, int damaged, String rate) {
        Map<String, Object> m = new HashMap<>();
        m.put("poLineId", poLineId);
        m.put("batchNo", batch);
        m.put("expiryDate", expiry.toString());
        m.put("mrp", 60.00);
        m.put("rate", new BigDecimal(rate));
        m.put("qty", qty);
        m.put("freeQty", free);
        m.put("damagedQty", damaged);
        return m;
    }

    private ResponseEntity<Map> receive(Clinic c, Object poId, String bill, List<Map<String, Object>> lines) {
        return exchange("/v1/pharmacy/purchase-orders/" + poId + "/receipts", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("billNumber", bill, "billDate", clock.today(c.t()).toString(), "lines", lines)), Map.class);
    }

    private LocalDate future(Clinic c) {
        return clock.today(c.t()).plusMonths(18);
    }

    private int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    private String type(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    @Test
    void tenLineDeliveryPostsInOneRequestAndMovesThePoToReceived() {
        Clinic c = clinic("ten");
        List<UUID> items = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            items.add(item(c, "P27 item " + i, null));
        }
        Map po = sentPo(c, items);
        List<Map> poLines = (List<Map>) po.get("lines");
        assertThat(poLines).hasSize(10).allSatisfy(l -> assertThat(l.get("id")).isNotNull()); // the grid pre-fills from these
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            lines.add(line(poLines.get(i).get("id"), "B" + i, future(c), 10, 0, 0, "20.00"));
        }
        long t0 = System.nanoTime();
        ResponseEntity<Map> r = receive(c, po.get("id"), "BILL-10", lines);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(ms).as("post time ms").isLessThan(120_000);
        assertThat(r.getBody()).containsEntry("poStatus", "received");
        assertThat((List) r.getBody().get("lines")).hasSize(10);
        assertThat(count("SELECT count(*) FROM stock_batches WHERE tenant_id = ? AND status = 'active' AND qty_on_hand = 10", c.t())).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'receipt'", c.t())).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM goods_receipt_lines WHERE tenant_id = ? AND po_line_id IS NOT NULL", c.t())).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.goods_receipt_posted'", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.grn.posted.v1'", c.t())).isEqualTo(1);
        // the same bill again: refused, nothing moves
        ResponseEntity<Map> dup = receive(c, po.get("id"), "BILL-10", lines);
        assertThat(dup.getStatusCode()).isIn(HttpStatus.CONFLICT);
    }

    @Test
    void rateAboveThePoRateIsFlaggedAndTheVarianceIsStored() {
        Clinic c = clinic("var");
        UUID it = item(c, "P27 var item", null);
        Map po = sentPo(c, List.of(it));
        Object pl = ((List<Map>) po.get("lines")).get(0).get("id");
        ResponseEntity<Map> r = receive(c, po.get("id"), "V-1", List.of(line(pl, "VB", future(c), 4, 0, 0, "21.00"))); // PO rate 20.00 -> +5%
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map l = ((List<Map>) r.getBody().get("lines")).get(0);
        assertThat(new BigDecimal(String.valueOf(l.get("rateVariance")))).isEqualByComparingTo("1.00");
        assertThat(new BigDecimal(String.valueOf(l.get("rateVariancePct")))).isEqualByComparingTo("5.00");
        assertThat(l).containsEntry("rateWarning", true);
        assertThat(r.getBody()).containsEntry("poStatus", "partially_received");
        assertThat(count("SELECT count(*) FROM goods_receipt_lines WHERE tenant_id = ? AND rate_variance = 1.00 AND rate_variance_pct = 5.00", c.t())).isEqualTo(1);
    }

    @Test
    void damagedUnitsGoToAQuarantinedBatchAndAreNeverSaleableNorCountedAsReceived() {
        Clinic c = clinic("dmg");
        UUID it = item(c, "P27 dmg item", null);
        Map po = sentPo(c, List.of(it));
        Object pl = ((List<Map>) po.get("lines")).get(0).get("id");
        ResponseEntity<Map> r = receive(c, po.get("id"), "D-1", List.of(line(pl, "DB", future(c), 10, 1, 2, "20.00")));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        // 10 paid - 2 damaged + 1 free = 9 saleable; 2 quarantined
        assertThat(count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'active'", c.t(), it)).isEqualTo(9);
        assertThat(count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'quarantined'", c.t(), it)).isEqualTo(2);
        // the PO still waits for the 2 damaged units to be replaced
        assertThat(r.getBody()).containsEntry("poStatus", "partially_received");
        Map got = exchange("/v1/pharmacy/purchase-orders/" + po.get("id"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(((Map) ((List) got.get("lines")).get(0)).get("receivedQty")).isEqualTo(8);
    }

    @Test
    void controlledItemGetsARegisterReceiptWithRunningBalance() {
        Clinic c = clinic("reg");
        UUID it = item(c, "P27 h1 item", "IN_H1");
        Map po = sentPo(c, List.of(it));
        Object pl = ((List<Map>) po.get("lines")).get(0).get("id");
        assertThat(receive(c, po.get("id"), "R-1", List.of(line(pl, "RB", future(c), 10, 0, 0, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ? AND register_type = 'IN_H1' AND entry_kind = 'receipt' " +
                "AND item_id = ? AND qty = 10 AND running_balance = 10", c.t(), it)).isEqualTo(1);
        // an uncontrolled item writes none
        UUID plain = item(c, "P27 plain item", null);
        Map po2 = sentPo(c, List.of(plain));
        assertThat(receive(c, po2.get("id"), "R-2", List.of(line(((List<Map>) po2.get("lines")).get(0).get("id"), "PB", future(c), 5, 0, 0, "20.00"))).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ? AND item_id = ?", c.t(), plain)).isEqualTo(0);
    }

    @Test
    void oneExpiredLineRefusesTheWholeDeliveryAndNothingIsPosted() {
        Clinic c = clinic("exp");
        UUID a = item(c, "P27 exp a", null), b = item(c, "P27 exp b", null);
        Map po = sentPo(c, List.of(a, b));
        List<Map> pls = (List<Map>) po.get("lines");
        ResponseEntity<Map> r = receive(c, po.get("id"), "E-1", List.of(line(pls.get(0).get("id"), "OK", future(c), 5, 0, 0, "20.00"),
                line(pls.get(1).get("id"), "OLD", clock.today(c.t()).minusDays(1), 5, 0, 0, "20.00")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(r)).endsWith("/batch-expired");
        assertNothingPosted(c, po);
        // a line failing late (more than ordered) also rolls back the earlier line's stock
        ResponseEntity<Map> over = receive(c, po.get("id"), "E-2", List.of(line(pls.get(0).get("id"), "G1", future(c), 5, 0, 0, "20.00"),
                line(pls.get(1).get("id"), "G2", future(c), 11, 0, 0, "20.00")));
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(over)).endsWith("/po-over-receipt");
        assertNothingPosted(c, po);
    }

    private void assertNothingPosted(Clinic c, Map po) {
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).isEqualTo(0);
        assertThat(count("SELECT count(*) FROM stock_batches WHERE tenant_id = ? AND qty_on_hand > 0", c.t())).isEqualTo(0);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'receipt'", c.t())).isEqualTo(0);
        assertThat(count("SELECT COALESCE(sum(received_qty),0) FROM purchase_order_lines WHERE tenant_id = ?", c.t())).isEqualTo(0);
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po.get("id"), HttpMethod.GET, authed(c.token()), Map.class).getBody()).containsEntry("status", "sent");
    }

    @Test
    void cancelledPoOtherClinicsAndLimitedRolesAreRefused() {
        Clinic c = clinic("sec");
        UUID it = item(c, "P27 sec item", null);
        Map po = sentPo(c, List.of(it));
        Object pl = ((List<Map>) po.get("lines")).get(0).get("id");
        Clinic other = clinic("sec2");
        assertThat(receive(other, po.get("id"), "X-1", List.of(line(pl, "XB", future(other), 1, 0, 0, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UUID viewRole = seedRole(c.t(), "P27 view " + UUID.randomUUID().toString().substring(0, 5), false, new ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "v" + UUID.randomUUID().toString().substring(0, 5) + "@p27.test",
                "+9196" + String.format("%08d", PHONE.incrementAndGet()), false));
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po.get("id") + "/receipts", HttpMethod.POST, authedJsonBody(viewer,
                Map.of("billNumber", "V", "billDate", clock.today(c.t()).toString(), "lines", List.of(line(pl, "VB", future(c), 1, 0, 0, "20.00")))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po.get("id") + "/cancel", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = receive(c, po.get("id"), "C-1", List.of(line(pl, "CB", future(c), 1, 0, 0, "20.00")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(r)).endsWith("/po-cancelled");
    }
}
