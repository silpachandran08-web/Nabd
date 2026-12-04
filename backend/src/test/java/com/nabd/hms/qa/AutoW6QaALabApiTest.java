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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 6 QA-A, PHL-046: permissions, validation, replay, concurrency, isolation, PHI. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW6QaALabApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 300_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, SeededStaff owner, String token, String doctorToken, String noLabToken) {
    }

    private record Collected(String orderId, String patientId, String patientName, List<String> itemIds, List<String> accessions, List<String> sampleIds) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] full = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, full), "o" + SEQ.incrementAndGet() + "@w6a.test", phone(), false);
        ModuleGrant[] doc = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? new ModuleGrant("lab", true, true, false, false, false, false, false) : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff d = seedStaff(t, seedRole(t.id(), "Doctor", true, doc), "d" + SEQ.incrementAndGet() + "@w6a.test", phone(), false);
        SeededStaff n = seedStaff(t, seedRole(t.id(), "Reception", false, new ModuleGrant("patients", true, true, true, false, false, false, false)), "n" + SEQ.incrementAndGet() + "@w6a.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o), loginAndGetAccessToken(d), loginAndGetAccessToken(n));
    }

    private String test(Clinic c, String code) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Test " + code, "sampleType", "serum",
                "container", "sst_gold", "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private Collected collected(Clinic c) {
        String a = test(c, "QA" + SEQ.incrementAndGet()), b = test(c, "QB" + SEQ.incrementAndGet());
        String name = "Zorbaxa Quillen" + SEQ.incrementAndGet();
        String ph = phone();
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "phone", ph,
                "dob", LocalDate.of(1980, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.owner().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "queueEntryId", entry,
                "items", List.of(Map.of("testId", a), Map.of("testId", b)), "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        ResponseEntity<Map> l = exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
        List<String> itemIds = ((List<Map<String, Object>>) ((List<Map<String, Object>>) l.getBody().get("items")).get(0).get("items")).stream().map(i -> (String) i.get("id")).toList();
        List<Map<String, Object>> containers = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) containers.add(Map.of("container", i == 0 ? "EDTA" : "Plain", "testItemIds", List.of(itemIds.get(i))));
        ResponseEntity<Map> r = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.token(), Map.of("identityCheck", Map.of("method", "name_dob"),
                "containers", containers, "collectedAt", "2026-11-24T10:00:00Z")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> samples = (List<Map<String, Object>>) r.getBody().get("samples");
        return new Collected(orderId, patient, name, itemIds, samples.stream().map(s -> (String) s.get("accession")).toList(), samples.stream().map(s -> (String) s.get("sampleId")).toList());
    }

    private ResponseEntity<Map> post(String token, String path, Object body, String key) {
        return exchange(path, HttpMethod.POST, key == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "Idempotency-Key", key, body), Map.class);
    }

    private ResponseEntity<Map> receive(String token, List<String> acc, String manifest, String key) {
        Map<String, Object> b = new HashMap<>(Map.of("accessions", acc));
        if (manifest != null) b.put("manifestId", manifest);
        return post(token, "/v1/lab/samples/receipts", b, key);
    }

    private ResponseEntity<Map> reject(String token, String sample, String reason, String key) {
        return post(token, "/v1/lab/samples/" + sample + "/reject", Map.of("reason", reason), key);
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private void template(Clinic c, boolean consent, Collected k) {
        inTenantTx(c.t().id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'lab_recollect', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, please visit us again.', 1, 'approved')
                """, c.t().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        if (consent) inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", c.t().id(), k.patientId()));
    }

    @Test
    void l1_l2_permissionsAbsentGive403And401AndChangeNothing() {
        Clinic c = clinic();
        Collected k = collected(c);
        for (String tok : List.of(c.doctorToken(), c.noLabToken())) {
            assertThat(receive(tok, List.of(k.accessions().get(0)), null, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(post(tok, "/v1/lab/manifests", Map.of("fromLocation", "X", "accessions", List.of(k.accessions().get(0))), null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(reject(tok, k.sampleIds().get(0), "clotted", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/lab/recollection-tasks", HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/lab/manifests", HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange("/v1/lab/samples/" + k.sampleIds().get(0) + "/events", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).as("lab:view reads the timeline").isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/lab/samples/" + k.sampleIds().get(0) + "/events", HttpMethod.GET, authed(c.noLabToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(one(c, "SELECT status FROM lab_samples WHERE id = ?::uuid", String.class, k.sampleIds().get(0))).isEqualTo("collected");
        assertThat(one(c, "SELECT count(*) FROM lab_sample_events WHERE sample_id = ?::uuid", Integer.class, k.sampleIds().get(0))).isEqualTo(1);

        assertThat(exchange("/v1/lab/samples/receipts", HttpMethod.POST, jsonBody(Map.of("accessions", List.of("A"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/lab/samples/" + k.sampleIds().get(0) + "/reject", HttpMethod.POST, jsonBody(Map.of("reason", "clotted")), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/lab/samples/" + k.sampleIds().get(0) + "/events", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void l3_l11_l12_validationIs4xxNever500AndBoundariesHold() {
        Clinic c = clinic();
        Collected k = collected(c);
        String t = c.token();
        String uuid = UUID.randomUUID().toString();
        assertThat(receive(t, List.of(), null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(receive(t, List.of("  "), null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(receive(t, java.util.Collections.nCopies(201, "X"), null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(receive(t, List.of("X".repeat(65)), null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/samples/receipts", HttpMethod.POST, authedJsonBody(t, Map.of("accessions", List.of("A"), "manifestId", "not-a-uuid")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/lab/samples/receipts", HttpMethod.POST, authed(t), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/lab/samples/receipts", HttpMethod.POST, authedJsonBody(t, "{not json"), Map.class).getStatusCode().is4xxClientError()).isTrue();

        List<String> two = new ArrayList<>();
        for (int i = 0; i < 200; i++) two.add("NOPE-" + i);
        ResponseEntity<Map> max = receive(t, two, null, null);
        assertThat(max.getStatusCode()).as("exactly 200 accepted").isEqualTo(HttpStatus.OK);
        assertThat((List<?>) max.getBody().get("unknown")).hasSize(200);
        assertThat(receive(t, List.of("Y".repeat(64)), null, null).getStatusCode()).as("64 chars accepted").isEqualTo(HttpStatus.OK);

        assertThat(reject(t, k.sampleIds().get(0), "bogus", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(t, "/v1/lab/samples/" + k.sampleIds().get(0) + "/reject", new HashMap<>(), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(t, "/v1/lab/samples/" + k.sampleIds().get(0) + "/reject", Map.of("reason", "other", "note", "n".repeat(501)), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(t, "/v1/lab/samples/" + k.sampleIds().get(0) + "/reject", Map.of("reason", "other", "note", "   "), null).getStatusCode()).as("blank note for other").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(t, "/v1/lab/samples/not-a-uuid/reject", Map.of("reason", "clotted"), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reject(t, uuid, "clotted", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/samples/" + uuid + "/events", HttpMethod.GET, authed(t), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/lab/recollection-tasks?status=bogus", HttpMethod.GET, authed(t), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(t, "/v1/lab/manifests", Map.of("accessions", List.of(k.accessions().get(0))), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(t, "/v1/lab/manifests", Map.of("fromLocation", "C", "accessions", List.of("NOPE-1")), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(one(c, "SELECT status FROM lab_samples WHERE id = ?::uuid", String.class, k.sampleIds().get(0))).as("every refusal left the sample alone").isEqualTo("collected");

        // a rejected sample cannot be put on a manifest
        assertThat(reject(t, k.sampleIds().get(0), "clotted", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(t, "/v1/lab/manifests", Map.of("fromLocation", "C", "accessions", List.of(k.accessions().get(0))), null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void l4_l6_replayWithSameKeyReturnsSameResultAndSecondRejectKeepsFirstReason() {
        Clinic c = clinic();
        Collected k = collected(c);
        String t = c.token();
        ResponseEntity<Map> m1 = post(t, "/v1/lab/manifests", Map.of("fromLocation", "Centre 9", "accessions", List.of(k.accessions().get(0))), UUID.randomUUID().toString());
        assertThat(m1.getStatusCode()).as("%s", m1.getBody()).isEqualTo(HttpStatus.CREATED);
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> a = post(t, "/v1/lab/manifests", Map.of("fromLocation", "Centre 8", "accessions", List.of(k.accessions().get(1))), key);
        ResponseEntity<Map> b = post(t, "/v1/lab/manifests", Map.of("fromLocation", "Centre 8", "accessions", List.of(k.accessions().get(1))), key);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).as("replay must not 409 (sample already in transit)").isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("id")).isEqualTo(a.getBody().get("id"));
        assertThat(one(c, "SELECT count(*) FROM lab_transfer_manifests", Integer.class)).isEqualTo(2);

        String rk = UUID.randomUUID().toString();
        assertThat(receive(t, List.of(k.accessions().get(0)), null, rk).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(receive(t, List.of(k.accessions().get(0)), null, rk).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT count(*) FROM lab_sample_events WHERE sample_id = ?::uuid AND to_status = 'received'", Integer.class, k.sampleIds().get(0))).isEqualTo(1);

        String jk = UUID.randomUUID().toString();
        ResponseEntity<Map> r1 = reject(t, k.sampleIds().get(0), "haemolysed", jk);
        ResponseEntity<Map> r2 = reject(t, k.sampleIds().get(0), "haemolysed", jk);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r2.getBody()).isEqualTo(r1.getBody());
        ResponseEntity<Map> r3 = reject(t, k.sampleIds().get(0), "clotted", null);
        assertThat(r3.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r3.getBody().get("recollectionTaskId")).isEqualTo(r1.getBody().get("recollectionTaskId"));
        assertThat(one(c, "SELECT count(*) FROM lab_recollection_tasks WHERE sample_id = ?::uuid", Integer.class, k.sampleIds().get(0))).isEqualTo(1);
        assertThat(one(c, "SELECT reason FROM lab_recollection_tasks WHERE sample_id = ?::uuid", String.class, k.sampleIds().get(0))).isEqualTo("haemolysed");
        assertThat(one(c, "SELECT rejection_reason FROM lab_samples WHERE id = ?::uuid", String.class, k.sampleIds().get(0))).isEqualTo("haemolysed");
    }

    @Test
    void l5_parallelRejectsAndReceiptsHaveOneEffect() throws Exception {
        Clinic c = clinic();
        Collected k = collected(c);
        ExecutorService ex = Executors.newFixedThreadPool(4);
        try {
            List<Callable<ResponseEntity<Map>>> rej = new ArrayList<>();
            for (int i = 0; i < 4; i++) rej.add(() -> reject(c.token(), k.sampleIds().get(0), "haemolysed", null));
            java.util.Set<String> tasks = new java.util.HashSet<>();
            for (Future<ResponseEntity<Map>> f : ex.invokeAll(rej)) {
                ResponseEntity<Map> r = f.get();
                assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
                tasks.add((String) r.getBody().get("recollectionTaskId"));
            }
            assertThat(tasks).hasSize(1);
            assertThat(one(c, "SELECT count(*) FROM lab_sample_events WHERE sample_id = ?::uuid AND to_status = 'rejected'", Integer.class, k.sampleIds().get(0))).isEqualTo(1);
            assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'lab.sample.rejected.v1'", Integer.class)).isEqualTo(1);
            assertThat(one(c, "SELECT count(*) FROM audit_log WHERE action = 'lab.sample.reject'", Integer.class)).isEqualTo(1);

            List<Callable<ResponseEntity<Map>>> rec = new ArrayList<>();
            for (int i = 0; i < 4; i++) rec.add(() -> receive(c.token(), List.of(k.accessions().get(1)), null, null));
            for (Future<ResponseEntity<Map>> f : ex.invokeAll(rec)) assertThat(f.get().getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(one(c, "SELECT count(*) FROM lab_sample_events WHERE sample_id = ?::uuid AND to_status = 'received'", Integer.class, k.sampleIds().get(1))).isEqualTo(1);
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    void l7_otherClinicCannotUseOrSeeThisClinicsManifestsTasksOrAccessions() {
        Clinic c = clinic();
        Clinic other = clinic();
        Collected k = collected(c);
        ResponseEntity<Map> m = post(c.token(), "/v1/lab/manifests", Map.of("fromLocation", "C1", "accessions", List.of(k.accessions().get(0))), null);
        String manifest = (String) m.getBody().get("id");
        assertThat(reject(c.token(), k.sampleIds().get(1), "clotted", null).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(receive(other.token(), List.of(k.accessions().get(0)), manifest, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(other.token(), "/v1/lab/manifests", Map.of("fromLocation", "C2", "accessions", List.of(k.accessions().get(1))), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((List<?>) exchange("/v1/lab/manifests", HttpMethod.GET, authed(other.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat((List<?>) exchange("/v1/lab/recollection-tasks", HttpMethod.GET, authed(other.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/lab/samples/" + k.accessions().get(0) + "/events", HttpMethod.GET, authed(other.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(one(c, "SELECT status FROM lab_samples WHERE id = ?::uuid", String.class, k.sampleIds().get(0))).isEqualTo("in_transit");
        assertThat(((List<?>) exchange("/v1/lab/manifests", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items"))).hasSize(1);
    }

    @Test
    void l8_l9_noMessagingConsentIsBlockedAndNoPhiInAuditOrEvent() {
        Clinic c = clinic();
        Collected k = collected(c);
        template(c, false, k);
        ResponseEntity<Map> r = reject(c.token(), k.sampleIds().get(0), "mislabelled", null);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("patientNotice", "blocked");
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'comms.notification.requested.v1'", Integer.class)).as("nothing sent without consent").isZero();

        assertThat(receive(c.token(), List.of(k.accessions().get(1)), null, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        String first = k.patientName().split(" ")[0];
        String hay = one(c, "SELECT coalesce(string_agg(coalesce(after::text,'') || coalesce(before::text,''), ' '), '') FROM audit_log WHERE action LIKE 'lab.%'", String.class)
                + one(c, "SELECT coalesce(string_agg(envelope::text, ' '), '') FROM outbox_cloudevents WHERE envelope->>'type' LIKE 'lab.%'", String.class);
        assertThat(hay).isNotBlank().doesNotContain(first).doesNotContain(k.patientName()).doesNotContain("+9193");
    }

    @Test
    void l10_manifestClosesWhenTheRestIsRejected() {
        Clinic c = clinic();
        Collected k = collected(c);
        String m = (String) post(c.token(), "/v1/lab/manifests", Map.of("fromLocation", "C3", "toLocation", "Main lab", "accessions", k.accessions()), null).getBody().get("id");
        ResponseEntity<Map> r1 = receive(c.token(), List.of(k.accessions().get(0)), m, null);
        assertThat((List<String>) r1.getBody().get("missing")).containsExactly(k.accessions().get(1));
        assertThat(reject(c.token(), k.sampleIds().get(1), "insufficient", null).getStatusCode()).as("reject straight from in_transit").isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r2 = receive(c.token(), List.of(k.accessions().get(0)), m, null);
        assertThat((List<String>) r2.getBody().get("missing")).isEmpty();
        assertThat(one(c, "SELECT received_at IS NOT NULL FROM lab_transfer_manifests WHERE id = ?::uuid", Boolean.class, m)).isTrue();
    }
}
