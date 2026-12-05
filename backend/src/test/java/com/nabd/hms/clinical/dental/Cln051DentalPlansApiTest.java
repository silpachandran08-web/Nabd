package com.nabd.hms.clinical.dental;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-051: staged plans, stage order, lab due-back / overdue, ortho package of 18, package redeem, estimate-derived idempotent creation, isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln051DentalPlansApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private static final String PAST = "2020-03-12";
    private static final String FUTURE = "2099-03-12";

    private record Clinic(SeededTenant t, String ownerToken, String dentistToken, String viewerToken, String patientId) {
    }

    private String phone() {
        return "+9196" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c51.test", phone(), false);
        UUID dentistRole = seedRole(t.id(), "Dentist", false, fullGrant("patients"), fullGrant("queue"), fullGrant("clinical"), fullGrant("specialty_dental"));
        SeededStaff dentist = seedStaff(t, dentistRole, "d" + SEQ.incrementAndGet() + "@c51.test", phone(), false);
        UUID viewerRole = seedRole(t.id(), "Viewer", false, fullGrant("patients"), fullGrant("clinical"),
                new ModuleGrant("specialty_dental", true, false, false, false, false, false, false));
        SeededStaff viewer = seedStaff(t, viewerRole, "v" + SEQ.incrementAndGet() + "@c51.test", phone(), false);
        String ownerToken = loginAndGetAccessToken(owner);
        return new Clinic(t, ownerToken, loginAndGetAccessToken(dentist), loginAndGetAccessToken(viewer), patient(ownerToken));
    }

    private String patient(String token) {
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "C51 Patient", "phone", phone(), "dob", LocalDate.of(1950, 1, 1).plusDays(SEQ.incrementAndGet() % 20_000).toString(), // same name + dob returns duplicate candidates, not an id
                "gender", "female")), Map.class).getBody().get("id");
    }

    private static Map<String, Object> stage(String name, List<Integer> teeth) {
        return Map.of("name", name, "teeth", teeth);
    }

    private ResponseEntity<Map> create(Clinic c, Map<String, Object> body) {
        return exchange("/v1/specialty/dental/plans", HttpMethod.POST,
                authedJsonBodyWithHeader(c.dentistToken(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
    }

    private Map<String, Object> plan(String kind, Clinic c, Object... more) {
        Map<String, Object> m = new HashMap<>(Map.of("patientId", c.patientId(), "kind", kind));
        for (int i = 0; i < more.length; i += 2) m.put((String) more[i], more[i + 1]);
        return m;
    }

    private String createOk(Clinic c, Map<String, Object> body) {
        ResponseEntity<Map> r = create(c, body);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("planId");
    }

    private ResponseEntity<Map> patch(String token, String planId, String stageId, Map<String, Object> body) {
        return exchange("/v1/specialty/dental/plans/" + planId + "/stages/" + stageId, HttpMethod.PATCH, authedJsonBody(token, body), Map.class);
    }

    private List<Map<String, Object>> plans(String token, String query) {
        ResponseEntity<Map> r = exchange("/v1/specialty/dental/plans" + query, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private List<Map<String, Object>> stages(Clinic c, String planId) {
        return (List<Map<String, Object>>) plans(c.dentistToken(), "?patientId=" + c.patientId()).stream().filter(p -> p.get("id").equals(planId))
                .findFirst().orElseThrow().get("stages");
    }

    private List<Map<String, Object>> lab(Clinic c, String status) {
        ResponseEntity<Map> r = exchange("/v1/specialty/dental/lab-work" + (status == null ? "" : "?status=" + status), HttpMethod.GET, authed(c.dentistToken()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private int count(Clinic c, String sql, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    @Test
    void ac1_implantPlanOf5Stages_labDueBackListsAndTurnsOverdueAfterItsDate_stageOrderIsEnforced() {
        Clinic c = clinic();
        String planId = createOk(c, plan("implant", c, "stages", List.of(stage("Stage A", List.of(36)), stage("Stage B", List.of(36)), stage("Stage C", List.of(36)),
                stage("Stage D", List.of(36)), stage("Stage E", List.of(36)))));
        List<Map<String, Object>> st = stages(c, planId);
        assertThat(st).hasSize(5);
        assertThat(st).extracting(s -> s.get("seq")).containsExactly(1, 2, 3, 4, 5);

        // stage order: stage 2 cannot start or finish while stage 1 is open
        assertThat(patch(c.dentistToken(), planId, (String) st.get(1).get("id"), Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> order = patch(c.dentistToken(), planId, (String) st.get(1).get("id"), Map.of("status", "in_progress"));
        assertThat(order.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(order.getBody().get("code")).isEqualTo("STAGE_ORDER");
        assertThat(patch(c.dentistToken(), planId, (String) st.get(0).get("id"), Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patch(c.dentistToken(), planId, (String) st.get(1).get("id"), Map.of("status", "in_progress")).getStatusCode()).isEqualTo(HttpStatus.OK);
        // a finished stage stays finished
        assertThat(patch(c.dentistToken(), planId, (String) st.get(0).get("id"), Map.of("status", "planned")).getBody().get("code")).isEqualTo("STAGE_FINAL");

        // lab status needs a date to be listed
        String impression = (String) st.get(2).get("id");
        ResponseEntity<Map> noDate = patch(c.dentistToken(), planId, impression, Map.of("labStatus", "due_back"));
        assertThat(noDate.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(noDate.getBody().get("code")).isEqualTo("DUE_BACK_REQUIRED");
        assertThat(patch(c.dentistToken(), planId, impression, Map.of("labStatus", "due_back", "dueBackOn", FUTURE)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lab(c, "due")).extracting(i -> i.get("stageId")).containsExactly(impression);
        assertThat(lab(c, "due").get(0).get("overdue")).isEqualTo(false);
        assertThat(lab(c, "overdue")).isEmpty();

        // the date passes without the lab work coming back: it moves to the overdue list (red)
        assertThat(patch(c.dentistToken(), planId, impression, Map.of("dueBackOn", PAST)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lab(c, "due")).isEmpty();
        assertThat(lab(c, "overdue")).extracting(i -> i.get("stageId")).containsExactly(impression);
        assertThat(lab(c, "overdue").get(0).get("overdue")).isEqualTo(true);
        assertThat(stages(c, planId).get(2).get("overdue")).isEqualTo(true);
        // received: off the list
        assertThat(patch(c.dentistToken(), planId, impression, Map.of("labStatus", "received")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lab(c, null)).isEmpty();
    }

    @Test
    void ac2_braces18Adjustments_makeAPackageOf18BookableItems_andOpenAdjustmentsPast45DaysAreFlagged() {
        Clinic c = clinic();
        String planId = createOk(c, plan("ortho", c, "adjustments", 18, "startOn", PAST));
        List<Map<String, Object>> st = stages(c, planId);
        assertThat(st).hasSize(18);
        assertThat(st).allMatch(s -> s.get("packageInstanceItemId") != null && Boolean.TRUE.equals(s.get("missedAdjustment")));
        String instanceId = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT package_instance_id::text FROM dental_plans WHERE id = ?::uuid", String.class, planId));
        assertThat(count(c, "SELECT count(*) FROM package_instance_items WHERE instance_id = ?::uuid", instanceId)).isEqualTo(18);

        // the instance shows in the packages desk even though it has no invoice
        ResponseEntity<Map> inst = exchange("/v1/packages/instances/" + instanceId, HttpMethod.GET, authed(c.ownerToken()), Map.class);
        assertThat(inst.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inst.getBody().get("invoiceId")).isNull();

        // a plan whose adjustments are all in the future flags nothing; a done adjustment is never flagged
        String later = createOk(c, plan("ortho", c, "adjustments", 3, "startOn", FUTURE));
        assertThat(stages(c, later)).noneMatch(s -> Boolean.TRUE.equals(s.get("missedAdjustment")));
        assertThat(patch(c.dentistToken(), planId, (String) st.get(0).get("id"), Map.of("status", "done", "wireChange", "wire A to wire B")).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> first = stages(c, planId).get(0);
        assertThat(first.get("missedAdjustment")).isEqualTo(false);
        assertThat(first.get("wireChange")).isEqualTo("wire A to wire B");
        // adjustments only on a braces plan
        assertThat(create(c, plan("implant", c, "adjustments", 3)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void ac4_aStageThatCompletes_redeemsItsPackageItem_once_andAMismatchedPackageIsRefused() {
        Clinic c = clinic();
        UUID pkg = inTenantTx(c.t().id(), () -> {
            var made = planPackages.createBookable(c.t().id(), staffOf(c), UUID.fromString(c.patientId()), "Crown visits", List.of("Visit 1", "Visit 2"));
            return made.instanceId();
        });
        assertThat(create(c, plan("crown", c, "packageInstanceId", pkg.toString(), "stages", List.of(stage("Only one", List.of(11))))).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        String planId = createOk(c, plan("crown", c, "packageInstanceId", pkg.toString(), "stages", List.of(stage("Visit 1", List.of(11)), stage("Visit 2", List.of(11)))));
        Map<String, Object> s1 = stages(c, planId).get(0);
        String item = (String) s1.get("packageInstanceItemId");
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items WHERE id = ?::uuid", item)).isEqualTo(0);
        assertThat(patch(c.dentistToken(), planId, (String) s1.get("id"), Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items WHERE id = ?::uuid", item)).isEqualTo(1);
        assertThat(stages(c, planId).get(0).get("redeemed")).isEqualTo(true);
        assertThat(stages(c, planId).get(0).get("actualOn")).isNotNull();
        // another patient's package is not found
        String other = patient(c.ownerToken());
        assertThat(exchange("/v1/specialty/dental/plans", HttpMethod.POST, authedJsonBodyWithHeader(c.dentistToken(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("patientId", other, "kind", "crown", "packageInstanceId", pkg.toString(), "stages", List.of(stage("A", List.of(11)), stage("B", List.of(11))))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // finishing every stage completes the plan
        assertThat(patch(c.dentistToken(), planId, (String) stages(c, planId).get(1).get("id"), Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(plans(c.dentistToken(), "?status=completed")).extracting(p -> p.get("id")).containsExactly(planId);
        assertThat(patch(c.dentistToken(), planId, (String) stages(c, planId).get(1).get("id"), Map.of("wireChange", "x")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void ac5_planFromAnApprovedEstimate_usesTheApprovedItems_andIsIdempotent() {
        Clinic c = clinic();
        UUID est = estimate(c, c.patientId(), "partially_approved", true);
        String planId = createOk(c, plan("implant", c, "estimateId", est.toString()));
        assertThat(stages(c, planId)).extracting(s -> s.get("name")).containsExactly("Approved item one", "Approved item two");
        // same estimate again (new Idempotency-Key): the same plan, no second row
        assertThat(createOk(c, plan("implant", c, "estimateId", est.toString()))).isEqualTo(planId);
        assertThat(count(c, "SELECT count(*) FROM dental_plans WHERE estimate_id = ?::uuid", est.toString())).isEqualTo(1);
        // nothing approved yet, or somebody else's estimate
        ResponseEntity<Map> draft = create(c, plan("implant", c, "estimateId", estimate(c, c.patientId(), "draft", false).toString()));
        assertThat(draft.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(draft.getBody().get("code")).isEqualTo("ESTIMATE_NOT_APPROVED");
        assertThat(create(c, plan("implant", c, "estimateId", estimate(c, patient(c.ownerToken()), "approved", true).toString())).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(create(c, plan("implant", c)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void permissions_eventAndAudit_andTenantIsolation() {
        Clinic c = clinic();
        String planId = createOk(c, plan("general", c, "stages", List.of(stage("One", List.of(11, 12)), stage("Two", List.of()))));
        String stageId = (String) stages(c, planId).get(0).get("id");
        // a viewer reads but cannot write
        assertThat(plans(c.viewerToken(), "?patientId=" + c.patientId())).hasSize(1);
        assertThat(patch(c.viewerToken(), planId, stageId, Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/dental/plans", HttpMethod.POST, authedJsonBodyWithHeader(c.viewerToken(), "Idempotency-Key", UUID.randomUUID().toString(),
                plan("general", c, "stages", List.of(stage("X", List.of())))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(create(c, plan("general", c, "stages", List.of(stage("Bad tooth", List.of(19))))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(patch(c.dentistToken(), planId, stageId, Map.of("status", "in_progress")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count(c, "SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'specialty.dental_plan.stage_changed.v1' AND tenant_id = ?", c.t().id())).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('dental_plan.create', 'dental_plan.stage_update')", c.t().id())).isEqualTo(2);

        // another clinic cannot see or change it
        Clinic other = clinic();
        assertThat(patch(other.dentistToken(), planId, stageId, Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/dental/plans?patientId=" + c.patientId(), HttpMethod.GET, authed(other.dentistToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(plans(other.dentistToken(), "")).isEmpty();
        assertThat(lab(other, null)).isEmpty();
    }

    // ---- setup helpers ----

    @org.springframework.beans.factory.annotation.Autowired
    private com.nabd.hms.packages.api.PlanPackages planPackages;

    private UUID staffOf(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id FROM staff WHERE tenant_id = ? LIMIT 1", UUID.class, c.t().id()));
    }

    /** An estimate with two approved items and one not (when approved is true), else three open items. */
    private UUID estimate(Clinic c, String patientId, String status, boolean approved) {
        UUID id = UUID.randomUUID();
        inTenantTx(c.t().id(), () -> {
            jdbc.update("INSERT INTO estimates (id, tenant_id, number, patient_id, status, currency, subtotal_minor, tax_minor, total_minor, valid_until, approved_at) "
                    + "VALUES (?,?,?,?::uuid,?,'INR',100,0,100,?, ?)", id, c.t().id(), "E" + SEQ.incrementAndGet(), patientId, status, java.sql.Date.valueOf(LocalDate.now().plusDays(30)),
                    approved ? java.sql.Timestamp.from(java.time.Instant.now()) : null);
            String[] names = {"Approved item one", "Approved item two", "Not approved item"};
            for (int i = 0; i < 3; i++) {
                jdbc.update("INSERT INTO estimate_items (tenant_id, estimate_id, position, charge_code, description, quantity, net_minor, tax_minor, total_minor, approved) "
                        + "VALUES (?,?,?,?,?,1,10,0,10,?)", c.t().id(), id, i + 1, "C" + i, names[i], approved && i < 2);
            }
        });
        return id;
    }

    @Test
    void anotherPatientsEstimateGivesNeitherItsPlanNorANewOne() {
        Clinic c = clinic();
        String other = patient(c.dentistToken());
        UUID est = estimate(c, c.patientId(), "approved", true);
        String planId = createOk(c, plan("implant", c, "estimateId", est.toString()));
        Map<String, Object> foreign = plan("implant", c, "estimateId", est.toString());
        foreign.put("patientId", other);
        ResponseEntity<Map> r = create(c, foreign);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(String.valueOf(r.getBody())).doesNotContain(planId);
        assertThat(count(c, "SELECT count(*) FROM dental_plans WHERE patient_id = ?::uuid", other)).isZero();
    }
}
