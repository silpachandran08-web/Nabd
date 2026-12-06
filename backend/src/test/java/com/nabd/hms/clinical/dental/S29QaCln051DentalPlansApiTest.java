package com.nabd.hms.clinical.dental;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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

/** QA t1 for CLN-051: estimate replay across patients, bounds, braces package without an invoice, 45-day edge, absence and tenant isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaCln051DentalPlansApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);

    @Autowired
    private com.nabd.hms.packages.api.PlanPackages planPackages;

    private record Clinic(SeededTenant t, String ownerToken, String dentistToken, String patientId) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private String patient(String token) {
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Q51 Patient", "phone", phone(),
                "dob", LocalDate.of(1940, 1, 1).plusDays(SEQ.incrementAndGet() % 20_000).toString(), "gender", "female")), Map.class).getBody().get("id");
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@q51.test", phone(), false);
        UUID dentistRole = seedRole(t.id(), "Dentist", false, fullGrant("patients"), fullGrant("queue"), fullGrant("clinical"), fullGrant("specialty_dental"));
        SeededStaff dentist = seedStaff(t, dentistRole, "d" + SEQ.incrementAndGet() + "@q51.test", phone(), false);
        String ownerToken = loginAndGetAccessToken(owner);
        return new Clinic(t, ownerToken, loginAndGetAccessToken(dentist), patient(ownerToken));
    }

    private static Map<String, Object> stage(String name, List<Integer> teeth) {
        return Map.of("name", name, "teeth", teeth);
    }

    private Map<String, Object> plan(String kind, String patientId, Object... more) {
        Map<String, Object> m = new HashMap<>(Map.of("patientId", patientId, "kind", kind));
        for (int i = 0; i < more.length; i += 2) m.put((String) more[i], more[i + 1]);
        return m;
    }

    private ResponseEntity<Map> create(Clinic c, Map<String, Object> body, String key) {
        return exchange("/v1/specialty/dental/plans", HttpMethod.POST, authedJsonBodyWithHeader(c.dentistToken(), "Idempotency-Key", key, body), Map.class);
    }

    private ResponseEntity<Map> create(Clinic c, Map<String, Object> body) {
        return create(c, body, UUID.randomUUID().toString());
    }

    private String createOk(Clinic c, Map<String, Object> body) {
        ResponseEntity<Map> r = create(c, body);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("planId");
    }

    private ResponseEntity<Map> patch(String token, String planId, String stageId, Map<String, Object> body) {
        return exchange("/v1/specialty/dental/plans/" + planId + "/stages/" + stageId, HttpMethod.PATCH, authedJsonBody(token, body), Map.class);
    }

    private List<Map<String, Object>> stages(Clinic c, String planId) {
        ResponseEntity<Map> r = exchange("/v1/specialty/dental/plans?patientId=" + c.patientId(), HttpMethod.GET, authed(c.dentistToken()), Map.class);
        return (List<Map<String, Object>>) ((List<Map<String, Object>>) r.getBody().get("items")).stream()
                .filter(p -> p.get("id").equals(planId)).findFirst().orElseThrow().get("stages");
    }

    private int count(Clinic c, String sql, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    private UUID estimate(Clinic c, String patientId) {
        UUID id = UUID.randomUUID();
        inTenantTx(c.t().id(), () -> {
            jdbc.update("INSERT INTO estimates (id, tenant_id, number, patient_id, status, currency, subtotal_minor, tax_minor, total_minor, valid_until, approved_at) "
                    + "VALUES (?,?,?,?::uuid,'approved','INR',100,0,100,?, now())", id, c.t().id(), "E" + SEQ.incrementAndGet(), patientId,
                    java.sql.Date.valueOf(LocalDate.now().plusDays(30)));
            jdbc.update("INSERT INTO estimate_items (tenant_id, estimate_id, position, charge_code, description, quantity, net_minor, tax_minor, total_minor, approved) "
                    + "VALUES (?,?,1,'C1','Approved item',1,10,0,10,true)", c.t().id(), id);
        });
        return id;
    }

    // D01 estimate replay across patients
    @Test
    void d01_anEstimateOfOnePatientCannotSeedOrLeakAPlanForAnotherPatient() {
        Clinic c = clinic();
        String other = patient(c.ownerToken());
        UUID est = estimate(c, c.patientId());
        String planId = createOk(c, plan("implant", c.patientId(), "estimateId", est.toString()));
        ResponseEntity<Map> r = create(c, plan("implant", other, "estimateId", est.toString()));
        assertThat(r.getStatusCode()).as("patient B asked with patient A's estimate").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(r.getBody() == null ? "" : r.getBody().toString()).doesNotContain(planId);
        assertThat(count(c, "SELECT count(*) FROM dental_plans WHERE patient_id = ?::uuid", other)).isZero();
    }

    // D02 bounds
    @Test
    void d02_planBounds() {
        Clinic c = clinic();
        assertThat(create(c, plan("ortho", c.patientId(), "adjustments", 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, plan("ortho", c.patientId(), "adjustments", 37)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, plan("general", c.patientId(), "stages", List.of())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, plan("general", c.patientId(), "stages", List.of(stage("  ", List.of(11))))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, plan("braces", c.patientId(), "stages", List.of(stage("A", List.of(11))))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        String ok = createOk(c, plan("ortho", c.patientId(), "adjustments", 36, "startOn", LocalDate.now().plusDays(10).toString()));
        assertThat(stages(c, ok)).hasSize(36);
        String id = (String) stages(c, ok).get(0).get("id");
        assertThat(patch(c.dentistToken(), ok, id, Map.of("status", "bogus")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(patch(c.dentistToken(), ok, id, Map.of()).getStatusCode().is5xxServerError()).isFalse();
    }

    // D03 create replay
    @Test
    void d03_theSameIdempotencyKeyCreatesOnePlan() {
        Clinic c = clinic();
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = plan("general", c.patientId(), "stages", List.of(stage("One", List.of(11))));
        ResponseEntity<Map> a = create(c, body, key);
        ResponseEntity<Map> b = create(c, body, key);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("planId")).isEqualTo(a.getBody().get("planId"));
        assertThat(count(c, "SELECT count(*) FROM dental_plans WHERE patient_id = ?::uuid", c.patientId())).isEqualTo(1);
    }

    // D04 done twice consumes once
    @Test
    void d04_aDoneStageCannotRedeemItsPackageItemTwice() {
        Clinic c = clinic();
        UUID staff = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id FROM staff WHERE tenant_id = ? LIMIT 1", UUID.class, c.t().id()));
        UUID pkg = inTenantTx(c.t().id(), () -> planPackages.createBookable(c.t().id(), staff, UUID.fromString(c.patientId()), "Crown visits", List.of("Visit 1")).instanceId());
        String planId = createOk(c, plan("crown", c.patientId(), "packageInstanceId", pkg.toString(), "stages", List.of(stage("Visit 1", List.of(11)))));
        Map<String, Object> s = stages(c, planId).get(0);
        String item = (String) s.get("packageInstanceItemId");
        assertThat(patch(c.dentistToken(), planId, (String) s.get("id"), Map.of("status", "done")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patch(c.dentistToken(), planId, (String) s.get("id"), Map.of("status", "done")).getStatusCode().is2xxSuccessful()
                && count(c, "SELECT quantity_consumed FROM package_instance_items WHERE id = ?::uuid", item) > 1).isFalse();
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items WHERE id = ?::uuid", item)).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM package_redemptions WHERE instance_item_id = ?::uuid AND status <> 'cancelled'", item)).isEqualTo(1);
    }

    // D05 braces package with a null invoice through every package surface
    @Test
    void d05_aBracesPackageWithoutAnInvoiceDoesNotBreakThePackageDesk() {
        Clinic c = clinic();
        String planId = createOk(c, plan("ortho", c.patientId(), "adjustments", 3, "startOn", LocalDate.now().plusDays(5).toString()));
        String instance = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT package_instance_id::text FROM dental_plans WHERE id = ?::uuid", String.class, planId));
        assertThat(exchange("/v1/packages/instances?patientId=" + c.patientId(), HttpMethod.GET, authed(c.ownerToken()), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> prev = exchange("/v1/packages/instances/" + instance + "/refund-preview", HttpMethod.GET, authed(c.ownerToken()), Map.class);
        assertThat(prev.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prev.getBody().toString()).as("nothing was paid, so nothing is refundable").doesNotContain("refundMinor=1").doesNotContain("refundMinor=2");
        assertThat(((Number) prev.getBody().get("refundMinor")).longValue()).isZero();
        ResponseEntity<Map> reminder = exchange("/v1/packages/instances/" + instance + "/send-reminder", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of()), Map.class);
        assertThat(reminder.getStatusCode().is5xxServerError()).as("send-reminder on a package with no invoice").isFalse();
        assertThat(exchange("/v1/packages/expiring-soon", HttpMethod.GET, authed(c.ownerToken()), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> refund = exchange("/v1/packages/instances/" + instance + "/refund", HttpMethod.POST,
                authedJsonBodyWithHeader(c.ownerToken(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("reason", "qa")), Map.class);
        assertThat(refund.getStatusCode().is5xxServerError()).isFalse();
    }

    // D06 no grant
    @Test
    void d06_noDentalGrantMeansNoAccess() {
        Clinic c = clinic();
        UUID role = seedRole(c.t().id(), "Desk", false, fullGrant("patients"), fullGrant("queue"));
        String desk = loginAndGetAccessToken(seedStaff(c.t(), role, "k" + SEQ.incrementAndGet() + "@q51.test", phone(), false));
        assertThat(exchange("/v1/specialty/dental/plans?patientId=" + c.patientId(), HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/dental/lab-work", HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // D07 foreign package
    @Test
    void d07_anotherClinicsPackageCannotBackAPlan() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID staff = inTenantTx(a.t().id(), () -> jdbc.queryForObject("SELECT id FROM staff WHERE tenant_id = ? LIMIT 1", UUID.class, a.t().id()));
        UUID pkg = inTenantTx(a.t().id(), () -> planPackages.createBookable(a.t().id(), staff, UUID.fromString(a.patientId()), "Crown visits", List.of("V1")).instanceId());
        ResponseEntity<Map> r = create(b, plan("crown", b.patientId(), "packageInstanceId", pkg.toString(), "stages", List.of(stage("V1", List.of(11)))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // D08 the 45-day edge
    @Test
    void d08_anOpenAdjustmentIsMissedOnlyAfter45Days() {
        Clinic c = clinic();
        String at45 = createOk(c, plan("ortho", c.patientId(), "adjustments", 1, "startOn", LocalDate.now().minusDays(45).toString()));
        String at46 = createOk(c, plan("ortho", c.patientId(), "adjustments", 1, "startOn", LocalDate.now().minusDays(46).toString()));
        assertThat(stages(c, at45).get(0).get("missedAdjustment")).as("exactly 45 days after").isEqualTo(false);
        assertThat(stages(c, at46).get(0).get("missedAdjustment")).as("46 days after").isEqualTo(true);
    }
}
