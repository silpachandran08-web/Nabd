package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-055: send-out manifests to a partner lab, in_transit tracking, result return, overdue, tenant isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl055LabSendOutApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 700_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    /** A collected order: its patient, its two item ids and the accession of each of its two samples. */
    private record Collected(String orderId, String patientId, List<String> itemIds, List<String> accessions, List<String> sampleIds) {
    }

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@p55.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o));
    }

    private String test(Clinic c, String code) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Test " + code, "sampleType", "serum",
                "container", "sst_gold", "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    /** Places an order of two tests and collects each into its own tube (two samples). */
    private Collected collected(Clinic c) {
        String a = test(c, "A" + SEQ.incrementAndGet()), b = test(c, "B" + SEQ.incrementAndGet());
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Bench Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", LocalDate.of(1980, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class);
        String patient = (String) p.getBody().get("id");
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient,
                "doctorId", c.owner().id().toString())), Map.class);
        String entry = (String) q.getBody().get("id");
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "queueEntryId", entry,
                "items", List.of(Map.of("testId", a), Map.of("testId", b)), "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        ResponseEntity<Map> l = exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
        List<String> itemIds = ((List<Map<String, Object>>) ((List<Map<String, Object>>) l.getBody().get("items")).get(0).get("items")).stream().map(i -> (String) i.get("id")).toList();
        ResponseEntity<Map> r = collect(c, orderId, itemIds);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> samples = (List<Map<String, Object>>) r.getBody().get("samples");
        return new Collected(orderId, patient, itemIds, samples.stream().map(s -> (String) s.get("accession")).toList(), samples.stream().map(s -> (String) s.get("sampleId")).toList());
    }

    private ResponseEntity<Map> collect(Clinic c, String orderId, List<String> itemIds) {
        List<Map<String, Object>> containers = new java.util.ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) containers.add(Map.of("container", i == 0 ? "EDTA" : "Plain", "testItemIds", List.of(itemIds.get(i))));
        return exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.token(), Map.of("identityCheck", Map.of("method", "name_dob"),
                "containers", containers, "collectedAt", "2026-11-24T10:00:00Z")), Map.class);
    }

    private ResponseEntity<Map> receive(Clinic c, List<String> accessions, String manifestId) {
        Map<String, Object> body = new HashMap<>(Map.of("accessions", accessions));
        if (manifestId != null) body.put("manifestId", manifestId);
        return exchange("/v1/lab/samples/receipts", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private ResponseEntity<Map> reject(Clinic c, String sampleId, String reason, String note) {
        Map<String, Object> body = new HashMap<>(Map.of("reason", reason));
        if (note != null) body.put("note", note);
        return exchange("/v1/lab/samples/" + sampleId + "/reject", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private String partner(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/lab/partner-labs", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "accreditation", "NABL", "tatMinutes", 1440,
                "costList", Map.of("X", 40))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> dispatch(Clinic c, String partnerId, List<String> sampleIds) {
        return exchange("/v1/lab/send-outs", HttpMethod.POST, authedJsonBody(c.token(), Map.of("partnerLabId", partnerId, "sampleIds", sampleIds)), Map.class);
    }

    @Test
    void dispatchPutsSamplesInTransitPrintsManifestAndTracksResultsToCompletion() {
        Clinic c = clinic();
        Collected k = collected(c);
        String p = partner(c, "Reference Lab " + SEQ.incrementAndGet());
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "dup", "tatMinutes", 10)), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/lab/partner-labs", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "dup", "tatMinutes", 10)), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<Map> d = dispatch(c, p, k.sampleIds());
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        String id = (String) d.getBody().get("manifestId");
        for (String s : k.sampleIds()) {
            assertThat(one(c, "SELECT status FROM lab_samples WHERE id = ?::uuid", String.class, s)).isEqualTo("in_transit");
        }
        assertThat(one(c, "SELECT count(*) FROM lab_sample_events WHERE to_status = 'in_transit' AND note = ?", Integer.class, "send-out " + id)).isEqualTo(2);
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.send_out.dispatched.v1' AND envelope->'data'->>'manifestId' = ?",
                Integer.class, c.t().id(), id)).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.send_out.dispatch'", Integer.class)).isEqualTo(1);

        // the manifest lists every test with its accession
        Map<String, Object> m = exchange("/v1/lab/send-outs/" + id, HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(m).containsEntry("status", "dispatched").containsEntry("overdue", false);
        List<Map<String, Object>> lines = (List<Map<String, Object>>) m.get("lines");
        assertThat(lines).hasSize(2).allMatch(l -> "in_transit".equals(l.get("status")));
        assertThat(lines.stream().map(l -> (String) l.get("accession")).toList()).containsExactlyInAnyOrderElementsOf(k.accessions());

        // a sample cannot be sent twice
        assertThat(dispatch(c, p, k.sampleIds().subList(0, 1)).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // overdue: past dispatch + the partner's TAT and not completed
        assertThat(((List<?>) exchange("/v1/lab/send-outs?overdue=true", HttpMethod.GET, authed(c.token()), List.class).getBody())).isEmpty();
        su.update("UPDATE lab_send_outs SET due_at = now() - interval '1 hour' WHERE id = ?::uuid", id);
        List<Map<String, Object>> overdue = exchange("/v1/lab/send-outs?overdue=true", HttpMethod.GET, authed(c.token()), List.class).getBody();
        assertThat(overdue).hasSize(1).first().satisfies(o -> assertThat(o).containsEntry("overdue", true).containsEntry("id", id));

        // a PDF for the first test: partial; typed value for the second: completed
        ResponseEntity<Map> r1 = exchange("/v1/lab/send-outs/" + id + "/results", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("documentId", UUID.randomUUID().toString(), "orderItemIds", List.of(k.itemIds().get(0)))), Map.class);
        assertThat(r1.getStatusCode()).as("%s", r1.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r1.getBody()).containsEntry("status", "partial");
        ResponseEntity<Map> bad = exchange("/v1/lab/send-outs/" + id + "/results", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("orderItemIds", List.of(UUID.randomUUID().toString()), "documentId", UUID.randomUUID().toString())), Map.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> r2 = exchange("/v1/lab/send-outs/" + id + "/results", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("results", List.of(Map.of("orderItemId", k.itemIds().get(1), "valueText", "Positive")))), Map.class);
        assertThat(r2.getStatusCode()).as("%s", r2.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r2.getBody()).containsEntry("status", "completed");
        assertThat(one(c, "SELECT count(*) FROM lab_results WHERE order_item_id = ?::uuid", Integer.class, k.itemIds().get(1))).isEqualTo(1);
        assertThat(((List<?>) exchange("/v1/lab/send-outs?overdue=true", HttpMethod.GET, authed(c.token()), List.class).getBody())).isEmpty();
    }

    @Test
    void sendOutsAreTenantIsolatedAndNeedAKnownPartnerAndSample() {
        Clinic a = clinic(), b = clinic();
        Collected k = collected(a);
        String pa = partner(a, "A partner"), pb = partner(b, "B partner");
        assertThat(dispatch(a, pb, k.sampleIds()).getStatusCode()).as("another clinic's partner").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(dispatch(b, pb, k.sampleIds()).getStatusCode()).as("another clinic's sample").isEqualTo(HttpStatus.NOT_FOUND);
        String id = (String) dispatch(a, pa, k.sampleIds()).getBody().get("manifestId");
        assertThat(exchange("/v1/lab/send-outs/" + id, HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/send-outs/" + id + "/results", HttpMethod.POST, authedJsonBody(b.token(), Map.of("documentId", UUID.randomUUID().toString(),
                "orderItemIds", List.of(k.itemIds().get(0)))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(((List<?>) exchange("/v1/lab/send-outs", HttpMethod.GET, authed(b.token()), List.class).getBody())).isEmpty();
        assertThat(((List<?>) exchange("/v1/lab/partner-labs", HttpMethod.GET, authed(b.token()), List.class).getBody())).hasSize(1);
        // RLS itself: A's rows are invisible from B's session
        assertThat(one(b, "SELECT count(*) FROM lab_send_outs", Integer.class)).isZero();
        assertThat(one(b, "SELECT count(*) FROM lab_send_out_lines", Integer.class)).isZero();
    }
}
