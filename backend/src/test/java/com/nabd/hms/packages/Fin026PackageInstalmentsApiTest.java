package com.nabd.hms.packages;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-026 end to end: 15,000 on 4 instalments, agreement before collection, the sub-state, ordering, liability, isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin026PackageInstalmentsApiTest extends ApiTestBase {

    private static final AtomicInteger PHONES = new AtomicInteger((int) (System.nanoTime() % 4_000_000));

    private record Env(SeededTenant tenant, String token) {
    }

    private String phone() {
        return "+91975" + String.format("%07d", 1_000_000 + PHONES.getAndIncrement());
    }

    private Env env() {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        return new Env(t, loginAndGetAccessToken(seedStaff(t, role, "f26" + UUID.randomUUID() + "@a.com", phone(), false)));
    }

    private String packageId(Env e) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("name", "Smile 4", "packageType", "session", "speciality", "Dental",
                "description", "d", "price", 15000.00, "taxInclusive", false, "validityDays", 180, "validityStarts", "purchase_date",
                "graceDays", 7));
        body.put("items", List.of(Map.of("itemType", "service_session", "name", "Session", "quantity", 4, "unitListPrice", 3750.00,
                "taxRatePercent", 0.0)));
        ResponseEntity<Map> p = exchange("/v1/packages", HttpMethod.POST, authedJsonBody(e.token(), body), Map.class);
        assertThat(p.getStatusCode()).as(String.valueOf(p.getBody())).isEqualTo(HttpStatus.CREATED);
        String id = (String) p.getBody().get("id");
        assertThat(exchange("/v1/packages/" + id + "/activate", HttpMethod.POST, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return id;
    }

    private ResponseEntity<Map> sell(Env e, String packageId, Map<String, Object> extra) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "name", "Plan Patient " + UUID.randomUUID().toString().substring(0, 8), "phone", phone(), "dob", "19" + (60 + PHONES.get() % 39) + "-0" + (1 + PHONES.get() % 9) + "-1" + (PHONES.getAndIncrement() % 9), "gender", "female")), Map.class).getBody().get("id");
        Map<String, Object> body = new java.util.HashMap<>(Map.of("patientId", patient, "packageId", packageId));
        body.putAll(extra);
        return exchange("/v1/packages/sell", HttpMethod.POST, authedJsonBody(e.token(), body), Map.class);
    }

    private ResponseEntity<Map> pay(Env e, Object instance, int seq) {
        return exchange("/v1/packages/instances/" + instance + "/plan/instalments/" + seq + "/pay", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("method", "upi")), Map.class);
    }

    private ResponseEntity<Map> book(Env e, Map instance) {
        String item = (String) ((List<Map>) instance.get("items")).get(0).get("id");
        return exchange("/v1/packages/instances/items/" + item + "/book", HttpMethod.POST, authed(e.token()), Map.class);
    }

    private static BigDecimal num(Object o) {
        return new BigDecimal(o.toString());
    }

    @Test
    void fifteenThousandOnFourInstalmentsFromSaleToCleared() {
        Env e = env();
        ResponseEntity<Map> sold = sell(e, packageId(e), Map.of("paymentPlan", "instalments", "instalments", 4));
        assertThat(sold.getStatusCode()).as(String.valueOf(sold.getBody())).isEqualTo(HttpStatus.CREATED);
        Map instance = sold.getBody();
        String id = (String) instance.get("id");
        Map plan = (Map) instance.get("paymentPlan");
        List<Map> schedule = (List<Map>) plan.get("schedule");
        assertThat(plan.get("status")).isEqualTo("pending_agreement");
        assertThat(plan.get("subState")).isEqualTo("payment_pending");
        assertThat(schedule).hasSize(4);
        assertThat(schedule).allSatisfy(i -> assertThat(num(i.get("amount"))).isEqualByComparingTo("3750"));
        assertThat(java.time.LocalDate.parse((String) schedule.get(3).get("dueOn")))
                .isEqualTo(java.time.LocalDate.parse((String) schedule.get(0).get("dueOn")).plusDays(90));

        // nothing is collected, and nothing is bookable, before agreement and the first instalment
        assertThat(pay(e, id, 1).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(book(e, instance).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        Map agree = Map.of("channel", "whatsapp", "evidenceRef", "msg-1");
        ResponseEntity<Map> agreed = exchange("/v1/packages/instances/" + id + "/plan/agree", HttpMethod.POST, authedJsonBody(e.token(), agree), Map.class);
        assertThat(agreed.getStatusCode()).as(String.valueOf(agreed.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(agreed.getBody().get("agreedAt")).isNotNull();
        assertThat(exchange("/v1/packages/instances/" + id + "/plan/agree", HttpMethod.POST, authedJsonBody(e.token(), agree), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(pay(e, id, 2).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // in order
        Map afterFirst = (Map) pay(e, id, 1).getBody();
        assertThat(afterFirst.get("status")).isEqualTo("active");
        assertThat(afterFirst.get("subState")).isEqualTo("payment_pending");
        assertThat(book(e, instance).getStatusCode()).isEqualTo(HttpStatus.OK); // sessions bookable once the first is in
        assertThat(pay(e, id, 1).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        Map liability = exchange("/v1/packages/liability", HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat(num(liability.get("instalmentsPaid"))).isEqualByComparingTo("3750");
        assertThat(num(liability.get("instalmentsUnpaid"))).isEqualByComparingTo("11250");

        pay(e, id, 2);
        pay(e, id, 3);
        Map done = (Map) pay(e, id, 4).getBody();
        assertThat(done.get("status")).isEqualTo("completed");
        assertThat(done.get("subState")).isNull();
        Map detail = exchange("/v1/packages/instances/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat(((Map) detail.get("paymentPlan")).get("subState")).isNull();
        Map after = exchange("/v1/packages/liability", HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat(num(after.get("instalmentsUnpaid"))).isEqualByComparingTo("0");
        // the invoice carries the four payments
        Map invoice = exchange("/v1/billing/invoices/" + instance.get("invoiceId"), HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat(invoice.get("status")).isEqualTo("paid");
    }

    @Test
    void badPlansAndFullPaymentRules() {
        Env e = env();
        String pkg = packageId(e);
        assertThat(sell(e, pkg, Map.of("paymentPlan", "instalments", "instalments", 5)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sell(e, pkg, Map.of("paymentPlan", "instalments")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sell(e, pkg, Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // full needs a method
        ResponseEntity<Map> full = sell(e, pkg, Map.of("paymentMethod", "cash"));
        assertThat(full.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(full.getBody().get("paymentPlan")).isNull();
        assertThat(book(e, full.getBody()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anotherClinicCannotAgreeOrCollect() {
        Env a = env();
        Env b = env();
        String id = (String) sell(a, packageId(a), Map.of("paymentPlan", "instalments", "instalments", 2)).getBody().get("id");
        assertThat(exchange("/v1/packages/instances/" + id + "/plan/agree", HttpMethod.POST,
                authedJsonBody(b.token(), Map.of("channel", "desk")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pay(b, id, 1).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
