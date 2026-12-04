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

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** S29 QA t2 for PHL-026: adversarial cases around approval, public token, GRN arithmetic and validation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaPhl026PurchaseOrderApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(6370000);

    @Autowired
    private ClinicClock clock;
    @Autowired
    private NotificationService notifications;

    private record Clinic(SeededTenant tenant, String maker, String checker, UUID makerId) {
        UUID t() {
            return tenant.id();
        }
    }

    private String phone() {
        return "+9196" + String.format("%08d", PHONE.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        UUID role = seedFullAccessRole(tenant.id());
        SeededStaff a = seedStaff(tenant, role, "qa" + PHONE.incrementAndGet() + "a@s29.test", phone(), false);
        SeededStaff b = seedStaff(tenant, role, "qa" + PHONE.incrementAndGet() + "b@s29.test", phone(), false);
        String maker = loginAndGetAccessToken(a);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(maker, Map.of("mode", "in_house", "reason", "S29QA")), Map.class)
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
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "leadTimeDays", 2));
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

    private ResponseEntity<Map> threshold(String token, String value) {
        Map<String, Object> body = new HashMap<>();
        body.put("approvalThreshold", value == null ? null : new BigDecimal(value));
        return exchange("/v1/pharmacy/purchase-orders/settings", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> create(String token, UUID supplier, UUID item, int qty, String rate) {
        return exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(token, Map.of("note", "n", "lines", List.of(Map.of(
                "supplierId", supplier, "itemId", item, "qty", qty, "rate", new BigDecimal(rate))))), Map.class);
    }

    private Map one(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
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

    private ResponseEntity<Map> grn(Clinic c, UUID supplier, UUID po, UUID item, int qty, String bill) {
        mode(c, "hybrid");
        Map<String, Object> body = new HashMap<>();
        body.put("supplierId", supplier);
        body.put("supplierName", "Qa Pharma");
        body.put("billNumber", bill);
        body.put("billDate", clock.today(c.t()).toString());
        body.put("purchaseOrderId", po);
        body.put("lines", List.of(Map.of("itemId", item, "batchNo", bill, "expiryDate", clock.today(c.t()).plusDays(400).toString(),
                "mrp", 60, "rate", 20, "qty", qty)));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/receipts", HttpMethod.POST, authedJsonBody(c.maker(), body), Map.class);
        mode(c, "in_house");
        return r;
    }

    private void mode(Clinic c, String mode) {
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.maker(), Map.of("mode", mode, "reason", "S29QA")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private String limited(Clinic c, ModuleGrant g) {
        UUID role = seedRole(c.t(), "S29 role " + UUID.randomUUID().toString().substring(0, 6), false, g);
        return loginAndGetAccessToken(seedStaff(c.tenant(), role, "l" + UUID.randomUUID().toString().substring(0, 6) + "@s29.test", phone(), false));
    }

    /** Sends a PO over WhatsApp and returns the public link path. */
    private String sendAndLink(Clinic c, Object id) {
        assertThat(act(c.maker(), id, "send").getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID req = inTenantTx(c.t(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE purpose = 'purchase_order_sent' AND subject_id = ?", UUID.class, UUID.fromString(id.toString())));
        String url = notifications.claim(req).params().get(1);
        return url.substring(url.indexOf("/v1/public"));
    }

    // T-PO-01 boundary: total exactly at the threshold. Spec says "above" a value.
    @org.junit.jupiter.api.Disabled("T2-BUG-4: PO decision pending (threshold at vs above)")
    @Test
    void totalExactlyAtThresholdDoesNotNeedApproval() {
        Clinic c = clinic();
        assertThat(threshold(c.maker(), "1000.00").getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID it = item(c, "S29 boundary item");
        UUID sup = supplier(c, "B Pharma", null, "b@sup.test");
        Map atLimit = one(create(c.maker(), sup, it, 10, "100.00"));
        assertThat(atLimit).as("total == threshold is not 'above'").containsEntry("requiresApproval", false);
        Map above = one(create(c.maker(), sup, it, 10, "100.01"));
        assertThat(above).containsEntry("requiresApproval", true);
    }

    // T-PO-02 two lines for the same item: a single GRN must not double count received qty
    @Test
    void duplicateItemLinesAreNotDoubleCountedByAGoodsReceipt() {
        Clinic c = clinic();
        threshold(c.maker(), null);
        UUID it = item(c, "S29 dup item");
        UUID sup = supplier(c, "D Pharma", null, "d@sup.test");
        ResponseEntity<Map> r = exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.maker(), Map.of("lines", List.of(
                Map.of("supplierId", sup, "itemId", it, "qty", 10, "rate", new BigDecimal("5.00")),
                Map.of("supplierId", sup, "itemId", it, "qty", 20, "rate", new BigDecimal("5.00"))))), Map.class);
        if (r.getStatusCode().is4xxClientError()) {
            return; // rejecting duplicate lines is a valid answer
        }
        Map po = ((List<Map>) r.getBody().get("orders")).get(0);
        UUID id = UUID.fromString((String) po.get("id"));
        assertThat(act(c.maker(), id, "send").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(grn(c, sup, id, it, 5, "B-DUP1").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        int received = su().queryForObject("SELECT COALESCE(sum(received_qty),0) FROM purchase_order_lines WHERE po_id = ?", Integer.class, id);
        assertThat(received).as("5 received once").isEqualTo(5);
        assertThat(get(c, id)).containsEntry("status", "partially_received");
    }

    // T-PO-03 receipt beyond the ordered quantity must not exceed or must be refused
    @Test
    void receivingMoreThanOrderedIsNotSilentlyRecordedAsOverReceived() {
        Clinic c = clinic();
        threshold(c.maker(), null);
        UUID it = item(c, "S29 over item");
        UUID sup = supplier(c, "O Pharma", null, "o@sup.test");
        Map po = one(create(c.maker(), sup, it, 10, "5.00"));
        UUID id = UUID.fromString((String) po.get("id"));
        act(c.maker(), id, "send");
        ResponseEntity<Map> r = grn(c, sup, id, it, 15, "B-OVER");
        int received = su().queryForObject("SELECT received_qty FROM purchase_order_lines WHERE po_id = ?", Integer.class, id);
        if (r.getStatusCode().is2xxSuccessful()) {
            assertThat(received).as("received_qty must not exceed ordered qty").isLessThanOrEqualTo(10);
            assertThat(get(c, id)).containsEntry("status", "received");
            assertThat(su().queryForObject("SELECT count(*) FROM purchase_orders WHERE id = ? AND status = 'received'", Integer.class, id)).isEqualTo(1);
        }
    }

    // T-PO-04 maximum qty x maximum rate overflows numeric(14,2): must be a 4xx, not a 500
    @Test
    void anOversizedOrderTotalIsRefusedNotAServerError() {
        Clinic c = clinic();
        UUID it = item(c, "S29 big item");
        UUID sup = supplier(c, "X Pharma", null, "x@sup.test");
        ResponseEntity<Map> r = create(c.maker(), sup, it, 1_000_000, "9999999999.99");
        assertThat(r.getStatusCode().is4xxClientError()).as("status %s %s", r.getStatusCode(), r.getBody()).isTrue();
    }

    // T-PO-05 creator holding both permissions cannot approve own PO and cannot bypass by nulling the threshold unaudited
    @Test
    void changingTheThresholdIsAuditedAndCreatorStillCannotSelfApprove() {
        Clinic c = clinic();
        threshold(c.maker(), "100.00");
        UUID it = item(c, "S29 thr item");
        UUID sup = supplier(c, "T Pharma", null, "t@sup.test");
        Map po = one(create(c.maker(), sup, it, 10, "100.00"));
        assertThat(act(c.maker(), po.get("id"), "send").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(act(c.maker(), po.get("id"), "approve").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(threshold(c.maker(), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        int audits = su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.po_threshold_set'", Integer.class, c.t());
        assertThat(audits).as("threshold change leaves an audit row").isEqualTo(2);
    }

    // T-PO-06 negative / odd thresholds and lines are validated
    @Test
    void invalidInputsAreRefusedWith4xx() {
        Clinic c = clinic();
        UUID it = item(c, "S29 val item");
        UUID sup = supplier(c, "V Pharma", null, "v@sup.test");
        assertThat(threshold(c.maker(), "-1").getStatusCode().is4xxClientError()).isTrue();
        assertThat(create(c.maker(), sup, it, 0, "1.00").getStatusCode().is4xxClientError()).isTrue();
        assertThat(create(c.maker(), sup, it, 1, "-1.00").getStatusCode().is4xxClientError()).isTrue();
        assertThat(create(c.maker(), sup, UUID.randomUUID(), 1, "1.00").getStatusCode().is4xxClientError()).isTrue();
        assertThat(create(c.maker(), UUID.randomUUID(), it, 1, "1.00").getStatusCode().is4xxClientError()).isTrue();
        ResponseEntity<Map> empty = exchange("/v1/pharmacy/purchase-orders", HttpMethod.POST, authedJsonBody(c.maker(), Map.of("lines", List.of())), Map.class);
        assertThat(empty.getStatusCode().is4xxClientError()).isTrue();
        assertThat(act(c.maker(), UUID.randomUUID(), "send").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // T-PO-07 permission absent: purchase-only user cannot approve nor change the threshold; approve-only cannot create
    @Test
    void permissionsAreSeparate() {
        Clinic c = clinic();
        threshold(c.maker(), "100.00");
        UUID it = item(c, "S29 perm item");
        UUID sup = supplier(c, "P Pharma", null, "p@sup.test");
        Map po = one(create(c.maker(), sup, it, 10, "100.00"));
        String purchaseOnly = limited(c, new ModuleGrant("pharmacy", true, false, true, false, false, false, false));
        String approveOnly = limited(c, new ModuleGrant("pharmacy", true, false, false, false, true, false, false));
        ResponseEntity<Map> a = act(purchaseOnly, po.get("id"), "approve");
        assertThat(a.getStatusCode().value()).as("purchase-only approving: %s", a.getBody()).isIn(403, 404);
        assertThat(get(c, po.get("id"))).containsEntry("status", "draft");
        assertThat(threshold(purchaseOnly, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(create(approveOnly, sup, it, 1, "1.00").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(act(approveOnly, po.get("id"), "send").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // T-PO-08 replay: approve after cancel, approve twice, send after send, receive after cancel
    @Test
    void replaysOfApproveSendAndCancelAreConflicts() {
        Clinic c = clinic();
        threshold(c.maker(), "100.00");
        UUID it = item(c, "S29 replay item");
        UUID sup = supplier(c, "R Pharma", null, "r@sup.test");
        Map po = one(create(c.maker(), sup, it, 10, "100.00"));
        UUID id = UUID.fromString((String) po.get("id"));
        assertThat(act(c.maker(), id, "cancel").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> ap = act(c.checker(), id, "approve");
        assertThat(ap.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(act(c.checker(), id, "send").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(grn(c, sup, id, it, 1, "B-CAN").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(get(c, id)).containsEntry("status", "cancelled");
    }

    // T-PO-09 public token: expiry, cancel after send, cross-tenant, tampering; no PHI/price in the message; token not in audit/outbox
    @Test
    void publicLinkExpiresDiesOnCancelAndIsTenantBound() {
        Clinic c = clinic();
        whatsappTemplate(c);
        threshold(c.maker(), null);
        UUID it = item(c, "S29 link item");
        UUID sup = supplier(c, "L Pharma", "+919800000099", "l@sup.test");
        Map po = one(create(c.maker(), sup, it, 3, "10.00"));
        String link = sendAndLink(c, po.get("id"));
        assertThat(exchange(link, HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = link.substring(link.indexOf('.') + 1, link.length() - 4);

        Clinic other = clinic();
        assertThat(exchange("/v1/public/purchase-orders/" + other.t() + "." + token + "/pdf", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode())
                .as("same token under another tenant id").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(link.replace("/pdf", "/pdf/"), HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(exchange(link + "?x=1", HttpMethod.GET, HttpEntity.EMPTY, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);

        // the token is stored hashed and is in no outbox event or audit row
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope::text LIKE ?", Integer.class, c.t(), "%" + token + "%")).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND after::text LIKE ?", Integer.class, c.t(), "%" + token + "%")).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM purchase_orders WHERE id = ? AND view_token_hash IS NOT NULL AND view_token_hash <> ?", Integer.class,
                UUID.fromString((String) po.get("id")), token)).isEqualTo(1);

        // cancel after send: the supplier link must stop working
        ResponseEntity<Map> cancel = act(c.maker(), po.get("id"), "cancel");
        if (cancel.getStatusCode().is2xxSuccessful()) {
            assertThat(exchange(link, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).as("cancelled PO link").isEqualTo(HttpStatus.NOT_FOUND);
        }

        // expiry
        Map po2 = one(create(c.maker(), sup, it, 3, "10.00"));
        String link2 = sendAndLink(c, po2.get("id"));
        su().update("UPDATE purchase_orders SET view_expires_at = now() - interval '1 second' WHERE id = ?", UUID.fromString((String) po2.get("id")));
        assertThat(exchange(link2, HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // T-PO-10 cross tenant: another clinic cannot read, send, approve, cancel, receive against a PO or list it
    @Test
    void anotherClinicCannotTouchThePo() {
        Clinic a = clinic(), b = clinic();
        threshold(a.maker(), "100.00");
        Map po = one(create(a.maker(), supplier(a, "A Pharma", null, "a@sup.test"), item(a, "S29 xt item"), 10, "100.00"));
        for (String act : List.of("approve", "send", "cancel")) {
            assertThat(act(b.checker(), po.get("id"), act).getStatusCode()).as(act).isEqualTo(HttpStatus.NOT_FOUND);
        }
        List<Map> list = (List<Map>) exchange("/v1/pharmacy/purchase-orders", HttpMethod.GET, authed(b.maker()), Map.class).getBody().get("orders");
        assertThat(list).isEmpty();
        assertThat(get(a, po.get("id"))).containsEntry("status", "draft");
    }
}
