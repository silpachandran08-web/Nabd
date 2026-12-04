package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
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

/** Wave 4 QA-B: PHL-044/045 gaps (permission, races, duplicates, partial collection, label PHI, audit). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW4QaBLabCollectionApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 100_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private record Placed(String orderId, String patientName, List<String> itemIds) {
    }

    private String phone() {
        return "+9192" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] grants = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, grants), "o" + SEQ.incrementAndGet() + "@qab.test", phone(), false);
        return new Clinic(t, o, loginAndGetAccessToken(o));
    }

    private String test(Clinic c, String code, String container) {
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", code, "name", "Test " + code, "sampleType", "serum",
                "container", container, "volumeMl", 3, "unit", "mg/dL", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private Placed order(Clinic c, Integer fastingHours) {
        String a = test(c, "A" + SEQ.incrementAndGet(), "sst_gold");
        String b = test(c, "B" + SEQ.incrementAndGet(), "edta_lavender");
        String name = "Zainab Qureshi" + SEQ.incrementAndGet();
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name,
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
        return new Placed(orderId, name, itemIds(c, orderId, entry));
    }

    private final Map<String, String> entryOf = new HashMap<>();

    private List<String> itemIds(Clinic c, String orderId, String entry) {
        entryOf.put(orderId, entry);
        return ((List<Map<String, Object>>) orderView(c, orderId).get("items")).stream().map(i -> (String) i.get("id")).toList();
    }

    private Map<String, Object> orderView(Clinic c, String orderId) {
        ResponseEntity<Map> l = exchange("/v1/lab/orders?queueEntryId=" + entryOf.get(orderId), HttpMethod.GET, authed(c.token()), Map.class);
        List<Map<String, Object>> orders = (List<Map<String, Object>>) l.getBody().get("items");
        return orders.stream().filter(o -> orderId.equals(String.valueOf(o.getOrDefault("id", o.get("orderId"))))).findFirst().orElse(orders.get(0));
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

    private ResponseEntity<Map> plan(String token, String orderId) {
        return exchange("/v1/lab/orders/" + orderId + "/collection-plan", HttpMethod.GET, token == null ? new HttpEntity<>(new HttpHeaders()) : authed(token), Map.class);
    }

    private int samples(Clinic c) {
        return su.queryForObject("SELECT count(*) FROM lab_samples WHERE tenant_id = ?", Integer.class, c.t().id());
    }

    // L01, L03, L04
    @Test
    void planHappyPathAnonymousAndBadIds() {
        Clinic c = clinic();
        Placed o = order(c, 8);
        ResponseEntity<Map> p = plan(c.token(), o.orderId());
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(p.getBody().get("fastingRequiredHours")).isEqualTo(8);
        assertThat(((List<?>) p.getBody().get("containers")).size()).isEqualTo(2);
        assertThat(plan(null, o.orderId()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(plan(c.token(), "not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(plan(c.token(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Clinic other = clinic();
        assertThat(plan(other.token(), o.orderId()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // L02
    @Test
    void labViewerCannotPlanCollectOrPrintALabel() {
        Clinic c = clinic();
        Placed o = order(c, null);
        UUID role = seedRole(c.t().id(), "Lab Viewer " + SEQ.incrementAndGet(), false, new ModuleGrant("lab", true, false, false, false, false, false, false));
        String v = loginAndGetAccessToken(seedStaff(c.t(), role, "v" + SEQ.incrementAndGet() + "@qab.test", phone(), false));
        assertThat(plan(v, o.orderId()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(collect(v, o.orderId(), collection(null, container("sst_gold", o.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/samples/ABC-20260101-001/label", HttpMethod.GET, authed(v), byte[].class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(samples(c)).isZero();
    }

    // L05, L06
    @Test
    void collectMovesOrderAndItemsToCollectedAndASecondCollectIs409() {
        Clinic c = clinic();
        Placed o = order(c, null);
        assertThat(collect(c.token(), o.orderId(), collection(null, container("sst_gold", o.itemIds().get(0)), container("edta_lavender", o.itemIds().get(1)))).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(su.queryForObject("SELECT status FROM lab_orders WHERE id = ?", String.class, UUID.fromString(o.orderId()))).isEqualTo("collected");
        assertThat(su.queryForList("SELECT status FROM lab_order_items WHERE order_id = ?", String.class, UUID.fromString(o.orderId()))).containsOnly("collected");
        assertThat(String.valueOf(orderView(c, o.orderId()).get("status"))).isEqualTo("collected");
        int before = samples(c);
        assertThat(collect(c.token(), o.orderId(), collection(null, container("sst_gold", o.itemIds().get(0)))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(samples(c)).isEqualTo(before);
    }

    // L07
    @Test
    void twoParallelCollectsOfOneOrderYieldOneSampleSet() throws Exception {
        Clinic c = clinic();
        Placed o = order(c, null);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> jobs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                jobs.add(() -> collect(c.token(), o.orderId(), collection(null, container("sst_gold", o.itemIds().get(0)), container("edta_lavender", o.itemIds().get(1))))
                        .getStatusCode().value());
            }
            List<Integer> codes = new ArrayList<>();
            for (Future<Integer> f : ex.invokeAll(jobs)) codes.add(f.get());
            assertThat(codes).as("status codes of two parallel collects").containsExactlyInAnyOrder(201, 409);
            assertThat(samples(c)).as("samples created").isEqualTo(2);
        } finally {
            ex.shutdownNow();
        }
    }

    // L08
    @Test
    void fastingBoundary() {
        Clinic c = clinic();
        Placed eq = order(c, 8);
        collect(c.token(), eq.orderId(), collection(8, container("sst_gold", eq.itemIds().get(0))));
        Placed lt = order(c, 8);
        collect(c.token(), lt.orderId(), collection(7, container("sst_gold", lt.itemIds().get(0))));
        Placed none = order(c, null);
        collect(c.token(), none.orderId(), collection(null, container("sst_gold", none.itemIds().get(0))));
        assertThat(su.queryForObject("SELECT non_fasting FROM lab_samples WHERE order_id = ?", Boolean.class, UUID.fromString(eq.orderId()))).as("8 of 8").isFalse();
        assertThat(su.queryForObject("SELECT non_fasting FROM lab_samples WHERE order_id = ?", Boolean.class, UUID.fromString(lt.orderId()))).as("7 of 8").isTrue();
        assertThat(su.queryForObject("SELECT non_fasting FROM lab_samples WHERE order_id = ?", Boolean.class, UUID.fromString(none.orderId()))).as("no requirement").isFalse();
    }

    // L09
    @Test
    void duplicateItemsAreRefusedNotA500AndLeaveNothingBehind() {
        Clinic c = clinic();
        Placed o = order(c, null);
        String a = o.itemIds().get(0), b = o.itemIds().get(1);
        int s1 = collect(c.token(), o.orderId(), collection(null, container("sst_gold", a, a), container("edta_lavender", b))).getStatusCode().value();
        assertThat(s1).as("same item twice in one container").isBetween(400, 409);
        int s2 = collect(c.token(), o.orderId(), collection(null, container("sst_gold", a), container("edta_lavender", a, b))).getStatusCode().value();
        assertThat(s2).as("same item in two containers").isBetween(400, 409);
        assertThat(samples(c)).as("no samples after refusals").isZero();
        assertThat(su.queryForObject("SELECT status FROM lab_orders WHERE id = ?", String.class, UUID.fromString(o.orderId()))).isEqualTo("ordered");
    }

    // L10
    @Test
    void collectingOnlySomeItemsDoesNotMarkTheOtherItemsCollectedWithoutASample() {
        Clinic c = clinic();
        Placed o = order(c, null);
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(null, container("sst_gold", o.itemIds().get(0))));
        if (r.getStatusCode().is2xxSuccessful()) {
            Integer itemsWithoutSample = su.queryForObject("SELECT count(*) FROM lab_order_items i WHERE i.order_id = ? AND i.status = 'collected' "
                    + "AND NOT EXISTS (SELECT 1 FROM lab_sample_items si WHERE si.order_item_id = i.id)", Integer.class, UUID.fromString(o.orderId()));
            assertThat(itemsWithoutSample).as("items marked collected that no sample covers").isZero();
        } else {
            assertThat(r.getStatusCode().value()).isBetween(400, 409);
        }
    }

    // L11
    @Test
    void blankAndOversizedContainerNamesAre400() {
        Clinic c = clinic();
        Placed o = order(c, null);
        String a = o.itemIds().get(0);
        assertThat(collect(c.token(), o.orderId(), collection(null, container("", a))).getStatusCode().value()).as("blank container").isEqualTo(400);
        assertThat(collect(c.token(), o.orderId(), collection(null, container("x".repeat(300), a))).getStatusCode().value()).as("300 char container").isBetween(400, 422);
        assertThat(samples(c)).isZero();
    }

    // L12, L14
    @Test
    void labelCarriesInitialsOnlyAndPlanReadAndCollectAreAudited() throws Exception {
        Clinic c = clinic();
        Placed o = order(c, null);
        assertThat(plan(c.token(), o.orderId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = collect(c.token(), o.orderId(), collection(null, container("sst_gold", o.itemIds().get(0)), container("edta_lavender", o.itemIds().get(1))));
        String accession = (String) ((List<Map<String, Object>>) r.getBody().get("samples")).get(0).get("accession");
        byte[] pdf = exchange("/v1/lab/samples/" + accession + "/label", HttpMethod.GET, authed(c.token()), byte[].class).getBody();
        String text = new String(pdf, StandardCharsets.ISO_8859_1);
        assertThat(text).contains("ZQ");
        assertThat(text).doesNotContain("Zainab").doesNotContain("Qureshi");
        String mrn = su.queryForObject("SELECT mrn FROM patients WHERE tenant_id = ? AND name = ?", String.class, c.t().id(), o.patientName());
        if (mrn != null) assertThat(text).as("MRN on label").doesNotContain(mrn);

        long deadline = System.currentTimeMillis() + 8000;
        Integer reads = 0;
        while (System.currentTimeMillis() < deadline && (reads = su.queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND resource_type = 'lab_collection_plan'",
                Integer.class, c.t().id())) == 0) Thread.sleep(200);
        assertThat(reads).as("phi_read_log rows for the plan read").isPositive();
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND (entity_type ILIKE '%sample%' OR action ILIKE '%collect%')",
                Integer.class, c.t().id())).as("audit_log rows for the collection").isPositive();
    }

    // L13
    @Test
    void planOfACancelledOrderIs409() {
        Clinic c = clinic();
        Placed o = order(c, null);
        assertThat(exchange("/v1/lab/orders/" + o.orderId() + "/cancel", HttpMethod.POST, authedJsonBody(c.token(), Map.of("reason", "mistake")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(plan(c.token(), o.orderId()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }
}
