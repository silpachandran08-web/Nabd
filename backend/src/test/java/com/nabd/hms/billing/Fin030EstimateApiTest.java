package com.nabd.hms.billing;

import com.nabd.hms.messaging.NotificationService;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FIN-030: a priced plan is sent for WhatsApp approval; approved items become booking requests and later a bill line. */
class Fin030EstimateApiTest extends ApiTestBase {

    private static final AtomicInteger PHONES = new AtomicInteger((int) (System.nanoTime() % 4_000_000));

    @Autowired JwtEncoder encoder;
    @Autowired NotificationService notifications;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Env(SeededTenant tenant, SeededStaff owner, String token, String patientId, String hash) {
    }

    private String phone() {
        return "+91972" + String.format("%07d", 1_000_000 + PHONES.getAndIncrement());
    }

    private void charge(SeededTenant t, String code, double base, double tax) {
        inTenantTx(t.id(), () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?,?)",
                t.id(), code, "Cat " + code, "Procedure", base, tax));
    }

    private Env env() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@a.com", phone(), false);
        String token = loginAndGetAccessToken(owner);
        charge(t, "CONS", 400, 0);
        charge(t, "XRAY", 500, 10);
        charge(t, "LAB", 300, 0);
        charge(t, "SCAN", 800, 0);
        String pid = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Asha Rao", "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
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

    private static List<Map<String, Object>> lines(String... codes) {
        return java.util.Arrays.stream(codes).map(c -> Map.<String, Object>of("chargeCode", c, "quantity", 1)).toList();
    }

    private ResponseEntity<Map> create(Env e, String... codes) {
        return exchange("/v1/billing/estimates", HttpMethod.POST, authedJsonBody(e.token(), Map.of("patientId", e.patientId(), "lines", lines(codes))), Map.class);
    }

    private ResponseEntity<Map> post(Env e, String path, Object body) {
        return exchange("/v1/billing/estimates/" + path, HttpMethod.POST, authedJsonBody(e.token(), body == null ? Map.of() : body), Map.class);
    }

    private ResponseEntity<Map> approve(Env e, String number, List<Integer> positions) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(InternalTestTokens.mint(encoder, "patient-access-edge", e.tenant().id()));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> body = new HashMap<>();
        body.put("phoneHash", e.hash());
        if (positions != null) body.put("positions", positions);
        return exchange("/internal/v1/tenants/" + e.tenant().id() + "/estimates/" + number + "/approve", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private Map<?, ?> get(Env e, Object id) {
        return exchange("/v1/billing/estimates/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody();
    }

    private List<?> items(Map<?, ?> est) {
        return (List<?>) est.get("items");
    }

    // AC1: 4 heads, 202 with a secure link, WhatsApp carries number and link only
    @Test
    void sendRequestsAWhatsAppTemplateWithNumberAndLinkOnly() {
        Env e = env();
        ResponseEntity<Map> c = create(e, "CONS", "XRAY", "LAB", "SCAN");
        assertThat(c.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(items(c.getBody())).hasSize(4);
        Map<?, ?> xray = (Map<?, ?>) items(c.getBody()).get(1);
        assertThat(((Number) xray.get("netMinor")).longValue()).isEqualTo(50000L);
        assertThat(((Number) xray.get("taxMinor")).longValue()).isEqualTo(5000L);
        assertThat(((Number) c.getBody().get("totalMinor")).longValue()).isEqualTo(40000L + 55000L + 30000L + 80000L);

        ResponseEntity<Map> s = post(e, c.getBody().get("id") + "/send", null);
        assertThat(s.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(s.getBody().get("secureLinkId")).isNotNull();

        UUID req = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject(
                "SELECT id FROM notification_requests WHERE purpose = 'estimate_ready' ORDER BY created_at DESC LIMIT 1", UUID.class));
        List<String> params = notifications.claim(req).params();
        String all = String.join("|", params);
        assertThat(all).contains((String) c.getBody().get("number")).contains("/");
        assertThat(all).doesNotContain("XRAY").doesNotContain("Cat ").doesNotContain("55000").doesNotContain("550");
    }

    @Test
    void unknownChargeIs422AndNoConsentIs409() {
        Env e = env();
        ResponseEntity<Map> bad = create(e, "CONS", "GHOST");
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(bad.getBody().get("code")).isEqualTo("UNKNOWN_CHARGE");

        ResponseEntity<Map> c = create(e, "CONS");
        inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?,?::uuid,'data_processing', now())",
                e.tenant().id(), e.patientId()));
        ResponseEntity<Map> s = post(e, c.getBody().get("id") + "/send", null);
        assertThat(s.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(s.getBody().get("code")).isEqualTo("NO_CONSENTED_CHANNEL");
    }

    // AC2 + AC3 + immutability
    @Test
    void approvingThreeOfFourStoresItemsAndOpensThreeBookingRequests() {
        Env e = env();
        Map<?, ?> est = create(e, "CONS", "XRAY", "LAB", "SCAN").getBody();
        post(e, est.get("id") + "/send", null);
        String number = (String) est.get("number");

        ResponseEntity<Map> a = approve(e, number, List.of(1, 2, 3));
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(a.getBody().get("approvedAt")).isNotNull();
        assertThat((List<?>) a.getBody().get("bookingRequestIds")).hasSize(3);

        Map<?, ?> after = get(e, est.get("id"));
        assertThat(after.get("approvedAt")).isNotNull();
        assertThat(items(after).stream().filter(i -> Boolean.TRUE.equals(((Map<?, ?>) i).get("approved"))).count()).isEqualTo(3L);
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM treatment_requests WHERE patient_id = ?::uuid", Integer.class, e.patientId()))).isEqualTo(3);
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'billing.estimate.approved.v1' AND tenant_id = ?", Integer.class, e.tenant().id()))).isEqualTo(1);

        assertThat(approve(e, number, List.of(1)).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // approved estimate is immutable at the database
        assertThatThrownBy(() -> su.update("UPDATE estimates SET total_minor = 1 WHERE id = ?::uuid", est.get("id").toString()))
                .hasMessageContaining("cannot change");

        // AC3: editing makes v2, v1 stays as it was
        ResponseEntity<Map> v2 = post(e, est.get("id") + "/versions", Map.of("lines", lines("CONS")));
        assertThat(v2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(v2.getBody().get("version")).isEqualTo(2);
        assertThat(v2.getBody().get("number")).isEqualTo(number);
        Map<?, ?> v1 = get(e, est.get("id"));
        assertThat(v1.get("version")).isEqualTo(1);
        assertThat(v1.get("status")).isEqualTo(after.get("status"));
        assertThat(v1.get("totalMinor")).isEqualTo(after.get("totalMinor"));
    }

    // AC5
    @Test
    void anExpiredEstimateRefusesApprovalAndTheDeskCanReissue() {
        Env e = env();
        Map<?, ?> est = create(e, "CONS", "LAB").getBody();
        post(e, est.get("id") + "/send", null);
        su.update("UPDATE estimates SET valid_until = current_date - 1 WHERE id = ?::uuid", est.get("id").toString());

        ResponseEntity<Map> r = approve(e, (String) est.get("number"), null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(r.getBody().get("code")).isEqualTo("ESTIMATE_EXPIRED");

        ResponseEntity<Map> re = post(e, est.get("id") + "/reissue", null);
        assertThat(re.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(re.getBody().get("number")).isEqualTo(est.get("number"));
        post(e, re.getBody().get("id") + "/send", null);
        assertThat(approve(e, (String) est.get("number"), null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // AC4
    @Test
    void anApprovedItemIsAddedAtCheckoutAtTheEstimatePrice() {
        Env e = env();
        Map<?, ?> est = create(e, "CONS", "XRAY").getBody();
        post(e, est.get("id") + "/send", null);
        assertThat(approve(e, (String) est.get("number"), List.of(2)).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the catalogue moves after approval; the estimate price holds
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE charge_catalogue SET base_amount = 900 WHERE code = 'XRAY' AND tenant_id = ?", e.tenant().id()));

        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "patientId", e.patientId(), "doctorId", e.owner().id().toString())), Map.class).getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(e.token(), Map.of("status", s)), Map.class);
        }
        ResponseEntity<List> offered = exchange("/v1/billing/checkout/" + entry + "/estimate-items", HttpMethod.GET, authed(e.token()), List.class);
        assertThat(offered.getBody()).hasSize(1);
        Map<?, ?> item = (Map<?, ?>) offered.getBody().get(0);
        assertThat(item.get("estimateNumber")).isEqualTo(est.get("number"));
        assertThat(((Number) item.get("unitPriceMinor")).longValue()).isEqualTo(50000L);

        Map<String, Object> line = new HashMap<>(Map.of("chargeCode", "XRAY", "quantity", 1, "estimateItemId", item.get("estimateItemId")));
        ResponseEntity<Map> bill = exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(e.token(), Map.of("lineItems", List.of(line))), Map.class);
        assertThat(bill.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<?, ?> l = (Map<?, ?>) ((List<?>) bill.getBody().get("lineItems")).get(0);
        assertThat(((Number) l.get("unitPrice")).doubleValue()).isEqualTo(500.0);

        // list endpoint answers
        assertThat(exchange("/v1/billing/estimates?patientId=" + e.patientId(), HttpMethod.GET, authed(e.token()), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // an item approved in v1 and again in v2 is one charge: offered once, billable once across both versions
    @Test
    void anItemApprovedInTwoVersionsIsOfferedOnceAndBilledOnce() {
        Env e = env();
        Map<?, ?> v1 = create(e, "XRAY").getBody();
        post(e, v1.get("id") + "/send", null);
        String number = (String) v1.get("number");
        assertThat(approve(e, number, List.of(1)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<?, ?> v2 = post(e, v1.get("id") + "/versions", Map.of("lines", lines("XRAY"))).getBody();
        post(e, v2.get("id") + "/send", null);
        assertThat(approve(e, number, List.of(1)).getStatusCode()).isEqualTo(HttpStatus.OK);

        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "patientId", e.patientId(), "doctorId", e.owner().id().toString())), Map.class).getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(e.token(), Map.of("status", s)), Map.class);
        }
        List<?> offered = exchange("/v1/billing/checkout/" + entry + "/estimate-items", HttpMethod.GET, authed(e.token()), List.class).getBody();
        assertThat(offered).hasSize(1);
        String offeredId = (String) ((Map<?, ?>) offered.get(0)).get("estimateItemId");
        String otherId = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject(
                "SELECT id::text FROM estimate_items WHERE approved AND id <> ?::uuid AND tenant_id = ?", String.class, offeredId, e.tenant().id()));

        Map<String, Object> line = new HashMap<>(Map.of("chargeCode", "XRAY", "quantity", 1, "estimateItemId", offeredId));
        assertThat(exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(e.token(), Map.of("lineItems", List.of(line))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);

        assertThat(exchange("/v1/billing/checkout/" + entry + "/estimate-items", HttpMethod.GET, authed(e.token()), List.class).getBody()).isEmpty();
        line.put("estimateItemId", otherId); // the other version's copy of the same charge, on a later visit
        String entry2 = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(e.token(), Map.of(
                "patientId", e.patientId(), "doctorId", e.owner().id().toString())), Map.class).getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry2 + "/status", HttpMethod.PATCH, authedJsonBody(e.token(), Map.of("status", s)), Map.class);
        }
        assertThat(exchange("/v1/billing/checkout/" + entry2, HttpMethod.POST, authedJsonBody(e.token(), Map.of("lineItems", List.of(line))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }
}
