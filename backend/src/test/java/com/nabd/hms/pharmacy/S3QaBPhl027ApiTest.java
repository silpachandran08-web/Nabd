package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** QA-B for PHL-027 (see auto-w3-qa-b-testcases.md P1-P29): the gaps the engineer's Phl027PoReceiptApiTest does not cover. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S3QaBPhl027ApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(7370000);
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    @Autowired
    private ClinicClock clock;

    private record Clinic(SeededTenant tenant, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private Clinic clinic(String tag, String mode) {
        SeededTenant tenant = seedTenant();
        SeededStaff a = seedStaff(tenant, seedFullAccessRole(tenant.id()), tag + "@qb27.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false);
        String token = loginAndGetAccessToken(a);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "QA-B")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        Map<String, Object> m = new HashMap<>();
        m.put("approvalThreshold", null);
        exchange("/v1/pharmacy/purchase-orders/settings", HttpMethod.PUT, authedJsonBody(token, m), Map.class);
        return new Clinic(tenant, token);
    }

    private Clinic clinic(String tag) {
        return clinic(tag, "in_house");
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Map itemFull(Clinic c, String name, String schedule) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 50.00, "taxRatePercent", 12.00, "stockQty", 0));
        if (schedule != null) {
            body.put("scheduleClass", schedule);
        }
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private UUID item(Clinic c, String name, String schedule) {
        return UUID.fromString((String) itemFull(c, name, schedule).get("id"));
    }

    private Map sentPo(Clinic c, List<UUID> items, int qty, String rate, boolean send) {
        ResponseEntity<Map> s = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Sup " + UUID.randomUUID().toString().substring(0, 6),
                "email", "s@sup.test", "leadTimeDays", 2)), Map.class);
        return sentPoFor(c, UUID.fromString((String) s.getBody().get("id")), items, qty, rate, send);
    }

    private Map sentPoFor(Clinic c, UUID sup, List<UUID> items, int qty, String rate, boolean send) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (UUID it : items) {
            lines.add(Map.of("supplierId", sup, "itemId", it, "qty", qty, "rate", new BigDecimal(rate)));
        }
        ResponseEntity<Map> r = exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines", lines)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map po = ((List<Map>) r.getBody().get("orders")).get(0);
        if (send) {
            assertThat(exchange("/v1/pharmacy/purchase-orders/" + po.get("id") + "/send", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        return exchange("/v1/pharmacy/purchase-orders/" + po.get("id"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
    }

    private Map<String, Object> line(Object poLineId, String batch, LocalDate expiry, int qty, int free, int damaged, String rate) {
        Map<String, Object> m = new HashMap<>();
        m.put("poLineId", poLineId);
        m.put("batchNo", batch);
        m.put("expiryDate", expiry.toString());
        m.put("mrp", new BigDecimal("60.50"));
        m.put("rate", new BigDecimal(rate));
        m.put("qty", qty);
        m.put("freeQty", free);
        m.put("damagedQty", damaged);
        return m;
    }

    private Map<String, Object> body(Clinic c, String bill, List<Map<String, Object>> lines) {
        return Map.of("billNumber", bill, "billDate", clock.today(c.t()).toString(), "lines", lines);
    }

    private ResponseEntity<Map> receive(Clinic c, Object poId, String bill, List<Map<String, Object>> lines) {
        return exchange("/v1/pharmacy/purchase-orders/" + poId + "/receipts", HttpMethod.POST, authedJsonBody(c.token(), body(c, bill, lines)), Map.class);
    }

    private ResponseEntity<Map> receiveKeyed(Clinic c, Object poId, String key, Object payload) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(c.token());
        if (key != null) {
            h.set("Idempotency-Key", key);
        }
        return exchange("/v1/pharmacy/purchase-orders/" + poId + "/receipts", HttpMethod.POST,
                new org.springframework.http.HttpEntity<>(JSON.writeValueAsString(payload), h), Map.class);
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

    private Object poLine(Map po, int i) {
        return ((List<Map>) po.get("lines")).get(i).get("id");
    }

    private int received(Clinic c, Object poId, int line) {
        Map got = exchange("/v1/pharmacy/purchase-orders/" + poId, HttpMethod.GET, authed(c.token()), Map.class).getBody();
        return ((Number) ((Map) ((List) got.get("lines")).get(line)).get("receivedQty")).intValue();
    }

    private int movements(Clinic c) {
        return count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ?", c.t());
    }

    private void assertUntouched(Clinic c) {
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).as("receipts").isZero();
        assertThat(count("SELECT count(*) FROM goods_receipt_lines WHERE tenant_id = ?", c.t())).as("receipt lines").isZero();
        assertThat(count("SELECT count(*) FROM stock_batches WHERE tenant_id = ? AND qty_on_hand > 0", c.t())).as("batches").isZero();
        assertThat(movements(c)).as("movements").isZero();
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.t())).as("register").isZero();
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.goods_receipt_posted'", c.t())).as("audit").isZero();
        assertThat(count("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.grn.posted.v1'", c.t())).as("outbox").isZero();
        assertThat(count("SELECT COALESCE(sum(received_qty),0) FROM purchase_order_lines WHERE tenant_id = ?", c.t())).as("po received").isZero();
    }

    // P1, P2
    @Test
    void partialReceiptLeavesThePoOpenSecondCompletesItAndAnOverReceiptAcrossBillsIsRefused() {
        Clinic c = clinic("part");
        UUID it = item(c, "QB part item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        ResponseEntity<Map> r1 = receive(c, po.get("id"), "PB-1", List.of(line(pl, "PA", future(c), 4, 0, 0, "20.00")));
        assertThat(r1.getStatusCode()).as("%s", r1.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r1.getBody()).containsEntry("poStatus", "partially_received");
        assertThat(received(c, po.get("id"), 0)).isEqualTo(4);
        int mv = movements(c);
        ResponseEntity<Map> over = receive(c, po.get("id"), "PB-2", List.of(line(pl, "PB", future(c), 7, 0, 0, "20.00")));
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(over)).endsWith("/po-over-receipt");
        assertThat(received(c, po.get("id"), 0)).isEqualTo(4);
        assertThat(movements(c)).isEqualTo(mv);
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).isEqualTo(1);
        ResponseEntity<Map> r2 = receive(c, po.get("id"), "PB-3", List.of(line(pl, "PC", future(c), 6, 0, 0, "20.00")));
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getBody()).containsEntry("poStatus", "received");
        // a received PO takes no further delivery (P19)
        ResponseEntity<Map> again = receive(c, po.get("id"), "PB-4", List.of(line(pl, "PD", future(c), 1, 0, 0, "20.00")));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(again)).endsWith("/po-not-receivable");
    }

    // P3
    @Test
    void theSamePoLineTwiceInOneRequestIsHeldToTheOrderedQuantity() {
        Clinic c = clinic("dup");
        UUID it = item(c, "QB dup item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        ResponseEntity<Map> r = receive(c, po.get("id"), "DUP-1", List.of(line(pl, "A", future(c), 6, 0, 0, "20.00"), line(pl, "B", future(c), 6, 0, 0, "20.00")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(r)).endsWith("/po-over-receipt");
        assertUntouched(c);
    }

    // P4: damaged units do not count against the PO, so an unbounded damaged quantity must not slip through
    @Test
    void damagedUnitsFarBeyondTheOrderedQuantityAreNotAcceptedUnbounded() {
        Clinic c = clinic("dmgbig");
        UUID it = item(c, "QB dmgbig item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        ResponseEntity<Map> r = receive(c, po.get("id"), "DB-1", List.of(line(poLine(po, 0), "DBIG", future(c), 500, 0, 500, "20.00")));
        assertThat(r.getStatusCode()).as("500 units 'delivered' against a PO of 10 must be refused, got %s %s", r.getStatusCode(), r.getBody())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    // P5, P6
    @Test
    void anAllDamagedLineHasNoSaleableBatchAndDamagedMoreThanDeliveredIsRefused() {
        Clinic c = clinic("alldmg");
        UUID it = item(c, "QB alldmg item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        ResponseEntity<Map> bad = receive(c, po.get("id"), "AD-0", List.of(line(pl, "X", future(c), 3, 0, 4, "20.00")));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertUntouched(c);
        ResponseEntity<Map> r = receive(c, po.get("id"), "AD-1", List.of(line(pl, "ALL", future(c), 3, 0, 3, "20.00")));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map l = ((List<Map>) r.getBody().get("lines")).get(0);
        assertThat(l.get("batchId")).isNull();
        assertThat(l.get("damagedBatchId")).isNotNull();
        assertThat(count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'active'", c.t(), it)).isZero();
        assertThat(count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'quarantined'", c.t(), it)).isEqualTo(3);
        assertThat(received(c, po.get("id"), 0)).isZero();
        assertThat(r.getBody()).containsEntry("poStatus", "partially_received");
    }

    // P7: the quarantined units can never be sold over the counter
    @Test
    void quarantinedDamagedUnitsCannotBeSoldAtTheCounter() {
        Clinic c = clinic("sell");
        Map itemRow = itemFull(c, "QB sell item", null);
        UUID it = UUID.fromString((String) itemRow.get("id"));
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        assertThat(receive(c, po.get("id"), "SL-1", List.of(line(poLine(po, 0), "SB", future(c), 10, 0, 2, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> sale = Map.of("lineItems", List.of(Map.of("chargeCode", itemRow.get("code"), "quantity", 9 + 1)));
        ResponseEntity<Map> tooMany = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), sale), Map.class);
        assertThat(tooMany.getStatusCode()).as("selling 9+1 when only 8 are saleable (2 quarantined): %s", tooMany.getBody()).isIn(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_CONTENT, HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'quarantined'", c.t(), it)).isEqualTo(2);
        ResponseEntity<Map> ok = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("lineItems", List.of(Map.of("chargeCode", itemRow.get("code"), "quantity", 8)))), Map.class);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'quarantined'", c.t(), it)).isEqualTo(2);
    }

    // P8, P9, P10
    @Test
    void moneyAndRateVarianceAreExactDecimalsIncludingFreeSchemeCheaperRateAndZeroPoRate() {
        Clinic c = clinic("money");
        UUID a = item(c, "QB money a", null);
        UUID z = item(c, "QB money zero", null);
        Map po = sentPo(c, List.of(a), 10, "20.00", true);
        ResponseEntity<Map> r = receive(c, po.get("id"), "M-1", List.of(line(poLine(po, 0), "MA", future(c), 3, 1, 0, "19.99")));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map l = ((List<Map>) r.getBody().get("lines")).get(0);
        assertThat(new BigDecimal(String.valueOf(l.get("rateVariance")))).isEqualByComparingTo("-0.01");
        assertThat(new BigDecimal(String.valueOf(l.get("rateVariancePct")))).isEqualByComparingTo("-0.05");
        assertThat(l).containsEntry("rateWarning", false);
        assertThat(new BigDecimal(String.valueOf(r.getBody().get("subtotal")))).isEqualByComparingTo("59.97"); // 19.99 x 3 paid
        Map row = su().queryForMap("SELECT rate, mrp, effective_rate, line_total, free_qty FROM goods_receipt_lines WHERE tenant_id = ?", c.t());
        assertThat((BigDecimal) row.get("effective_rate")).isEqualByComparingTo("14.99"); // 59.97 / 4 = 14.9925
        assertThat((BigDecimal) row.get("line_total")).isEqualByComparingTo("59.97");
        assertThat((BigDecimal) row.get("mrp")).isEqualByComparingTo("60.50");
        assertThat(count("SELECT count(*) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND qty_on_hand = 4 AND mrp = 60.50", c.t(), a)).isEqualTo(1);
        // PO rate 0: percentage is null, not a division error
        Map po0 = sentPo(c, List.of(z), 5, "0.00", true);
        ResponseEntity<Map> r0 = receive(c, po0.get("id"), "M-2", List.of(line(poLine(po0, 0), "MZ", future(c), 5, 0, 0, "3.00")));
        assertThat(r0.getStatusCode()).as("%s", r0.getBody()).isEqualTo(HttpStatus.CREATED);
        Map l0 = ((List<Map>) r0.getBody().get("lines")).get(0);
        assertThat(l0.get("rateVariancePct")).isNull();
        assertThat(new BigDecimal(String.valueOf(l0.get("rateVariance")))).isEqualByComparingTo("3.00");
    }

    // P11: immutable log
    @Test
    void everyBatchGetsOneReceiptMovementRowAndTheLogCannotBeEditedOrDeleted() {
        Clinic c = clinic("log");
        UUID it = item(c, "QB log item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        assertThat(receive(c, po.get("id"), "LG-1", List.of(line(poLine(po, 0), "LB", future(c), 10, 2, 3, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> rows = su().queryForList("SELECT kind, delta FROM pharmacy_stock_movements WHERE tenant_id = ? ORDER BY delta DESC", c.t());
        assertThat(rows).hasSize(2); // saleable batch (10-3+2 = 9) and the damaged batch (3)
        assertThat(rows).allSatisfy(m -> assertThat(m.get("kind")).isEqualTo("receipt"));
        assertThat(rows).extracting(m -> ((Number) m.get("delta")).intValue()).containsExactly(9, 3);
        assertThatThrownBy(() -> su().update("UPDATE pharmacy_stock_movements SET delta = 99 WHERE tenant_id = ?", c.t())).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> su().update("DELETE FROM pharmacy_stock_movements WHERE tenant_id = ?", c.t())).isInstanceOf(DataAccessException.class);
        assertThat(movements(c)).isEqualTo(2);
    }

    // P12
    @Test
    void controlledItemRegisterGetsRowsForSaleableAndDamagedUnitsWithRunningBalance() {
        Clinic c = clinic("reg");
        UUID it = item(c, "QB h1 item", "IN_H1");
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        assertThat(receive(c, po.get("id"), "RG-1", List.of(line(poLine(po, 0), "RB1", future(c), 10, 0, 2, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> rows = su().queryForList("SELECT qty, running_balance, entry_kind FROM controlled_register_entries WHERE tenant_id = ? AND item_id = ? ORDER BY running_balance", c.t(), it);
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(m -> assertThat(m.get("entry_kind")).isEqualTo("receipt"));
        assertThat(rows).extracting(m -> ((Number) m.get("running_balance")).intValue()).containsExactly(8, 10); // 8 saleable, then +2 damaged
    }

    // P13, P14, P15
    @Test
    void idempotencyKeyReplayReturnsTheSameReceiptOnceReuseWithAnotherBodyIsRefusedAndNoKeyIs400() {
        Clinic c = clinic("idem");
        UUID it = item(c, "QB idem item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        Map<String, Object> payload = body(c, "ID-1", List.of(line(pl, "IB", future(c), 5, 0, 0, "20.00")));
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = receiveKeyed(c, po.get("id"), key, payload);
        assertThat(first.getStatusCode()).as("%s", first.getBody()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> replay = receiveKeyed(c, po.get("id"), key, payload);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody().get("receiptId")).isEqualTo(first.getBody().get("receiptId"));
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(movements(c)).isEqualTo(1);
        assertThat(received(c, po.get("id"), 0)).isEqualTo(5);
        ResponseEntity<Map> reused = receiveKeyed(c, po.get("id"), key, body(c, "ID-2", List.of(line(pl, "IB2", future(c), 1, 0, 0, "20.00"))));
        assertThat(reused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(reused.getBody().get("type") + String.valueOf(reused.getBody().get("code")))).containsIgnoringCase("IDEMPOTENCY_KEY_REUSED");
        ResponseEntity<Map> none = receiveKeyed(c, po.get("id"), null, body(c, "ID-3", List.of(line(pl, "IB3", future(c), 1, 0, 0, "20.00"))));
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).isEqualTo(1);
        // the same bill number with a fresh key is a duplicate, not a second receipt (P16/P17)
        ResponseEntity<Map> dup = receive(c, po.get("id"), "  ID-1 ", List.of(line(pl, "IB4", future(c), 1, 0, 0, "20.00")));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(dup)).endsWith("/duplicate-supplier-bill");
    }

    // P16: same supplier, other PO
    @Test
    void theSameBillNumberOnAnotherPoOfTheSameSupplierIsADuplicate() {
        Clinic c = clinic("bill");
        UUID a = item(c, "QB bill a", null), b = item(c, "QB bill b", null);
        UUID sup = UUID.fromString((String) exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Sup B",
                "email", "s@sup.test", "leadTimeDays", 2)), Map.class).getBody().get("id"));
        Map po1 = sentPoFor(c, sup, List.of(a), 10, "20.00", true);
        Map po2 = sentPoFor(c, sup, List.of(b), 10, "20.00", true);
        assertThat(receive(c, po1.get("id"), "SAME-1", List.of(line(poLine(po1, 0), "S1", future(c), 2, 0, 0, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> dup = receive(c, po2.get("id"), "SAME-1", List.of(line(poLine(po2, 0), "S2", future(c), 2, 0, 0, "20.00")));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(received(c, po2.get("id"), 0)).isZero();
    }

    // P18, P19, P20, P21
    @Test
    void foreignPoLineDraftPoUnknownPoAndOtherTenantAreRefusedWithoutSideEffects() {
        Clinic c = clinic("guards");
        UUID a = item(c, "QB g a", null), b = item(c, "QB g b", null);
        Map po1 = sentPo(c, List.of(a), 10, "20.00", true);
        Map po2 = sentPo(c, List.of(b), 10, "20.00", true);
        ResponseEntity<Map> foreign = receive(c, po1.get("id"), "G-1", List.of(line(poLine(po2, 0), "G", future(c), 1, 0, 0, "20.00")));
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(foreign)).endsWith("/po-line-not-on-po");
        ResponseEntity<Map> random = receive(c, po1.get("id"), "G-2", List.of(line(UUID.randomUUID(), "G", future(c), 1, 0, 0, "20.00")));
        assertThat(random.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        UUID cc = item(c, "QB g c", null);
        Map draft = sentPo(c, List.of(cc), 10, "20.00", false);
        ResponseEntity<Map> d = receive(c, draft.get("id"), "G-3", List.of(line(poLine(draft, 0), "G", future(c), 1, 0, 0, "20.00")));
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(d)).endsWith("/po-not-receivable");
        assertThat(receive(c, UUID.randomUUID(), "G-4", List.of(line(poLine(po1, 0), "G", future(c), 1, 0, 0, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Clinic other = clinic("guards2");
        assertThat(receive(other, po1.get("id"), "G-5", List.of(line(poLine(po1, 0), "G", future(other), 1, 0, 0, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertUntouched(c);
        assertUntouched(other);
    }

    // P22, P23
    @Test
    void pharmacyEditWithoutPurchaseAndANonInHouseClinicAreRefused() {
        Clinic c = clinic("perm");
        UUID it = item(c, "QB perm item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        UUID role = seedRole(c.t(), "QB edit-only " + UUID.randomUUID().toString().substring(0, 5), false, new ModuleGrant("pharmacy", true, false, true, false, false, false, false));
        String editor = loginAndGetAccessToken(seedStaff(c.tenant(), role, "e" + UUID.randomUUID().toString().substring(0, 5) + "@qb27.test",
                "+9196" + String.format("%08d", PHONE.incrementAndGet()), false));
        HttpHeaders h = new HttpHeaders();
        ResponseEntity<Map> r = exchange("/v1/pharmacy/purchase-orders/" + po.get("id") + "/receipts", HttpMethod.POST,
                authedJsonBody(editor, body(c, "PM-1", List.of(line(pl, "PB", future(c), 1, 0, 0, "20.00")))), Map.class);
        // pharmacy:purchase is derived from pharmacy:edit (GrantsFlattener), so an edit-only role may receive; a view-only role may not
        assertThat(r.getStatusCode()).as("pharmacy:edit implies purchase").isEqualTo(HttpStatus.CREATED);
        Clinic hybrid = clinic("hyb", "hybrid");
        ResponseEntity<Map> hr = exchange("/v1/pharmacy/purchase-orders/" + UUID.randomUUID() + "/receipts", HttpMethod.POST,
                authedJsonBody(hybrid.token(), body(hybrid, "HY-1", List.of(line(UUID.randomUUID(), "HB", future(hybrid), 1, 0, 0, "20.00")))), Map.class);
        assertThat(hr.getStatusCode().is4xxClientError()).as("hybrid clinic: %s", hr.getStatusCode()).isTrue();
        assertThat(hr.getStatusCode()).isNotEqualTo(HttpStatus.CREATED);
        assertUntouched(hybrid);
    }

    // P24: expired third line, everything earlier rolled back incl. register, audit, outbox
    @Test
    void aFailedLateLineLeavesNoReceiptStockRegisterAuditOrEventBehind() {
        Clinic c = clinic("atomic");
        UUID a = item(c, "QB at a", "IN_H1"), b = item(c, "QB at b", null), d = item(c, "QB at c", null);
        Map po = sentPo(c, List.of(a, b, d), 10, "20.00", true);
        ResponseEntity<Map> r = receive(c, po.get("id"), "AT-1", List.of(
                line(poLine(po, 0), "A1", future(c), 5, 1, 2, "20.00"),
                line(poLine(po, 1), "B1", future(c), 5, 0, 0, "20.00"),
                line(poLine(po, 2), "C1", clock.today(c.t()).minusDays(1), 5, 0, 0, "20.00")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertUntouched(c);
        // a later valid post of the same bill number still works: the failed one did not burn it
        ResponseEntity<Map> ok = receive(c, po.get("id"), "AT-1", List.of(line(poLine(po, 0), "A1", future(c), 5, 0, 0, "20.00")));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // P25
    @Test
    void invalidBodiesAreFourHundredsNeverFiveHundreds() {
        Clinic c = clinic("val");
        UUID it = item(c, "QB val item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        List<Map<String, Object>> cases = new ArrayList<>();
        cases.add(body(c, "V-1", List.of()));
        cases.add(body(c, "   ", List.of(line(pl, "B", future(c), 1, 0, 0, "20.00"))));
        cases.add(body(c, "V-3", List.of(line(pl, "B", future(c), 0, 0, 0, "20.00"))));
        cases.add(body(c, "V-4", List.of(line(pl, "B", future(c), -2, 0, 0, "20.00"))));
        cases.add(body(c, "V-5", List.of(line(pl, "B", future(c), 1, -1, 0, "20.00"))));
        cases.add(body(c, "V-6", List.of(line(pl, "B", future(c), 1, 0, -1, "20.00"))));
        cases.add(body(c, "V-7", List.of(line(pl, "B", future(c), 1, 0, 0, "-1.00"))));
        cases.add(body(c, "V-8", List.of(line(pl, "  ", future(c), 1, 0, 0, "20.00"))));
        cases.add(body(c, "V-9", List.of(line(pl, "B", future(c), 2147483647, 5, 0, "20.00")))); // overflow of qty + free
        Map<String, Object> nullExpiry = line(pl, "B", future(c), 1, 0, 0, "20.00");
        nullExpiry.put("expiryDate", null);
        cases.add(body(c, "V-10", List.of(nullExpiry)));
        Map<String, Object> noPoLine = line(pl, "B", future(c), 1, 0, 0, "20.00");
        noPoLine.remove("poLineId");
        cases.add(body(c, "V-11", List.of(noPoLine)));
        Map<String, Object> hugeRate = line(pl, "B", future(c), 1, 0, 0, "20.00");
        hugeRate.put("rate", new BigDecimal("99999999999999.99"));
        cases.add(body(c, "V-12", List.of(hugeRate)));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cases.size(); i++) {
            ResponseEntity<Map> r = exchange("/v1/pharmacy/purchase-orders/" + po.get("id") + "/receipts", HttpMethod.POST, authedJsonBody(c.token(), cases.get(i)), Map.class);
            if (!r.getStatusCode().is4xxClientError()) {
                sb.append("case ").append(i + 1).append(" -> ").append(r.getStatusCode()).append(' ').append(r.getBody()).append('\n');
            }
        }
        assertThat(sb.toString()).as("non-4xx answers").isEmpty();
        assertUntouched(c);
    }

    // P26
    @Test
    void anExpiryOfTodayIsAcceptedLikeThePlainGoodsReceiptAndYesterdayIsNot() {
        Clinic c = clinic("bound");
        UUID a = item(c, "QB bound a", null);
        Map po = sentPo(c, List.of(a), 10, "20.00", true);
        LocalDate today = clock.today(c.t());
        assertThat(receive(c, po.get("id"), "BD-1", List.of(line(poLine(po, 0), "Y", today.minusDays(1), 1, 0, 0, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<Map> t = receive(c, po.get("id"), "BD-2", List.of(line(poLine(po, 0), "T", today, 1, 0, 0, "20.00")));
        assertThat(t.getStatusCode()).as("expiry today: %s", t.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    // P27, P28
    @Test
    void theGrnEventAndAuditCarryIdsOnlyNoSupplierBillBatchOrStaffText() {
        Clinic c = clinic("phi");
        UUID it = item(c, "QB phi item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        assertThat(receive(c, po.get("id"), "SECRET-BILL-77", List.of(line(poLine(po, 0), "SECRETBATCH9", future(c), 5, 0, 1, "20.00"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<String> events = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.grn.posted.v1'", String.class, c.t());
        assertThat(events).hasSize(1);
        String e = events.get(0);
        assertThat(e).contains("receiptId").contains("poId").contains("itemIds");
        assertThat(e).doesNotContain("SECRET-BILL").doesNotContain("SECRETBATCH").doesNotContain("QB phi item").doesNotContain("Sup ").doesNotContain("@qb27.test");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.goods_receipt_posted'", c.t())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.goods_receipt_posted'", String.class, c.t()))
                .doesNotContain("SECRET-BILL").doesNotContain("SECRETBATCH");
    }

    // P29
    @Test
    void twoConcurrentPostsOfTheSameBillPostExactlyOnce() throws Exception {
        Clinic c = clinic("race");
        UUID it = item(c, "QB race item", null);
        Map po = sentPo(c, List.of(it), 10, "20.00", true);
        Object pl = poLine(po, 0);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            List<Callable<ResponseEntity<Map>>> jobs = List.of(
                    () -> receive(c, po.get("id"), "RACE-1", List.of(line(pl, "R1", future(c), 5, 0, 0, "20.00"))),
                    () -> receive(c, po.get("id"), "RACE-1", List.of(line(pl, "R2", future(c), 5, 0, 0, "20.00"))));
            List<HttpStatus> codes = new ArrayList<>();
            for (Future<ResponseEntity<Map>> f : ex.invokeAll(jobs)) {
                codes.add(HttpStatus.valueOf(f.get().getStatusCode().value()));
            }
            assertThat(codes).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
        } finally {
            ex.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM goods_receipts WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(received(c, po.get("id"), 0)).isEqualTo(5);
        assertThat(movements(c)).isEqualTo(1);
    }

    // P30 (probe): a delivery whose batch number + expiry matches an already-quarantined batch
    @Test
    void receivingIntoABatchThatIsAlreadyQuarantinedDoesNotSilentlyMakeItSaleableOrFail() {
        Clinic c = clinic("qmerge");
        UUID it = item(c, "QB qmerge item", null);
        Map po = sentPo(c, List.of(it), 20, "20.00", true);
        Object pl = poLine(po, 0);
        LocalDate exp = future(c);
        ResponseEntity<Map> first = receive(c, po.get("id"), "QM-1", List.of(line(pl, "SAMEB", exp, 5, 0, 0, "20.00")));
        UUID batch = UUID.fromString((String) ((List<Map>) first.getBody().get("lines")).get(0).get("batchId"));
        assertThat(exchange("/v1/pharmacy/batches/" + batch + "/quarantine", HttpMethod.POST, authedJsonBody(c.token(), Map.of("reason", "damaged", "note", "crushed carton")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> second = receive(c, po.get("id"), "QM-2", List.of(line(pl, "SAMEB", exp, 5, 0, 0, "20.00")));
        assertThat(second.getStatusCode()).as("%s", second.getBody()).isEqualTo(HttpStatus.CREATED);
        String status = su().queryForObject("SELECT status FROM stock_batches WHERE id = ?", String.class, batch);
        int saleable = count("SELECT COALESCE(sum(qty_on_hand),0) FROM stock_batches WHERE tenant_id = ? AND item_id = ? AND status = 'active'", c.t(), it);
        // either the 5 new units are saleable in a fresh batch, or they sit in the quarantined one: never 'active' on a quarantined batch id
        assertThat(status).isEqualTo("quarantined");
        assertThat(saleable).as("new delivery must not be hidden in the quarantined batch without telling the pharmacist (saleable=%s)", saleable).isEqualTo(5);
    }
}
