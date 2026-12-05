package com.nabd.hms.qa;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A for PHL-055: permissions, replay, validation, atomicity, PHI, overdue boundary and cut-off, cost copy. Cases L1-L9 in auto-w8-qa-a-testcases.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW8QaALabSendOutApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 100_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};
    private static final String PATIENT_NAME = "QaA Bench Person";
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private record Collected(String patientId, List<String> itemIds, List<String> codes, List<String> sampleIds) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@qa55.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o));
    }

    private String tokenFor(Clinic c, String label, ModuleGrant... grants) {
        UUID role = seedRole(c.t().id(), label, false, grants);
        return loginAndGetAccessToken(seedStaff(c.t(), role, label.toLowerCase() + SEQ.incrementAndGet() + "@qa55.test", phone(), false));
    }

    private void test(Clinic c, String code) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Test " + code, "sampleType", "serum",
                "container", "sst_gold", "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    private Collected collected(Clinic c) {
        String ca = "QA" + SEQ.incrementAndGet(), cb = "QB" + SEQ.incrementAndGet();
        test(c, ca);
        test(c, cb);
        List<Map> tests = (List<Map>) exchange("/v1/lab/tests", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items");
        String a = (String) tests.stream().filter(t -> ca.equals(t.get("code"))).findFirst().orElseThrow().get("id");
        String b = (String) tests.stream().filter(t -> cb.equals(t.get("code"))).findFirst().orElseThrow().get("id");
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", PATIENT_NAME, "phone", phone(),
                "dob", LocalDate.of(1980, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.owner().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "queueEntryId", entry,
                "items", List.of(Map.of("testId", a), Map.of("testId", b)), "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        ResponseEntity<Map> l = exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((List<Map<String, Object>>) l.getBody().get("items")).get(0).get("items");
        List<String> itemIds = items.stream().map(i -> (String) i.get("id")).toList();
        List<Map<String, Object>> containers = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) containers.add(Map.of("container", i == 0 ? "EDTA" : "Plain", "testItemIds", List.of(itemIds.get(i))));
        ResponseEntity<Map> r = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.token(), Map.of("identityCheck", Map.of("method", "name_dob"),
                "containers", containers, "collectedAt", "2026-11-24T10:00:00Z")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> samples = (List<Map<String, Object>>) r.getBody().get("samples");
        return new Collected(patient, itemIds, items.stream().map(i -> a.equals(i.get("testId")) ? ca : cb).toList(), samples.stream().map(s -> (String) s.get("sampleId")).toList());
    }

    private String partner(Clinic c, String name, Map<String, Object> costs) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "tatMinutes", 1440));
        if (costs != null) body.put("costList", costs);
        ResponseEntity<Map> r = exchange("/v1/lab/partner-labs", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String partner(Clinic c) {
        return partner(c, "QaA Lab " + SEQ.incrementAndGet(), Map.of());
    }

    private ResponseEntity<Map> dispatch(String token, Object partnerId, Object sampleIds) {
        Map<String, Object> body = new HashMap<>();
        body.put("partnerLabId", partnerId);
        body.put("sampleIds", sampleIds);
        return exchange("/v1/lab/send-outs", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> results(String token, String id, Map<String, Object> body) {
        return exchange("/v1/lab/send-outs/" + id + "/results", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private int sendOuts(Clinic c) {
        return su.queryForObject("SELECT count(*) FROM lab_send_outs WHERE tenant_id = ?", Integer.class, c.t().id());
    }

    private String sampleStatus(String id) {
        return su.queryForObject("SELECT status FROM lab_samples WHERE id = ?::uuid", String.class, id);
    }

    private List<Map<String, Object>> list(Clinic c, String query) {
        return exchange("/v1/lab/send-outs" + query, HttpMethod.GET, authed(c.token()), List.class).getBody();
    }

    @Test
    void l1PermissionsAnd401() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c);
        String id = (String) dispatch(c.token(), p, List.of(k.sampleIds().get(0))).getBody().get("manifestId");
        assertThat(exchange("/v1/lab/send-outs", HttpMethod.GET, null, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/lab/send-outs", HttpMethod.POST, jsonBody(Map.of("partnerLabId", p, "sampleIds", k.sampleIds())), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.GET, null, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String view = tokenFor(c, "LabView", new ModuleGrant("lab", true, false, false, false, false, false, false));
        assertThat(exchange("/v1/lab/send-outs", HttpMethod.GET, authed(view), String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/send-outs/" + id, HttpMethod.GET, authed(view), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.GET, authed(view), String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dispatch(view, p, List.of(k.sampleIds().get(1))).getStatusCode()).as("view-only dispatch").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.POST, authedJsonBody(view, Map.of("name", "nope", "tatMinutes", 10)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(results(view, id, Map.of("results", List.of(Map.of("orderItemId", k.itemIds().get(0), "valueText", "x")))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(sampleStatus(k.sampleIds().get(1))).isEqualTo("collected");

        String edit = tokenFor(c, "LabTech", new ModuleGrant("lab", true, false, true, false, false, false, false)); // collect + result, no catalogue
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.POST, authedJsonBody(edit, Map.of("name", "nope2", "tatMinutes", 10)), Map.class).getStatusCode()).as("no lab:catalogue").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(dispatch(edit, p, List.of(k.sampleIds().get(1))).getStatusCode()).as("lab:collect may dispatch").isEqualTo(HttpStatus.CREATED);

        String none = tokenFor(c, "NoLab", new ModuleGrant("patients", true, false, false, false, false, false, false));
        assertThat(exchange("/v1/lab/send-outs", HttpMethod.GET, authed(none), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.GET, authed(none), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void l2ReplayRunsOnceAndAReusedKeyWithAnotherBodyIs422() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("partnerLabId", p, "sampleIds", k.sampleIds());
        ResponseEntity<Map> a = exchange("/v1/lab/send-outs", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> b = exchange("/v1/lab/send-outs", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("manifestId")).isEqualTo(a.getBody().get("manifestId"));
        assertThat(sendOuts(c)).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.send_out.dispatch'", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'lab.send_out.dispatched.v1'", Integer.class, c.t().id())).isEqualTo(1);
        ResponseEntity<Map> reused = exchange("/v1/lab/send-outs", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key,
                Map.of("partnerLabId", p, "sampleIds", List.of(k.sampleIds().get(0)))), Map.class);
        assertThat(reused.getStatusCode().value()).isEqualTo(422);

        String id = (String) a.getBody().get("manifestId");
        String rkey = UUID.randomUUID().toString();
        Map<String, Object> rb = Map.of("results", List.of(Map.of("orderItemId", k.itemIds().get(0), "valueText", "Positive")));
        for (int i = 0; i < 2; i++) {
            assertThat(exchange("/v1/lab/send-outs/" + id + "/results", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", rkey, rb), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.send_out.results'", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM lab_results WHERE order_item_id = ?::uuid", Integer.class, k.itemIds().get(0))).isEqualTo(1);
    }

    @Test
    void l3ValidationIs400NeverA500() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c);
        String t = c.token();
        String path = "/v1/lab/partner-labs";
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "  ", "tatMinutes", 10)), Map.class).getStatusCode()).as("blank name").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "n".repeat(121), "tatMinutes", 10)), Map.class).getStatusCode()).as("name 121").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "T0", "tatMinutes", 0)), Map.class).getStatusCode()).as("tat 0").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "T43201", "tatMinutes", 43201)), Map.class).getStatusCode()).as("tat 43201").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "T43200", "tatMinutes", 43200)), Map.class).getStatusCode()).as("tat 43200 boundary").isEqualTo(HttpStatus.CREATED);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "TNull")), Map.class).getStatusCode()).as("tat missing").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "Neg", "tatMinutes", 10, "costList", Map.of("X", -1))), Map.class).getStatusCode()).as("negative cost").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, Map.of("name", "BlankKey", "tatMinutes", 10, "costList", Map.of(" ", 1))), Map.class).getStatusCode()).as("blank cost code").isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> noCosts = new HashMap<>(Map.of("name", "NoCosts", "tatMinutes", 10));
        noCosts.put("costList", null);
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(t, noCosts), Map.class).getStatusCode()).as("null costList").isEqualTo(HttpStatus.CREATED);

        assertThat(dispatch(t, p, List.of()).getStatusCode()).as("no samples").isEqualTo(HttpStatus.BAD_REQUEST);
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 201; i++) many.add(UUID.randomUUID().toString());
        assertThat(dispatch(t, p, many).getStatusCode()).as("201 samples").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispatch(t, null, k.sampleIds()).getStatusCode()).as("no partner").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispatch(t, "not-a-uuid", k.sampleIds()).getStatusCode()).as("bad partner id").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispatch(t, p, null).getStatusCode()).as("sampleIds null").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispatch(t, p, Arrays.asList(k.sampleIds().get(0), null)).getStatusCode()).as("null element").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispatch(t, p, List.of(UUID.randomUUID().toString())).getStatusCode()).as("unknown sample").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(sendOuts(c)).isZero();

        String id = (String) dispatch(t, p, List.of(k.sampleIds().get(0))).getBody().get("manifestId");
        String item0 = su.queryForObject("SELECT order_item_id::text FROM lab_send_out_lines WHERE send_out_id = ?::uuid", String.class, id);
        assertThat(results(t, id, Map.of()).getStatusCode()).as("{}").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(results(t, id, Map.of("documentId", UUID.randomUUID().toString())).getStatusCode()).as("document without items").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(results(t, id, Map.of("orderItemIds", List.of(item0))).getStatusCode()).as("items without document or values").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(results(t, id, Map.of("documentId", "not-a-uuid", "orderItemIds", List.of(item0))).getStatusCode()).as("bad document id").isEqualTo(HttpStatus.BAD_REQUEST);
        String other = (String) dispatch(t, p, List.of(k.sampleIds().get(1))).getBody().get("manifestId");
        String otherItem = su.queryForObject("SELECT order_item_id::text FROM lab_send_out_lines WHERE send_out_id = ?::uuid", String.class, other);
        assertThat(results(t, id, Map.of("documentId", UUID.randomUUID().toString(), "orderItemIds", List.of(otherItem))).getStatusCode()).as("item of another manifest").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(results(t, UUID.randomUUID().toString(), Map.of("documentId", UUID.randomUUID().toString(), "orderItemIds", List.of(item0))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su.queryForObject("SELECT count(*) FROM lab_send_out_lines WHERE send_out_id = ?::uuid AND status = 'resulted'", Integer.class, id)).isZero();
    }

    @Test
    void l4l5DuplicateIdsDedupAndAMixedBatchIsAtomic() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c);
        // a sample that is no longer 'collected' makes the whole batch 409 and leaves the good sample untouched
        su.update("UPDATE lab_samples SET status = 'received' WHERE id = ?::uuid", k.sampleIds().get(1));
        ResponseEntity<Map> mixed = dispatch(c.token(), p, List.of(k.sampleIds().get(0), k.sampleIds().get(1)));
        assertThat(mixed.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(sampleStatus(k.sampleIds().get(0))).isEqualTo("collected");
        assertThat(sendOuts(c)).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM lab_send_out_lines WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'lab.send_out.dispatch'", Integer.class, c.t().id())).isZero();
        // the same sample listed twice is sent once
        ResponseEntity<Map> dup = dispatch(c.token(), p, List.of(k.sampleIds().get(0), k.sampleIds().get(0)));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su.queryForObject("SELECT count(*) FROM lab_send_out_lines WHERE send_out_id = ?::uuid", Integer.class, dup.getBody().get("manifestId"))).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM lab_sample_events WHERE sample_id = ?::uuid AND to_status = 'in_transit'", Integer.class, k.sampleIds().get(0))).isEqualTo(1);
    }

    @Test
    void l6NoPatientIdentityInEventSubjectDataAuditOrManifest() {
        Clinic c = clinic();
        Collected k = collected(c);
        ResponseEntity<Map> d = dispatch(c.token(), partner(c), k.sampleIds());
        String id = (String) d.getBody().get("manifestId");
        Map<String, Object> env = su.queryForMap("SELECT envelope->>'subject' AS subject, envelope::text AS env FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.send_out.dispatched.v1'", c.t().id());
        assertThat(env.get("subject")).isEqualTo(id);
        assertThat((String) env.get("env")).doesNotContain(k.patientId()).doesNotContain(PATIENT_NAME);
        List<String> audits = su.queryForList("SELECT coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action = 'lab.send_out.dispatch'", String.class, c.t().id());
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0)).doesNotContain(PATIENT_NAME).doesNotContain(k.patientId());
        String manifest = exchange("/v1/lab/send-outs/" + id, HttpMethod.GET, authed(c.token()), String.class).getBody();
        assertThat(manifest).doesNotContain(PATIENT_NAME).doesNotContain(k.patientId());
        String listing = exchange("/v1/lab/send-outs", HttpMethod.GET, authed(c.token()), String.class).getBody();
        assertThat(listing).doesNotContain(PATIENT_NAME).doesNotContain(k.patientId());
    }

    @Test
    void l7OverdueBoundaryCompletedAndOpenFilters() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c);
        String id = (String) dispatch(c.token(), p, k.sampleIds()).getBody().get("manifestId");
        su.update("UPDATE lab_send_outs SET due_at = now() + interval '1 minute' WHERE id = ?::uuid", id);
        assertThat(list(c, "?overdue=true")).as("due in a minute").isEmpty();
        assertThat(list(c, "")).hasSize(1);
        su.update("UPDATE lab_send_outs SET due_at = now() - interval '1 second' WHERE id = ?::uuid", id);
        assertThat(list(c, "?overdue=true")).as("one second past due").hasSize(1);
        assertThat(list(c, "?open=true&overdue=true")).hasSize(1);
        // complete it: past due but done is not overdue, and open=true hides it
        ResponseEntity<Map> done = results(c.token(), id, Map.of("results", List.of(Map.of("orderItemId", k.itemIds().get(0), "valueText", "A"), Map.of("orderItemId", k.itemIds().get(1), "valueText", "B"))));
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody()).containsEntry("status", "completed").containsEntry("overdue", false);
        assertThat(list(c, "?overdue=true")).isEmpty();
        assertThat(list(c, "?open=true")).isEmpty();
        assertThat(list(c, "")).hasSize(1);
        // another clinic's overdue manifest never shows here
        Clinic o = clinic();
        Collected ko = collected(o);
        String oid = (String) dispatch(o.token(), partner(o), ko.sampleIds()).getBody().get("manifestId");
        su.update("UPDATE lab_send_outs SET due_at = now() - interval '1 day' WHERE id = ?::uuid", oid);
        assertThat(list(c, "?overdue=true")).isEmpty();
        assertThat(list(o, "?overdue=true")).hasSize(1);
    }

    @Test
    void l8TheOldestOverdueIsStillListedWhenMoreThan100AreOpen() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c);
        String id = (String) dispatch(c.token(), p, k.sampleIds()).getBody().get("manifestId");
        su.update("UPDATE lab_send_outs SET dispatched_at = now() - interval '10 days', due_at = now() - interval '9 days' WHERE id = ?::uuid", id);
        su.update("INSERT INTO lab_send_outs (tenant_id, partner_lab_id, dispatched_by, due_at) SELECT ?, ?::uuid, ?, now() + interval '1 day' FROM generate_series(1, 100)",
                c.t().id(), p, c.owner().id());
        List<Map<String, Object>> overdue = list(c, "?overdue=true");
        assertThat(overdue.stream().map(o -> o.get("id")).toList()).as("9 days overdue, but 100 newer open send-outs exist").contains(id);
    }

    @Test
    void l9CostIsCopiedByTestCodeAndNullWhenThePartnerHasNoPrice() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c, "Priced " + SEQ.incrementAndGet(), Map.of(k.codes().get(0), 40.5));
        String id = (String) dispatch(c.token(), p, k.sampleIds()).getBody().get("manifestId");
        List<Map<String, Object>> lines = (List<Map<String, Object>>) exchange("/v1/lab/send-outs/" + id, HttpMethod.GET, authed(c.token()), Map.class).getBody().get("lines");
        assertThat(lines).hasSize(2);
        for (Map<String, Object> l : lines) {
            if (k.codes().get(0).equals(l.get("testCode"))) assertThat(((Number) l.get("cost")).doubleValue()).isEqualTo(40.5);
            else assertThat(l.get("cost")).isNull();
        }
    }
}
