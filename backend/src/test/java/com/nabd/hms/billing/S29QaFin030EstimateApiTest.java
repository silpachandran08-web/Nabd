package com.nabd.hms.billing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA t1 for FIN-030: money exactness, validation bounds, permission absence, approval replay, cross-tenant, double offer across versions, checkout reuse. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaFin030EstimateApiTest extends ApiTestBase {

    private static final AtomicInteger PHONES = new AtomicInteger((int) (System.nanoTime() % 3_000_000) + 5_000_000);

    @Autowired JwtEncoder encoder;

    private record Env(SeededTenant tenant, SeededStaff owner, String token, String patientId, String hash) {
    }

    private String phone() {
        return "+91973" + String.format("%07d", PHONES.getAndIncrement() % 10_000_000);
    }

    private void charge(SeededTenant t, String code, String base, double tax) {
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?::numeric,?)",
                t.id(), code, "Cat " + code, "Procedure", base, tax));
    }

    private Env env() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@a.com", phone(), false);
        String token = loginAndGetAccessToken(owner);
        charge(t, "CONS", "400", 0);
        charge(t, "XRAY", "500", 10);
        charge(t, "ODD", "33.33", 18);
        String pid = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Qa Fin", "phone", phone(), "dob", "1991-02-03", "gender", "female")), Map.class).getBody().get("id");
        String hash = inTenantTx(t.id(), () -> jdbc.queryForObject(
                "SELECT encode(sha256(decode(phone_digits, 'escape')), 'hex') FROM patients WHERE id = ?::uuid", String.class, pid));
        inTenantTx(t.id(), () -> {
            jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'estimate_ready', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, your estimate {{2}} is ready: {{3}} Thank you.', 3, 'approved')
                    """, t.id(), "m_" + UUID.randomUUID().toString().replace("-", ""));
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?, ?::uuid, 'messaging', NULL)", t.id(), pid);
        });
        return new Env(t, owner, token, pid, hash);
    }

    private static List<Map<String, Object>> line(String code, int qty) {
        return List.of(Map.of("chargeCode", code, "quantity", qty));
    }

    private ResponseEntity<Map> create(Env e, Object body) {
        return exchange("/v1/billing/estimates", HttpMethod.POST, authedJsonBody(e.token(), body), Map.class);
    }

    private ResponseEntity<Map> create(Env e, List<Map<String, Object>> lines) {
        return create(e, Map.of("patientId", e.patientId(), "lines", lines));
    }

    private ResponseEntity<Map> post(Env e, String path) {
        return exchange("/v1/billing/estimates/" + path, HttpMethod.POST, authedJsonBody(e.token(), Map.of()), Map.class);
    }

    private ResponseEntity<Map> approveRaw(UUID pathTenant, UUID tokenTenant, String number, Map<String, Object> body, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(InternalTestTokens.mint(encoder, "patient-access-edge", tokenTenant));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", key);
        return exchange("/internal/v1/tenants/" + pathTenant + "/estimates/" + number + "/approve", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> approve(Env e, String number, List<Integer> positions) {
        Map<String, Object> body = new HashMap<>();
        body.put("phoneHash", e.hash());
        if (positions != null) body.put("positions", positions);
        return approveRaw(e.tenant().id(), e.tenant().id(), number, body, UUID.randomUUID().toString());
    }

    private int n(Env e, String sql, Object... args) {
        return inTenantTx(e.tenant().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    private String readyEntry(Env e) {
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "patientId", e.patientId(), "doctorId", e.owner().id().toString())), Map.class).getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(e.token(), Map.of("status", s)), Map.class);
        }
        return entry;
    }

    private List<Map> offered(Env e, String entry) {
        return exchange("/v1/billing/checkout/" + entry + "/estimate-items", HttpMethod.GET, authed(e.token()), List.class).getBody();
    }

    private ResponseEntity<Map> bill(Env e, String entry, Map<String, Object> line) {
        return exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(e.token(), Map.of("lineItems", List.of(line))), Map.class);
    }

    private String sentNumber(Env e, List<Map<String, Object>> lines) {
        Map<?, ?> est = create(e, lines).getBody();
        assertThat(post(e, est.get("id") + "/send").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return (String) est.get("number");
    }

    // F01 exact decimals
    @Test
    void f01_awkwardPriceStaysExactInMinorUnits() {
        Env e = env();
        ResponseEntity<Map> c = create(e, line("ODD", 3));
        assertThat(c.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<?, ?> item = (Map<?, ?>) ((List<?>) c.getBody().get("items")).get(0);
        assertThat(((Number) item.get("netMinor")).longValue()).isEqualTo(9999L);
        long net = ((Number) item.get("netMinor")).longValue();
        long tax = ((Number) item.get("taxMinor")).longValue();
        assertThat(((Number) item.get("totalMinor")).longValue()).isEqualTo(net + tax);
        assertThat(tax).isBetween(1799L, 1800L);
        assertThat(((Number) c.getBody().get("totalMinor")).longValue()).isEqualTo(net + tax);
    }

    // F02 boundaries
    @Test
    void f02_validationBoundaries() {
        Env e = env();
        assertThat(create(e, line("CONS", 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(e, line("CONS", 1000)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(e, List.<Map<String, Object>>of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 51; i++) many.add(Map.of("chargeCode", "CONS", "quantity", 1));
        assertThat(create(e, many).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(e, Map.of("patientId", e.patientId(), "lines", line("CONS", 1), "validDays", 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(e, Map.of("patientId", e.patientId(), "lines", line("CONS", 1), "validDays", 366)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(e, Map.of("patientId", UUID.randomUUID().toString(), "lines", line("CONS", 1))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> top = create(e, line("CONS", 999));
        assertThat(top.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) top.getBody().get("totalMinor")).longValue()).isEqualTo(40000L * 999);
    }

    // F03 + F04 permission absence
    @Test
    void f03_f04_viewOnlyReadsAndNoGrantIsRefused() {
        Env e = env();
        Map<?, ?> est = create(e, line("CONS", 1)).getBody();
        UUID viewRole = seedRole(e.tenant().id(), "BillView", false, new ModuleGrant("billing", true, false, false, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        String view = loginAndGetAccessToken(seedStaff(e.tenant(), viewRole, "bv" + PHONES.incrementAndGet() + "@a.com", phone(), false));
        assertThat(exchange("/v1/billing/estimates/" + est.get("id"), HttpMethod.GET, authed(view), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/billing/estimates", HttpMethod.POST, authedJsonBody(view, Map.of("patientId", e.patientId(), "lines", line("CONS", 1))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/billing/estimates/" + est.get("id") + "/send", HttpMethod.POST, authedJsonBody(view, Map.of()), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        UUID noneRole = seedRole(e.tenant().id(), "NoBill", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        String none = loginAndGetAccessToken(seedStaff(e.tenant(), noneRole, "nb" + PHONES.incrementAndGet() + "@a.com", phone(), false));
        assertThat(exchange("/v1/billing/estimates/" + est.get("id"), HttpMethod.GET, authed(none), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/billing/estimates?patientId=" + e.patientId(), HttpMethod.GET, authed(none), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // F05 F06 F07 approval refusals leave nothing behind
    @Test
    void f05_f06_f07_refusedApprovalsChangeNothing() {
        Env e = env();
        Map<?, ?> draft = create(e, line("CONS", 1)).getBody();
        ResponseEntity<Map> d = approve(e, (String) draft.get("number"), null);
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(d.getBody().get("code")).isEqualTo("ESTIMATE_NOT_OPEN");

        String number = sentNumber(e, List.of(Map.of("chargeCode", "CONS", "quantity", 1), Map.of("chargeCode", "XRAY", "quantity", 1)));
        Map<String, Object> wrong = new HashMap<>();
        wrong.put("phoneHash", "0".repeat(64));
        assertThat(approveRaw(e.tenant().id(), e.tenant().id(), number, wrong, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(approve(e, number, List.of(0)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(approve(e, number, List.of(99)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(n(e, "SELECT count(*) FROM treatment_requests WHERE patient_id = ?::uuid", e.patientId())).isZero();
        assertThat(n(e, "SELECT count(*) FROM estimates WHERE number = ? AND approved_at IS NOT NULL", number)).isZero();
    }

    // F08 approval replay
    @Test
    void f08_replayedApprovalWithTheSameKeyDoesNotOpenBookingRequestsTwice() {
        Env e = env();
        String number = sentNumber(e, List.of(Map.of("chargeCode", "CONS", "quantity", 1), Map.of("chargeCode", "XRAY", "quantity", 1)));
        Map<String, Object> body = new HashMap<>();
        body.put("phoneHash", e.hash());
        body.put("positions", List.of(1));
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = approveRaw(e.tenant().id(), e.tenant().id(), number, body, key);
        ResponseEntity<Map> again = approveRaw(e.tenant().id(), e.tenant().id(), number, body, key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getStatusCode().value()).isIn(200, 409);
        assertThat(n(e, "SELECT count(*) FROM treatment_requests WHERE patient_id = ?::uuid", e.patientId())).isEqualTo(1);
        assertThat(n(e, "SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'billing.estimate.approved.v1' AND tenant_id = ?", e.tenant().id())).isEqualTo(1);
    }

    // F09 cross tenant
    @Test
    void f09_anotherTenantCannotApproveOrReadAnEstimate() {
        Env a = env();
        Env b = env();
        Map<?, ?> est = create(a, line("CONS", 1)).getBody();
        post(a, est.get("id") + "/send");
        String number = (String) est.get("number");
        Map<String, Object> body = new HashMap<>();
        body.put("phoneHash", a.hash());
        ResponseEntity<Map> r = approveRaw(a.tenant().id(), b.tenant().id(), number, body, UUID.randomUUID().toString());
        assertThat(r.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(n(a, "SELECT count(*) FROM estimates WHERE number = ? AND approved_at IS NOT NULL", number)).isZero();
        assertThat(exchange("/v1/billing/estimates/" + est.get("id"), HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/billing/estimates?patientId=" + a.patientId(), HttpMethod.GET, authed(b.token()), List.class).getStatusCode().value()).isIn(200, 404);
    }

    // F10 double offer across versions
    @Test
    void f10_anItemApprovedInV1AndAgainInV2IsOfferedOnceAtCheckout() {
        Env e = env();
        Map<?, ?> v1 = create(e, line("XRAY", 1)).getBody();
        post(e, v1.get("id") + "/send");
        String number = (String) v1.get("number");
        assertThat(approve(e, number, List.of(1)).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> v2 = exchange("/v1/billing/estimates/" + v1.get("id") + "/versions", HttpMethod.POST,
                authedJsonBody(e.token(), Map.of("lines", line("XRAY", 1))), Map.class);
        assertThat(v2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post(e, v2.getBody().get("id") + "/send").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(approve(e, number, List.of(1)).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> items = offered(e, readyEntry(e));
        assertThat(items).as("XRAY approved twice (v1 then v2) must not be billable twice").hasSize(1);
    }

    // F11 + F12 reuse and price tamper
    @Test
    void f11_f12_anEstimateItemBillsOnceAtItsOwnPriceAndQuantity() {
        Env e = env();
        String number = sentNumber(e, List.of(Map.of("chargeCode", "CONS", "quantity", 2), Map.of("chargeCode", "XRAY", "quantity", 1)));
        assertThat(approve(e, number, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        String entry = readyEntry(e);
        List<Map> items = offered(e, entry);
        assertThat(items).hasSize(2);
        Map cons = items.stream().filter(i -> "CONS".equals(i.get("chargeCode"))).findFirst().orElseThrow();
        Map xray = items.stream().filter(i -> "XRAY".equals(i.get("chargeCode"))).findFirst().orElseThrow();
        // F12: unitPriceMinor is per unit (400.00 each), not the line total
        assertThat(((Number) cons.get("unitPriceMinor")).longValue()).isEqualTo(40000L);

        Map<String, Object> wrongCode = new HashMap<>(Map.of("chargeCode", "CONS", "quantity", 1, "estimateItemId", xray.get("estimateItemId")));
        Map<String, Object> wrongQty = new HashMap<>(Map.of("chargeCode", "CONS", "quantity", 5, "estimateItemId", cons.get("estimateItemId")));
        assertThat(bill(e, entry, wrongCode).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(bill(e, entry, wrongQty).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(n(e, "SELECT count(*) FROM invoices")).isZero();

        Map<String, Object> ok = new HashMap<>(Map.of("chargeCode", "CONS", "quantity", 2, "estimateItemId", cons.get("estimateItemId")));
        ResponseEntity<Map> billed = bill(e, entry, ok);
        assertThat(billed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<?, ?> l = (Map<?, ?>) ((List<?>) billed.getBody().get("lineItems")).get(0);
        assertThat(((Number) l.get("unitPrice")).doubleValue()).isEqualTo(400.0);

        // the same estimate item on a later visit is not billable again
        String entry2 = readyEntry(e);
        assertThat(offered(e, entry2)).extracting(i -> i.get("chargeCode")).doesNotContain("CONS");
        assertThat(bill(e, entry2, ok).getStatusCode().is2xxSuccessful()).isFalse();
    }
}
