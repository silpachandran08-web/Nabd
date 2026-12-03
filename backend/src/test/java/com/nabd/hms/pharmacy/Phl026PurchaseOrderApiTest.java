package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-026: purchase order numbering, maker-checker approval, send as a document link, goods-receipt tracking. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl026PurchaseOrderApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(6260000);

    @Autowired
    private ClinicClock clock;
    @Autowired
    private NotificationService notifications;

    private record Clinic(SeededTenant tenant, String maker, String checker, UUID makerId) {
        UUID t() {
            return tenant.id();
        }
    }

    private Clinic clinic(String tag) {
        SeededTenant tenant = seedTenant();
        UUID role = seedFullAccessRole(tenant.id());
        SeededStaff a = seedStaff(tenant, role, tag + "a@p26.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false);
        SeededStaff b = seedStaff(tenant, role, tag + "b@p26.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false);
        String maker = loginAndGetAccessToken(a);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(maker, Map.of("mode", "in_house", "reason", "PHL-026")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, maker, loginAndGetAccessToken(b), a.id());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID item(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.maker(), Map.of(
                "name", name, "isRx", false, "price", 50.00, "taxRatePercent", 12.00)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        su().update("UPDATE pharmacy_item_profiles SET reorder_level = 100 WHERE item_id = ?", id);
        su().update("UPDATE charge_catalogue SET stock_qty = 0 WHERE id = ?", id);
        return id;
    }

    private UUID supplier(Clinic c, String name, String phone, String email) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("name", name, "leadTimeDays", 2));
        if (phone != null) body.put("phone", phone);
        if (email != null) body.put("email", email);
        ResponseEntity<Map> r = exchange("/v1/pharmacy/suppliers", HttpMethod.POST, authedJsonBody(c.maker(), body), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private void whatsappTemplate(Clinic c) {
        inTenantTx(c.t(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'purchase_order_sent', ?, 'en', 'UTILITY', 'Purchase order', 'Purchase order {{1}} is ready: {{2}}', 2, 'approved')
                """, c.t(), "m_" + UUID.randomUUID().toString().replace("-", "")));
    }

    private void threshold(Clinic c, String value) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("approvalThreshold", value == null ? null : new java.math.BigDecimal(value));
        assertThat(exchange("/v1/pharmacy/purchase-orders/settings", HttpMethod.PUT, authedJsonBody(c.maker(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> create(Clinic c, UUID supplier, UUID item, int qty, String rate) {
        return exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.maker(), Map.of("note", "urgent", "lines", List.of(Map.of(
                "supplierId", supplier, "itemId", item, "qty", qty, "rate", new java.math.BigDecimal(rate))))), Map.class);
    }

    private Map one(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((List<Map>) r.getBody().get("orders")).get(0);
    }

    private ResponseEntity<Map> act(String token, Object id, String action) {
        return exchange("/v1/pharmacy/purchase-orders/" + id + "/" + action, HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class);
    }

    private String type(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    private Map get(Clinic c, Object id) {
        return exchange("/v1/pharmacy/purchase-orders/" + id, HttpMethod.GET, authed(c.maker()), Map.class).getBody();
    }

    private int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    @Test
    void financialYearFollowsTheClinicRegion() {
        assertThat(PurchaseService.finYear(LocalDate.of(2027, 3, 31), "IN")).isEqualTo("26-27");
        assertThat(PurchaseService.finYear(LocalDate.of(2027, 4, 1), "IN")).isEqualTo("27-28");
        assertThat(PurchaseService.finYear(LocalDate.of(2027, 3, 31), "SA")).isEqualTo("2027");
        assertThat(PurchaseService.lineAmount(new java.math.BigDecimal("0.105"), 3)).isEqualByComparingTo("0.32"); // half-up, exact decimals
    }

    @Test
    void numbersAreSequentialPerYearAndTwoConcurrentCreatesNeverShareOne() throws Exception {
        Clinic c = clinic("num");
        UUID sup = supplier(c, "Num Pharma", null, "num@sup.test");
        UUID it = item(c, "P26 num item");
        String fy = PurchaseService.finYear(clock.today(c.t()), clock.region(c.t()));
        assertThat(one(create(c, sup, it, 1, "10.00")).get("poNumber")).isEqualTo("PO/" + fy + "/00001");

        int n = 6;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Callable<ResponseEntity<Map>> call = () -> {
                go.await();
                return create(c, sup, it, 1, "10.00");
            };
            fs.add(pool.submit(call));
        }
        go.countDown();
        Set<Object> numbers = new HashSet<>();
        for (var f : fs) {
            numbers.add(one(f.get()).get("poNumber"));
        }
        pool.shutdown();
        assertThat(numbers).hasSize(n);
        assertThat(count("SELECT count(DISTINCT po_number) FROM purchase_orders WHERE tenant_id = ?", c.t())).isEqualTo(n + 1);
        assertThat(count("SELECT last_seq FROM purchase_order_counters WHERE tenant_id = ?", c.t())).isEqualTo(n + 1);

        Clinic other = clinic("num2"); // another clinic starts at 1
        assertThat(one(create(other, supplier(other, "Other Pharma", null, "o@sup.test"), item(other, "P26 other item"), 1, "10.00")).get("poNumber"))
                .isEqualTo("PO/" + fy + "/00001");
    }

    @Test
    void aboveThresholdNeedsASecondPersonThenSendsAWhatsAppLinkOnlyAndSupplierOpensThePdf() {
        Clinic c = clinic("apr");
        whatsappTemplate(c);
        threshold(c, "1000.00");
        UUID sup = supplier(c, "Apr Pharma", "+919800000026", "apr@sup.test");
        UUID it = item(c, "P26 secret-name item");
        Map po = one(create(c, sup, it, 5, "300.00"));
        UUID id = UUID.fromString((String) po.get("id"));
        assertThat(new java.math.BigDecimal(po.get("totalAmount").toString())).isEqualByComparingTo("1500.00");
        assertThat(po).containsEntry("requiresApproval", true).containsEntry("status", "draft");

        ResponseEntity<Map> early = act(c.maker(), id, "send");
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(early)).endsWith("/approval-required");
        ResponseEntity<Map> self = act(c.maker(), id, "approve");
        assertThat(self.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(type(self)).endsWith("/maker-checker");
        ResponseEntity<Map> ok = act(c.checker(), id, "approve");
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("status", "approved").doesNotContainEntry("approvedBy", c.makerId().toString());
        assertThat(act(c.checker(), id, "approve").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<Map> sent = act(c.maker(), id, "send");
        assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sent.getBody()).containsEntry("status", "sent").containsEntry("sentChannel", "whatsapp");
        assertThat(act(c.maker(), id, "send").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        UUID req = inTenantTx(c.t(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE purpose = 'purchase_order_sent' AND subject_id = ?", UUID.class, id));
        List<String> params = notifications.claim(req).params();
        assertThat(params).hasSize(2);
        assertThat(params.get(0)).isEqualTo(po.get("poNumber"));
        assertThat(params.get(1)).contains("/v1/public/purchase-orders/" + c.t() + ".").endsWith("/pdf");
        assertThat(String.join("|", params)).doesNotContain("secret-name").doesNotContain("1500");

        String link = params.get(1).substring(params.get(1).indexOf("/v1/public"));
        ResponseEntity<byte[]> pdf = exchange(link, HttpMethod.GET, HttpEntity.EMPTY, byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(pdf.getBody(), 0, 4, java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("%PDF");
        assertThat(new String(pdf.getBody(), java.nio.charset.StandardCharsets.ISO_8859_1)).contains(String.valueOf(po.get("poNumber")));
        String token = link.substring(link.indexOf('.') + 1, link.length() - 4);
        assertThat(exchange("/v1/public/purchase-orders/" + c.t() + ".bad" + token + "/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/public/purchase-orders/" + UUID.randomUUID() + "." + token + "/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/public/purchase-orders/garbage/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(count("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'pharmacy.purchase_order.sent.v1' AND envelope->'data'->>'purchaseOrderId' = ?", c.t(), id.toString())).isEqualTo(1);
        for (String a : List.of("drafted", "approved", "sent")) {
            assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ? AND entity_id = ?", c.t(), "pharmacy.purchase_order_" + a, id)).isEqualTo(1);
        }
    }

    @Test
    void belowThresholdSendsFromDraftAndEmailIsTheFallbackAndNoContactIsRefused() {
        Clinic c = clinic("low");
        threshold(c, "1000.00");
        UUID it = item(c, "P26 low item");
        Map po = one(create(c, supplier(c, "Mail Pharma", null, "mail@sup.test"), it, 2, "100.00"));
        assertThat(po).containsEntry("requiresApproval", false);
        assertThat(act(c.maker(), po.get("id"), "send").getBody()).containsEntry("status", "sent").containsEntry("sentChannel", "email");

        Map none = one(create(c, supplier(c, "Silent Pharma", null, null), it, 2, "100.00"));
        ResponseEntity<Map> r = act(c.maker(), none.get("id"), "send");
        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(type(r)).endsWith("/supplier-no-contact");
        assertThat(get(c, none.get("id"))).containsEntry("status", "draft");

        threshold(c, null); // no threshold: nothing needs approval
        Map big = one(create(c, supplier(c, "Big Pharma", null, "big@sup.test"), it, 1000, "999.99"));
        assertThat(big).containsEntry("requiresApproval", false);
    }

    @Test
    void receiptsMoveStatusAndReduceOnOrderAndCancelIsRefusedOnceReceived() {
        Clinic c = clinic("grn");
        threshold(c, null);
        UUID sup = supplier(c, "Grn Pharma", null, "grn@sup.test");
        UUID it = item(c, "P26 grn item");
        Map po = one(create(c, sup, it, 10, "20.00"));
        UUID id = UUID.fromString((String) po.get("id"));

        assertThat(onOrder(c, it)).isEqualTo(10); // a draft already counts, so nobody reorders it twice
        assertThat(grn(c, sup, id, it, 3, "B-DRAFT").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(act(c.maker(), id, "send").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(onOrder(c, it)).isEqualTo(10);

        assertThat(grn(c, UUID.randomUUID(), id, it, 3, "B-WRONG-SUP").getStatusCode().value()).isEqualTo(422);
        assertThat(grn(c, sup, id, it, 4, "B-1").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(get(c, id)).containsEntry("status", "partially_received");
        assertThat(onOrder(c, it)).isEqualTo(6);
        assertThat(act(c.maker(), id, "cancel").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(grn(c, sup, id, it, 6, "B-2").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map done = get(c, id);
        assertThat(done).containsEntry("status", "received");
        assertThat(((Map) ((List) done.get("lines")).get(0)).get("receivedQty")).isEqualTo(10);
        assertThat(onOrder(c, it)).isEqualTo(0);
        ResponseEntity<Map> cancel = act(c.maker(), id, "cancel");
        assertThat(cancel.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(cancel)).endsWith("/po-already-received");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('pharmacy.purchase_order_partially_received', 'pharmacy.purchase_order_received') AND entity_id = ?", c.t(), id)).isEqualTo(2);
    }

    @Test
    void cancelledDraftDropsOutOfOnOrderAndOtherClinicsAndLimitedRolesAreKeptOut() {
        Clinic c = clinic("can");
        threshold(c, null);
        UUID it = item(c, "P26 can item");
        Map po = one(create(c, supplier(c, "Can Pharma", null, "can@sup.test"), it, 7, "5.00"));
        assertThat(onOrder(c, it)).isEqualTo(7);
        assertThat(act(c.maker(), po.get("id"), "cancel").getBody()).containsEntry("status", "cancelled");
        assertThat(onOrder(c, it)).isEqualTo(0);
        assertThat(act(c.maker(), po.get("id"), "cancel").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(act(c.maker(), po.get("id"), "send").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        List<Map> list = (List<Map>) exchange("/v1/pharmacy/purchase-orders?status=cancelled", HttpMethod.GET, authed(c.maker()), Map.class).getBody().get("orders");
        assertThat(list).extracting(m -> m.get("id")).containsExactly(po.get("id"));

        Clinic other = clinic("can2");
        assertThat(exchange("/v1/pharmacy/purchase-orders/" + po.get("id"), HttpMethod.GET, authed(other.maker()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(act(other.checker(), po.get("id"), "approve").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        UUID viewRole = seedRole(c.t(), "P26 view " + UUID.randomUUID().toString().substring(0, 5), false, new ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "v" + UUID.randomUUID().toString().substring(0, 5) + "@p26.test", "+9196" + String.format("%08d", PHONE.incrementAndGet()), false));
        assertThat(exchange("/v1/pharmacy/purchase-orders", HttpMethod.GET, authed(viewer), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(act(viewer, po.get("id"), "approve").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    private int onOrder(Clinic c, UUID item) {
        List<Map> groups = (List<Map>) exchange("/v1/pharmacy/reorder-suggestions", HttpMethod.GET, authed(c.maker()), Map.class).getBody().get("groups");
        return groups.stream().flatMap(g -> ((List<Map>) g.get("lines")).stream()).filter(l -> item.toString().equals(l.get("itemId")))
                .map(l -> (Integer) l.get("onOrder")).findFirst().orElse(0);
    }

    private ResponseEntity<Map> grn(Clinic c, UUID supplier, UUID po, UUID item, int qty, String bill) {
        mode(c, "hybrid"); // the supplier-bill receipt (PHL-007) posts stock in hybrid mode only
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("supplierId", supplier);
        body.put("supplierName", "Grn Pharma");
        body.put("billNumber", bill);
        body.put("billDate", clock.today(c.t()).toString());
        body.put("purchaseOrderId", po);
        body.put("lines", List.of(Map.of("itemId", item, "batchNo", bill, "expiryDate", clock.today(c.t()).plusDays(400).toString(),
                "mrp", 60, "rate", 20, "qty", qty)));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/receipts", HttpMethod.POST, authedJsonBody(c.maker(), body), Map.class);
        mode(c, "in_house"); // reorder suggestions are an in-house screen
        return r;
    }

    private void mode(Clinic c, String mode) {
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.maker(), Map.of("mode", mode, "reason", "PHL-026")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
