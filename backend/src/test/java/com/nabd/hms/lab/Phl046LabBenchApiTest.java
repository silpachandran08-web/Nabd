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

/** PHL-046: bench receipt, manifests, rejection with recollection, the append-only timeline, tenant isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl046LabBenchApiTest extends ApiTestBase {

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
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@p46.test", phone(), false);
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

    private List<String> statuses(Clinic c, String sampleId) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT to_status FROM lab_sample_events WHERE sample_id = ?::uuid ORDER BY at, id", String.class, sampleId));
    }

    @Test
    void benchReceiveMarksSamplesReceivedWithUserAndTimeAndIsRepeatSafe() {
        Clinic c = clinic();
        Collected k = collected(c);
        assertThat(statuses(c, k.sampleIds().get(0))).containsExactly("collected");

        String typed = " " + k.accessions().get(0).toLowerCase() + " ";
        ResponseEntity<Map> r = receive(c, List.of(typed, "NOPE-00000000-999"), null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List<String>) r.getBody().get("received")).containsExactly(k.accessions().get(0));
        assertThat((List<String>) r.getBody().get("unknown")).containsExactly("NOPE-00000000-999");
        Map<String, Object> row = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT status, received_by, received_at FROM lab_samples WHERE id = ?::uuid", k.sampleIds().get(0)));
        assertThat(row).containsEntry("status", "received").containsEntry("received_by", c.owner().id());
        assertThat(row.get("received_at")).isNotNull();
        assertThat(statuses(c, k.sampleIds().get(0))).containsExactly("collected", "received");

        // a repeated scan: still reported received, no second event
        assertThat((List<String>) receive(c, List.of(k.accessions().get(0)), null).getBody().get("received")).containsExactly(k.accessions().get(0));
        assertThat(statuses(c, k.sampleIds().get(0))).hasSize(2);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.sample.receive'", Integer.class)).isEqualTo(2);
    }

    @Test
    void manifestOfSamplesReconcilesReceivedAndMissing() {
        Clinic c = clinic();
        Collected k1 = collected(c), k2 = collected(c);
        List<String> all = new java.util.ArrayList<>(k1.accessions());
        all.addAll(k2.accessions());
        ResponseEntity<Map> m = exchange("/v1/lab/manifests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("fromLocation", "Centre 3", "accessions", all)), Map.class);
        assertThat(m.getStatusCode()).as("%s", m.getBody()).isEqualTo(HttpStatus.CREATED);
        String manifestId = (String) m.getBody().get("id");
        assertThat(statuses(c, k1.sampleIds().get(0))).containsExactly("collected", "in_transit");
        // a sample already on a manifest cannot go on another
        assertThat(exchange("/v1/lab/manifests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("fromLocation", "Centre 4", "accessions", List.of(all.get(0)))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<Map> r = receive(c, all.subList(0, 3), manifestId);
        assertThat((List<String>) r.getBody().get("received")).hasSize(3);
        assertThat((List<String>) r.getBody().get("missing")).containsExactly(all.get(3));
        assertThat(one(c, "SELECT received_at IS NULL FROM lab_transfer_manifests WHERE id = ?::uuid", Boolean.class, manifestId)).isTrue();

        ResponseEntity<Map> last = receive(c, List.of(all.get(3)), manifestId);
        assertThat((List<String>) last.getBody().get("missing")).isEmpty();
        assertThat(one(c, "SELECT received_at IS NOT NULL FROM lab_transfer_manifests WHERE id = ?::uuid", Boolean.class, manifestId)).isTrue();
        assertThat(receive(c, List.of(all.get(0)), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void rejectReopensTheTestsOpensARecollectionTaskAndRecollectionClosesIt() {
        Clinic c = clinic();
        Collected k = collected(c);
        inTenantTx(c.t().id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'lab_recollect', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, please visit the clinic again so we can repeat a sample. Thank you.', 1, 'approved')
                """, c.t().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?, ?::uuid, 'messaging', NULL)", c.t().id(), k.patientId()));

        assertThat(receive(c, List.of(k.accessions().get(0)), null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reject(c, k.sampleIds().get(0), "other", null).getStatusCode()).as("other needs a note").isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> r = reject(c, k.sampleIds().get(0), "haemolysed", null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        String task = (String) r.getBody().get("recollectionTaskId");
        assertThat(r.getBody()).containsEntry("patientNotice", "requested");
        assertThat(statuses(c, k.sampleIds().get(0))).containsExactly("collected", "received", "rejected");
        assertThat(one(c, "SELECT status FROM lab_samples WHERE id = ?::uuid", String.class, k.sampleIds().get(0))).isEqualTo("rejected");
        assertThat(one(c, "SELECT status FROM lab_order_items WHERE id = ?::uuid", String.class, k.itemIds().get(0))).isEqualTo("ordered");
        assertThat(one(c, "SELECT status FROM lab_order_items WHERE id = ?::uuid", String.class, k.itemIds().get(1))).isEqualTo("collected");
        assertThat(one(c, "SELECT status FROM lab_orders WHERE id = ?::uuid", String.class, k.orderId())).isEqualTo("partially_collected");
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE purpose = 'lab_recollect'", Integer.class)).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'lab.sample.rejected.v1' AND envelope->'data'->>'reason' = 'haemolysed'", Integer.class)).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.sample.reject'", Integer.class)).isEqualTo(1);

        // the desk sees the task; a repeated reject returns the same one and changes nothing more
        ResponseEntity<Map> tasks = exchange("/v1/lab/recollection-tasks", HttpMethod.GET, authed(c.token()), Map.class);
        List<Map<String, Object>> items = (List<Map<String, Object>>) tasks.getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("id", task).containsEntry("accession", k.accessions().get(0)).containsEntry("reason", "haemolysed");
        assertThat(reject(c, k.sampleIds().get(0), "haemolysed", null).getBody()).containsEntry("recollectionTaskId", task);
        assertThat(statuses(c, k.sampleIds().get(0))).hasSize(3);

        // the rejected tube cannot be received again; recollecting the one test it covered closes the task and the order is whole again
        assertThat((List<String>) receive(c, List.of(k.accessions().get(0)), null).getBody().get("notReceivable")).containsExactly(k.accessions().get(0));
        ResponseEntity<Map> plan = exchange("/v1/lab/orders/" + k.orderId() + "/collection-plan", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(plan.getStatusCode()).as("%s", plan.getBody()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map<String, Object>>) plan.getBody().get("containers")).hasSize(1);
        assertThat(collect(c, k.orderId(), List.of(k.itemIds().get(0))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT status FROM lab_recollection_tasks WHERE id = ?::uuid", String.class, task)).isEqualTo("done");
        assertThat(one(c, "SELECT status FROM lab_orders WHERE id = ?::uuid", String.class, k.orderId())).isEqualTo("collected");
        assertThat((List<?>) exchange("/v1/lab/recollection-tasks", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items")).isEmpty();
    }

    @Test
    void rejectWithoutATemplateStillRejectsAndSaysNothingWasSent() {
        Clinic c = clinic();
        Collected k = collected(c);
        ResponseEntity<Map> r = reject(c, k.sampleIds().get(1), "clotted", null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("patientNotice", "template_missing");
    }

    @Test
    void aProcessedSampleCannotBeRejectedAndTheTimelineIsAppendOnlyAndTenantIsolated() {
        Clinic c = clinic();
        Collected k = collected(c);
        su.update("UPDATE lab_samples SET status = 'processed' WHERE id = ?::uuid", k.sampleIds().get(0));
        ResponseEntity<Map> r = reject(c, k.sampleIds().get(0), "clotted", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody().get("type"))).endsWith("already-processed");

        ResponseEntity<Map> tl = exchange("/v1/lab/samples/" + k.sampleIds().get(1) + "/events", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(tl.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> ev = (List<Map<String, Object>>) tl.getBody().get("events");
        assertThat(ev).hasSize(1);
        assertThat(ev.get(0)).containsEntry("toStatus", "collected").containsEntry("actorId", c.owner().id().toString());
        assertThat(ev.get(0).get("actorName")).isNotNull();

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> su.update("UPDATE lab_sample_events SET note = 'x' WHERE sample_id = ?::uuid", k.sampleIds().get(1))))
                .hasMessageContaining("append-only");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> su.update("DELETE FROM lab_sample_events WHERE sample_id = ?::uuid", k.sampleIds().get(1))))
                .hasMessageContaining("append-only");

        Clinic other = clinic();
        assertThat((List<String>) receive(other, List.of(k.accessions().get(1)), null).getBody().get("unknown")).containsExactly(k.accessions().get(1));
        assertThat(reject(other, k.sampleIds().get(1), "clotted", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/samples/" + k.sampleIds().get(1) + "/events", HttpMethod.GET, authed(other.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
