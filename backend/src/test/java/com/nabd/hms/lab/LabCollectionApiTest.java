package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PHL-045: sample collection against a real seeded order: accession numbers, identity and fasting validation, order state
 * checks, the label PDF and tenant isolation of the label. The services publish the event in the same transaction; the
 * worklist status change is PHL-044's and not asserted here.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class LabCollectionApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 500_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    /** A placed order: its id and the ids of its two items. */
    private record Placed(String orderId, List<String> itemIds) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@p45.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o));
    }

    private String test(Clinic c, String code, String name) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", name, "sampleType", "serum",
                "container", "sst_gold", "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    /** Places an order of two tests for a fresh patient and visit; fastingHours null = no fasting requirement. */
    private Placed order(Clinic c, Integer fastingHours) {
        String a = test(c, "A" + SEQ.incrementAndGet(), "Test A");
        String b = test(c, "B" + SEQ.incrementAndGet(), "Test B");
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Lab Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", LocalDate.of(1980, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        String patient = (String) p.getBody().get("id");
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient,
                "doctorId", c.owner().id().toString())), Map.class);
        assertThat(q.getStatusCode().is2xxSuccessful()).as("%s", q.getBody()).isTrue();
        String entry = (String) q.getBody().get("id");

        Map<String, Object> body = new HashMap<>(Map.of("patientId", patient, "queueEntryId", entry,
                "items", List.of(Map.of("testId", a), Map.of("testId", b)), "priority", "routine", "destination", Map.of("kind", "inhouse")));
        if (fastingHours != null) body.put("fastingHours", fastingHours);
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");

        ResponseEntity<Map> l = exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
        List<Map<String, Object>> orders = (List<Map<String, Object>>) l.getBody().get("items");
        List<String> itemIds = ((List<Map<String, Object>>) orders.get(0).get("items")).stream().map(i -> (String) i.get("id")).toList();
        assertThat(itemIds).hasSize(2);
        return new Placed(orderId, itemIds);
    }

    private static Map<String, Object> collection(Integer fastingHours, Map<String, Object>... containers) {
        Map<String, Object> b = new HashMap<>(Map.of("identityCheck", Map.of("method", "name_dob"), "containers", List.of(containers),
                "collectedAt", "2026-11-24T10:00:00Z"));
        if (fastingHours != null) b.put("fastingHours", fastingHours);
        return b;
    }

    private static Map<String, Object> container(String name, String... itemIds) {
        return Map.of("container", name, "testItemIds", List.of(itemIds));
    }

    private ResponseEntity<Map> collect(String token, String orderId, Map<String, Object> body) {
        return exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<byte[]> label(String token, String accession) {
        return exchange("/v1/lab/samples/" + accession + "/label", HttpMethod.GET, authed(token), byte[].class);
    }

    @Test
    void collectCreatesOneSamplePerContainerWithUniqueAccessionsAndLinksItsItems() {
        Clinic c = clinic();
        Placed o = order(c, null);
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(null, container("EDTA", o.itemIds().get(0)), container("Plain", o.itemIds().get(1))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> samples = (List<Map<String, Object>>) r.getBody().get("samples");
        assertThat(samples).extracting(s -> s.get("container")).containsExactly("EDTA", "Plain");
        List<String> accessions = samples.stream().map(s -> (String) s.get("accession")).toList();
        assertThat(accessions).doesNotHaveDuplicates().allMatch(a -> a.matches("[0-9A-F]{3}-\\d{8}-\\d{3}"));

        // a second order the same day continues the day's sequence, so it never repeats an earlier accession
        Placed o2 = order(c, null);
        ResponseEntity<Map> r2 = collect(c.token(), o2.orderId(), collection(null, container("EDTA", o2.itemIds().get(0), o2.itemIds().get(1))));
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String acc2 = (String) ((List<Map<String, Object>>) r2.getBody().get("samples")).get(0).get("accession");
        assertThat(acc2).isNotIn(accessions);

        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ?", Integer.class, c.t().id()))).isEqualTo(3);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_sample_items WHERE tenant_id = ?", Integer.class, c.t().id()))).isEqualTo(4);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ? AND collected_by = ?",
                Integer.class, c.t().id(), c.owner().id()))).isEqualTo(3);
    }

    @Test
    void collectFlagsNonFastingWhenActualFastingIsBelowTheOrdersRequirement() {
        Clinic c = clinic();
        Placed o = order(c, 8);
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(4, container("EDTA", o.itemIds().get(0), o.itemIds().get(1))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> row = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT fasting_hours, non_fasting FROM lab_samples WHERE tenant_id = ?", c.t().id()));
        assertThat(row).containsEntry("fasting_hours", 4).containsEntry("non_fasting", true);

        Placed ok = order(c, 8);
        assertThat(collect(c.token(), ok.orderId(), collection(10, container("EDTA", ok.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ? AND non_fasting", Integer.class, c.t().id()))).isEqualTo(1);
    }

    @Test
    void collectFlagsNonFastingWhenZeroOrNoHoursAreGivenForAFastingOrder() {
        Clinic c = clinic();
        Placed zero = order(c, 8);
        assertThat(collect(c.token(), zero.orderId(), collection(0, container("EDTA", zero.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Placed none = order(c, 8);
        assertThat(collect(c.token(), none.orderId(), collection(null, container("EDTA", none.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ? AND non_fasting", Integer.class, c.t().id()))).isEqualTo(2);
    }

    @Test
    void planGroupsTestsByContainerInOrderOfDrawAndIsRefusedOnceCollected() {
        Clinic c = clinic();
        Placed o = order(c, 8);
        // V3701 seeds the draw order for tenants that existed then; a tenant created later has none, so its containers are listed last
        assertThat(((List<Map<String, Object>>) exchange("/v1/lab/orders/" + o.orderId() + "/collection-plan", HttpMethod.GET, authed(c.token()), Map.class)
                .getBody().get("containers")).get(0).get("drawSequence")).isNull();
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO lab_container_order (tenant_id, container_name, draw_sequence) VALUES (?, 'Serum Separator (SST)', 2)", c.t().id()));
        ResponseEntity<Map> p = exchange("/v1/lab/orders/" + o.orderId() + "/collection-plan", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(p.getBody().get("fastingRequiredHours")).isEqualTo(8);
        assertThat((String) p.getBody().get("patientName")).startsWith("Lab Person");
        List<Map<String, Object>> containers = (List<Map<String, Object>>) p.getBody().get("containers");
        assertThat(containers).hasSize(1);
        assertThat(containers.get(0)).containsEntry("container", "sst_gold").containsEntry("drawSequence", 2);
        assertThat(((List<Map<String, Object>>) containers.get(0).get("items")).stream().map(i -> i.get("itemId")).toList()).containsExactlyInAnyOrderElementsOf(o.itemIds());

        // the label carries initials, not the name
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(10, container("sst_gold", o.itemIds().get(0), o.itemIds().get(1))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/lab/orders/" + o.orderId() + "/collection-plan", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(collect(c.token(), o.orderId(), collection(10, container("sst_gold", o.itemIds().get(0)))).getStatusCode()).as("second collection").isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange("/v1/lab/orders/" + UUID.randomUUID() + "/collection-plan", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void anotherTenantCannotReadAnotherTenantsCollectionPlan() {
        Clinic a = clinic();
        Clinic b = clinic();
        Placed o = order(a, null);
        assertThat(exchange("/v1/lab/orders/" + o.orderId() + "/collection-plan", HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void collectRejectsInvalidIdentityFastingAndContainersWith400AndStoresNothing() {
        Clinic c = clinic();
        Placed o = order(c, null);
        String item = o.itemIds().get(0);

        Map<String, Object> noIdentity = collection(null, container("EDTA", item));
        noIdentity.remove("identityCheck");
        assertThat(collect(c.token(), o.orderId(), noIdentity).getStatusCode()).as("identity check missing").isEqualTo(HttpStatus.BAD_REQUEST);

        Map<String, Object> badMethod = collection(null, container("EDTA", item));
        badMethod.put("identityCheck", Map.of("method", "Name And DOB"));
        assertThat(collect(c.token(), o.orderId(), badMethod).getStatusCode()).as("identity method must be snake_case").isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(collect(c.token(), o.orderId(), collection(25, container("EDTA", item))).getStatusCode()).as("fasting above 24 h").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(collect(c.token(), o.orderId(), collection(-1, container("EDTA", item))).getStatusCode()).as("negative fasting").isEqualTo(HttpStatus.BAD_REQUEST);

        Map<String, Object> noContainers = collection(null);
        assertThat(collect(c.token(), o.orderId(), noContainers).getStatusCode()).as("no containers").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(collect(c.token(), o.orderId(), collection(null, container("EDTA"))).getStatusCode()).as("container with no items").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(collect(c.token(), o.orderId(), collection(null, container("EDTA", UUID.randomUUID().toString()))).getStatusCode())
                .as("item that is not on this order").isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ?", Integer.class, c.t().id()))).isZero();
    }

    @Test
    void collectFromUnknownOrderIs404AndFromCancelledOrderIs409() {
        Clinic c = clinic();
        Placed o = order(c, null);
        String item = o.itemIds().get(0);
        assertThat(collect(c.token(), UUID.randomUUID().toString(), collection(null, container("EDTA", item))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map> cancel = exchange("/v1/lab/orders/" + o.orderId() + "/cancel", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("reason", "Ordered by mistake")), Map.class);
        assertThat(cancel.getStatusCode()).as("%s", cancel.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(null, container("EDTA", item)));
        assertThat(r.getStatusCode()).as("the service answers 409 already-cancelled, not 404").isEqualTo(HttpStatus.CONFLICT);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ?", Integer.class, c.t().id()))).isZero();
    }

    @Test
    void collectNeedsTheCollectPermission() {
        Clinic c = clinic();
        Placed o = order(c, null);
        UUID role = seedRole(c.t().id(), "Lab Viewer " + SEQ.incrementAndGet(), false, new ModuleGrant("lab", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.t(), role, "v" + SEQ.incrementAndGet() + "@p45.test", phone(), false));
        assertThat(collect(viewer, o.orderId(), collection(null, container("EDTA", o.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void labelIsAPdfForACollectedSampleAndUnknownAccessionIs404() {
        Clinic c = clinic();
        Placed o = order(c, null);
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(null, container("EDTA", o.itemIds().get(0), o.itemIds().get(1))));
        String accession = (String) ((List<Map<String, Object>>) r.getBody().get("samples")).get(0).get("accession");

        ResponseEntity<byte[]> pdf = label(c.token(), accession);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pdf.getHeaders().getContentType().toString()).startsWith("application/pdf");
        assertThat(new String(pdf.getBody(), 0, 4, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF");

        assertThat(label(c.token(), "ZZZ-20000101-999").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void anotherTenantCannotReadASampleLabel() {
        Clinic a = clinic();
        Clinic b = clinic();
        Placed o = order(a, null);
        ResponseEntity<Map> r = collect(a.token(), o.orderId(), collection(null, container("EDTA", o.itemIds().get(0))));
        String accession = (String) ((List<Map<String, Object>>) r.getBody().get("samples")).get(0).get("accession");

        assertThat(label(a.token(), accession).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(label(b.token(), accession).getStatusCode()).as("tenant B sees tenant A's accession as unknown").isEqualTo(HttpStatus.NOT_FOUND);
        // and tenant B cannot collect against tenant A's order either
        assertThat(collect(b.token(), o.orderId(), collection(null, container("EDTA", o.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
