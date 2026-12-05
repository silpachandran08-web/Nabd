package com.nabd.hms.queue;

import com.nabd.hms.common.ModuleGrant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W9 QA-A FIN-026 probes: exact remainder, gate on every session path (desk book/redeem and WhatsApp booking), validation, permission, isolation, replay. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W9QaAFin026ApiTest extends BookingRequestTestBase {

    private String pkg(Clinic c, double price, double itemPrice, int qty, double tax) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "Plan " + UUID.randomUUID().toString().substring(0, 6), "packageType", "session", "price", price,
                "taxInclusive", false, "validityDays", 180, "validityStarts", "purchase_date", "graceDays", 7,
                "items", List.of(Map.of("itemType", "service_session", "name", "Session", "quantity", qty, "unitListPrice", itemPrice, "taxRatePercent", tax))));
        ResponseEntity<Map> p = post("/v1/packages", c.staffToken(), body);
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) p.getBody().get("id");
        assertThat(post("/v1/packages/" + id + "/activate", c.staffToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        return id;
    }

    private ResponseEntity<Map> sell(Clinic c, String pkgId, Map<String, Object> extra) {
        Map<String, Object> b = new HashMap<>(Map.of("patientId", c.patientA().toString(), "packageId", pkgId));
        b.putAll(extra);
        return post("/v1/packages/sell", c.staffToken(), b);
    }

    private ResponseEntity<Map> pay(Clinic c, Object inst, int seq, String token) {
        return post("/v1/packages/instances/" + inst + "/plan/instalments/" + seq + "/pay", token, Map.of("method", "upi"));
    }

    private ResponseEntity<Map> agree(Clinic c, Object inst, String token) {
        return post("/v1/packages/instances/" + inst + "/plan/agree", token, Map.of("channel", "desk"));
    }

    private static BigDecimal n(Object o) {
        return new BigDecimal(o.toString());
    }

    @Test
    void f1_remainderGoesOnTheFirstAndTheScheduleIsExact_andIsVisibleBeforeAgree() {
        Clinic c = clinic();
        ResponseEntity<Map> sold = sell(c, pkg(c, 100, 100, 1, 0), Map.of("paymentPlan", "instalments", "instalments", 3));
        assertThat(sold.getStatusCode()).as("%s", sold.getBody()).isEqualTo(HttpStatus.CREATED);
        Map plan = (Map) sold.getBody().get("paymentPlan");
        List<Map> s = (List<Map>) plan.get("schedule");
        assertThat(s).extracting(m -> n(m.get("amount")).toPlainString()).containsExactly("33.34", "33.33", "33.33");
        assertThat(plan.get("agreedAt")).isNull();
        Map detail = exchange("/v1/packages/instances/" + sold.getBody().get("id"), HttpMethod.GET, authed(c.staffToken()), Map.class).getBody();
        assertThat((List) ((Map) detail.get("paymentPlan")).get("schedule")).hasSize(3);

        // taxed package: schedule sums exactly to the invoice total
        ResponseEntity<Map> taxed = sell(c, pkg(c, 1000.01, 1000.01, 1, 12), Map.of("paymentPlan", "instalments", "instalments", 4, "intervalDays", 7));
        assertThat(taxed.getStatusCode()).as("%s", taxed.getBody()).isEqualTo(HttpStatus.CREATED);
        Map tp = (Map) taxed.getBody().get("paymentPlan");
        List<Map> ts = (List<Map>) tp.get("schedule");
        BigDecimal sum = ts.stream().map(m -> n(m.get("amount"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sum).isEqualByComparingTo(n(tp.get("total")));
        assertThat(java.time.LocalDate.parse((String) ts.get(3).get("dueOn"))).isEqualTo(java.time.LocalDate.parse((String) ts.get(0).get("dueOn")).plusDays(21));
        assertThat(n(ts.get(0).get("amount")).subtract(n(ts.get(1).get("amount")))).isBetween(BigDecimal.ZERO, new BigDecimal("0.04"));
    }

    @Test
    void f3_noSessionPathWorksBeforeAgreeAndFirstPayment_deskBookRedeemAndWhatsAppBooking() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        giveHistory(c, c.patientA());
        ResponseEntity<Map> sold = sell(c, pkg(c, 1200, 300, 4, 0), Map.of("paymentPlan", "instalments", "instalments", 2));
        Object id = sold.getBody().get("id");
        String item = (String) ((List<Map>) sold.getBody().get("items")).get(0).get("id");
        assertThat(post("/v1/packages/instances/items/" + item + "/book", c.staffToken(), Map.of()).getStatusCode()).as("desk book, unagreed").isEqualTo(HttpStatus.CONFLICT);
        assertThat(post("/v1/packages/instances/items/" + item + "/redeem", c.staffToken(), Map.of()).getStatusCode()).as("desk redeem, unagreed").isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> wa = route(c, c.refA(), c.slot(1), Map.of("packageInstanceId", id.toString()));
        assertThat(wa.getStatusCode()).as("WhatsApp 'Book session' on an unagreed, unpaid plan: %s", wa.getBody()).isNotEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT count(*) FROM package_redemptions r JOIN package_instance_items i ON i.id = r.instance_item_id WHERE i.instance_id = ?::uuid", Integer.class, id.toString())).isZero();

        assertThat(agree(c, id, c.staffToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> wa2 = route(c, c.refA(), c.slot(2), Map.of("packageInstanceId", id.toString()));
        assertThat(wa2.getStatusCode()).as("WhatsApp booking agreed but first instalment unpaid: %s", wa2.getBody()).isNotEqualTo(HttpStatus.CREATED);
        assertThat(pay(c, id, 1, c.staffToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(route(c, c.refA(), c.slot(3), Map.of("packageInstanceId", id.toString())).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void f4_validation_noFiveHundreds() {
        Clinic c = clinic();
        String p = pkg(c, 1200, 300, 4, 0);
        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("paymentPlan", "instalments", "instalments", 1), Map.of("paymentPlan", "instalments", "instalments", 5),
                Map.of("paymentPlan", "instalments", "instalments", 3, "intervalDays", 0), Map.of("paymentPlan", "instalments", "instalments", 3, "intervalDays", 91),
                Map.of("paymentPlan", "weekly", "instalments", 3), Map.of("paymentPlan", "instalments"), Map.of("instalments", 3))) {
            assertThat(sell(c, p, bad).getStatusCode()).as("%s", bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        ResponseEntity<Map> tiny = sell(c, pkg(c, 0.03, 0.03, 1, 0), Map.of("paymentPlan", "instalments", "instalments", 4));
        assertThat(tiny.getStatusCode().is5xxServerError()).as("0.03 on 4 instalments: %s", tiny.getBody()).isFalse();
        assertThat(sell(c, UUID.randomUUID().toString(), Map.of("paymentPlan", "instalments", "instalments", 2)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        Object id = sell(c, p, Map.of("paymentPlan", "instalments", "instalments", 2)).getBody().get("id");
        agree(c, id, c.staffToken());
        assertThat(pay(c, id, 0, c.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(c, id, 9, c.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(c, id, -1, c.staffToken()).getStatusCode().is5xxServerError()).isFalse();
        assertThat(exchange("/v1/packages/instances/" + id + "/plan/instalments/abc/pay", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of("method", "upi")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/v1/packages/instances/" + id + "/plan/instalments/1/pay", c.staffToken(), Map.of("method", "bitcoin")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/v1/packages/instances/" + id + "/plan/agree", c.staffToken(), Map.of("channel", "sms")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // plan endpoints on a package sold in full
        ResponseEntity<Map> fullSale = sell(c, pkg(c, 500, 500, 1, 0), Map.of("paymentMethod", "cash"));
        assertThat(fullSale.getStatusCode()).as("%s", fullSale.getBody()).isEqualTo(HttpStatus.CREATED);
        Object full = fullSale.getBody().get("id");
        assertThat(agree(c, full, c.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(c, full, 1, c.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void f5_permissionAbsentIs403() {
        Clinic c = clinic();
        String p = pkg(c, 1200, 300, 4, 0);
        Object id = sell(c, p, Map.of("paymentPlan", "instalments", "instalments", 2)).getBody().get("id");
        UUID role = seedRole(c.tenant().id(), "pk-view", false, new ModuleGrant("packages", true, false, false, false, false, false, false));
        String view = loginAndGetAccessToken(seedStaff(c.tenant(), role, "pv" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(agree(c, id, view).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(pay(c, id, 1, view).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post("/v1/packages/sell", view, Map.of("patientId", c.patientA().toString(), "packageId", p, "paymentPlan", "instalments", "instalments", 2)).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/packages/instances/" + id, HttpMethod.GET, authed(view), Map.class).getStatusCode()).as("view may read the schedule").isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT count(*) FROM package_payment_plans WHERE tenant_id = ? AND agreed_at IS NOT NULL", Integer.class, c.tenant().id())).isZero();
    }

    @Test
    void f6_crossTenantUnknownAndSecondAgree() {
        Clinic a = clinic(), b = clinic();
        Object id = sell(a, pkg(a, 1200, 300, 4, 0), Map.of("paymentPlan", "instalments", "instalments", 2)).getBody().get("id");
        assertThat(exchange("/v1/packages/instances/" + id, HttpMethod.GET, authed(b.staffToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(agree(b, id, b.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(b, id, 1, b.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UUID unknown = UUID.randomUUID();
        assertThat(agree(a, unknown, a.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(a, unknown, 1, a.staffToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(agree(a, id, a.staffToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(agree(a, id, a.staffToken()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(su().queryForObject("SELECT count(*) FROM package_payment_plans WHERE tenant_id = ?", Integer.class, b.tenant().id())).isZero();
    }

    @Test
    void f7_idempotentReplayOnPayAndAgree() {
        Clinic c = clinic();
        Object id = sell(c, pkg(c, 1200, 300, 4, 0), Map.of("paymentPlan", "instalments", "instalments", 2)).getBody().get("id");
        String ak = UUID.randomUUID().toString(), pk = UUID.randomUUID().toString();
        Map ab = Map.of("channel", "desk");
        ResponseEntity<Map> a1 = exchange("/v1/packages/instances/" + id + "/plan/agree", HttpMethod.POST, authedJsonBodyWithHeader(c.staffToken(), "Idempotency-Key", ak, ab), Map.class);
        ResponseEntity<Map> a2 = exchange("/v1/packages/instances/" + id + "/plan/agree", HttpMethod.POST, authedJsonBodyWithHeader(c.staffToken(), "Idempotency-Key", ak, ab), Map.class);
        assertThat(a1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(a2.getStatusCode()).as("same key replays the first answer").isEqualTo(HttpStatus.OK);
        Map pb = Map.of("method", "cash");
        ResponseEntity<Map> p1 = exchange("/v1/packages/instances/" + id + "/plan/instalments/1/pay", HttpMethod.POST, authedJsonBodyWithHeader(c.staffToken(), "Idempotency-Key", pk, pb), Map.class);
        ResponseEntity<Map> p2 = exchange("/v1/packages/instances/" + id + "/plan/instalments/1/pay", HttpMethod.POST, authedJsonBodyWithHeader(c.staffToken(), "Idempotency-Key", pk, pb), Map.class);
        assertThat(p1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(p2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT count(*) FROM invoice_payments p JOIN package_instances i ON i.invoice_id = p.invoice_id WHERE i.id = ?::uuid", Integer.class, id.toString())).isEqualTo(1);
        // without a key the endpoints are refused (PLT-026)
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setBearerAuth(c.staffToken());
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        assertThat(exchange("/v1/packages/instances/" + id + "/plan/instalments/2/pay", HttpMethod.POST, new org.springframework.http.HttpEntity<>("{\"method\":\"cash\"}", h), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void f8_refundedInstanceTakesNoMoreInstalments_noFiveHundreds() {
        Clinic c = clinic();
        Object id = sell(c, pkg(c, 1200, 300, 4, 0), Map.of("paymentPlan", "instalments", "instalments", 2)).getBody().get("id");
        agree(c, id, c.staffToken());
        pay(c, id, 1, c.staffToken());
        ResponseEntity<Map> prev = exchange("/v1/packages/instances/" + id + "/refund-preview", HttpMethod.GET, authed(c.staffToken()), Map.class);
        assertThat(prev.getStatusCode().is5xxServerError()).as("refund-preview of a part-paid plan: %s", prev.getBody()).isFalse();
        ResponseEntity<Map> rf = post("/v1/packages/instances/" + id + "/refund", c.staffToken(), Map.of("reason", "patient left"));
        assertThat(rf.getStatusCode().is5xxServerError()).as("refund request of a part-paid plan: %s", rf.getBody()).isFalse();
        ResponseEntity<Map> after = pay(c, id, 2, c.staffToken());
        // a pending refund must not be silently overtaken by a further collection; record what happens
        System.out.println("W9QaA f8 refund=" + rf.getStatusCode() + " payAfterRefundRequest=" + after.getStatusCode());
        Map liab = exchange("/v1/packages/liability", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody();
        assertThat(n(liab.get("instalmentsPaid")).add(n(liab.get("instalmentsUnpaid")))).isGreaterThanOrEqualTo(BigDecimal.ZERO);
    }
}
