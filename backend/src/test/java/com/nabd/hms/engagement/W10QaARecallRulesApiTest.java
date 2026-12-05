package com.nabd.hms.engagement;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import com.nabd.hms.common.ModuleGrant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-A, COM-053 (R1-R9): validation is 4xx never 500, permissions, tenant isolation, PHI-free event, idempotent create. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaARecallRulesApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);

    @Autowired
    RecallRuleJob job;

    private record Clinic(SeededTenant t, SeededStaff admin, String owner, String desk, String viewer) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String phone() {
        return "+9193" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata', specialties = ? WHERE id = ?", new String[]{"Dental"}, t.id());
        SeededStaff admin = seedStaff(t, seedFullAccessRole(t.id()), "qa" + SEQ.incrementAndGet() + "@q.com", phone(), false);
        UUID deskRole = seedRole(t.id(), "QaDesk", false, fullGrant("queue"), fullGrant("patients"));
        UUID viewRole = seedRole(t.id(), "QaSetupView", false, new ModuleGrant("setup", true, false, false, false, false, false, false));
        return new Clinic(t, admin, loginAndGetAccessToken(admin),
                loginAndGetAccessToken(seedStaff(t, deskRole, "qa" + SEQ.incrementAndGet() + "@q.com", phone(), false)),
                loginAndGetAccessToken(seedStaff(t, viewRole, "qa" + SEQ.incrementAndGet() + "@q.com", phone(), false)));
    }

    private ResponseEntity<Map> send(String token, HttpMethod m, String path, Object body, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        if (m == HttpMethod.POST) h.set("Idempotency-Key", key == null ? UUID.randomUUID().toString() : key);
        try {
            String json = body instanceof String s ? s : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body);
            return exchange(path, m, new HttpEntity<>(json, h), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> rule(Map<String, Object> extra) {
        Map<String, Object> m = new java.util.HashMap<>(Map.of("name", "QA rule", "trigger", Map.of("type", "charge", "chargeCode", "QAX"), "intervalDays", 30));
        m.putAll(extra);
        return m;
    }

    private List<Map> rules(String token) {
        return exchange("/v1/setup/recall-rules", HttpMethod.GET, authed(token), List.class).getBody();
    }

    @Test
    void r1r2_outOfRangeCallbackAndMaxMessagesAreClientErrorsNotServerErrors() {
        Clinic c = clinic();
        for (Map<String, Object> bad : List.of(Map.<String, Object>of("callbackAfterDays", 0), Map.<String, Object>of("callbackAfterDays", 91),
                Map.<String, Object>of("maxMessages", 0), Map.<String, Object>of("maxMessages", 11))) {
            ResponseEntity<Map> r = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(bad), null);
            assertThat(r.getStatusCode().is4xxClientError()).as("POST %s -> %s %s", bad, r.getStatusCode(), r.getBody()).isTrue();
        }
        ResponseEntity<Map> ok = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of("callbackAfterDays", 90, "maxMessages", 10)), null);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED); // upper boundary accepted
        String id = (String) ok.getBody().get("id");
        for (Map<String, Object> bad : List.of(Map.<String, Object>of("callbackAfterDays", 0), Map.<String, Object>of("callbackAfterDays", 91),
                Map.<String, Object>of("maxMessages", 0), Map.<String, Object>of("maxMessages", 11))) {
            ResponseEntity<Map> r = send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + id, bad, null);
            assertThat(r.getStatusCode().is4xxClientError()).as("PATCH %s -> %s %s", bad, r.getStatusCode(), r.getBody()).isTrue();
        }
        Map after = rules(c.owner()).stream().filter(m -> id.equals(m.get("id"))).findFirst().orElseThrow();
        assertThat(after).containsEntry("callbackAfterDays", 90).containsEntry("maxMessages", 10);
    }

    @Test
    void r3r4_boundariesAndMalformedBodies() {
        Clinic c = clinic();
        assertThat(send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of("intervalDays", 1)), null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of("intervalDays", 730)), null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        for (Map<String, Object> bad : List.of(Map.<String, Object>of("intervalDays", 0), Map.<String, Object>of("intervalDays", 731), Map.<String, Object>of("intervalDays", -5),
                Map.<String, Object>of("name", "n".repeat(81)), Map.<String, Object>of("name", "   "),
                Map.<String, Object>of("trigger", Map.of("type", "charge", "chargeCode", "c".repeat(65))))) {
            ResponseEntity<Map> r = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(bad), null);
            assertThat(r.getStatusCode().is4xxClientError()).as("%s -> %s", bad, r.getStatusCode()).isTrue();
        }
        for (String body : List.of("{}", "[]", "not json", "{\"intervalDays\":\"abc\"}", "{\"name\":\"x\",\"trigger\":\"charge\"}", "{\"intervalDays\":99999999999}")) {
            ResponseEntity<Map> r = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", body, null);
            assertThat(r.getStatusCode().is4xxClientError()).as("body %s -> %s %s", body, r.getStatusCode(), r.getBody()).isTrue();
        }
        String id = (String) send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of()), null).getBody().get("id");
        for (String body : List.of("{\"trigger\":{\"type\":\"nonsense\"}}", "{\"trigger\":{}}", "{\"intervalDays\":0}", "not json")) {
            ResponseEntity<Map> r = send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + id, body, null);
            assertThat(r.getStatusCode().is4xxClientError()).as("PATCH %s -> %s %s", body, r.getStatusCode(), r.getBody()).isTrue();
        }
        assertThat(send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/not-a-uuid", "{}", null).getStatusCode().is4xxClientError()).isTrue();
        assertThat(send(c.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + UUID.randomUUID(), "{\"active\":false}", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void r5_permissions() {
        Clinic c = clinic();
        assertThat(rules(c.viewer())).isNotEmpty(); // setup:view reads (and seeds the starter rules)
        assertThat(send(c.viewer(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of()), null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String id = (String) rules(c.owner()).get(0).get("id");
        assertThat(send(c.viewer(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + id, "{\"active\":false}", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/setup/recall-rules", HttpMethod.GET, authed(c.desk()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/setup/recall-rules", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void r6r7r8_inactiveRuleMakesNothing_tenantsStayApart_eventHasNoPhi() {
        Clinic a = clinic();
        Clinic b = clinic();
        Map scaling = rules(a.owner()).stream().filter(m -> "Scaling and polishing recall".equals(m.get("name"))).findFirst().orElseThrow();
        rules(b.owner());
        String patientName = "Phi Leak Check " + SEQ.incrementAndGet();
        String patPhone = "+9195" + String.format("%08d", SEQ.incrementAndGet());
        UUID patientA = UUID.fromString((String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(a.desk(), Map.of("name", patientName, "phone", patPhone,
                "dob", LocalDate.of(1980, 2, 2).toString(), "gender", "female")), Map.class).getBody().get("id"));
        UUID inv = su().queryForObject("INSERT INTO invoices (tenant_id, patient_id, subtotal, tax, total, paid, status, created_by) VALUES (?,?,100,0,100,100,'paid',?) RETURNING id",
                UUID.class, a.t().id(), patientA, a.admin().id());
        su().update("INSERT INTO invoice_line_items (tenant_id, invoice_id, charge_code, charge_name, category, quantity, unit_price, line_total) VALUES (?,?,'Scaling','Scaling','procedure',1,100,100)", a.t().id(), inv);

        assertThat(send(a.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + scaling.get("id"), Map.of("active", false), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        job.runOnce();
        assertThat(su().queryForObject("SELECT count(*) FROM recall_orders WHERE tenant_id = ?", Integer.class, a.t().id())).as("R6 inactive rule").isZero();

        send(a.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + scaling.get("id"), Map.of("active", true), null);
        job.runOnce();
        assertThat(su().queryForObject("SELECT count(*) FROM recall_orders WHERE tenant_id = ?", Integer.class, b.t().id())).as("R7 other tenant").isZero();
        assertThat(rules(b.owner())).extracting(m -> m.get("id")).doesNotContain(scaling.get("id"));
        assertThat(send(b.owner(), HttpMethod.PATCH, "/v1/setup/recall-rules/" + scaling.get("id"), Map.of("active", false), null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // R8: whatever was published for this clinic carries no name or phone
        List<String> payloads = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type LIKE 'engagement.recall%'", String.class, a.t().id());
        for (String p : payloads) assertThat(p).doesNotContain(patientName).doesNotContain(patPhone).doesNotContain("Scaling");
    }

    @Test
    void r9_createReplayWithSameKeyIsOneRule() {
        Clinic c = clinic();
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of("name", "Replay rule")), key);
        ResponseEntity<Map> again = send(c.owner(), HttpMethod.POST, "/v1/setup/recall-rules", rule(Map.of("name", "Replay rule")), key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(rules(c.owner()).stream().filter(m -> "Replay rule".equals(m.get("name"))).count()).isEqualTo(1);
    }
}
