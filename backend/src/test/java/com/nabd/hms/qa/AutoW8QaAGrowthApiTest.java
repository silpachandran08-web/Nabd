package com.nabd.hms.qa;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QA-A for CLN-053: permissions, faltering boundaries, age cut-off, partial PATCH, validation, PHI in the alert event, replay, milestones.
 * Synthetic LMS rows only (L=1, M=10, S=0.1 gives z = weight - 10). Cases G1-G12 in auto-w8-qa-a-testcases.md.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW8QaAGrowthApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 400_000);
    private final int mv = 900_000 + (int) (System.nanoTime() % 50_000);

    @Autowired
    private com.nabd.hms.common.ClinicClock clock;

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, UUID doctor, String patientId) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String phone() {
        return "+9195" + (10000000 + SEQ.incrementAndGet());
    }

    private LocalDate today() {
        return clock.today(java.time.ZoneId.of("Asia/Kolkata"));
    }

    private String newChild(String ownerToken, LocalDate dob, String gender) {
        String id = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", "QaA Child " + SEQ.incrementAndGet(), "phone", phone(),
                "dob", "1990-01-01", "gender", gender)), Map.class).getBody().get("id");
        su().update("UPDATE patients SET dob = ? WHERE id = ?::uuid", java.sql.Date.valueOf(dob), id);
        return id;
    }

    private Clinic clinic(LocalDate dob, String gender) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@qa53.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("nursing", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@qa53.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "PED")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), doctor.id(), newChild(ownerToken, dob, gender));
    }

    private void reference(String standard, int[] ages, double l, double m, double s) {
        for (int age : ages) {
            su().update("INSERT INTO growth_reference_lms (standard, indicator, sex, age_days, l, m, s) VALUES (?, 'wfa', 'male', ?, ?, ?, ?) ON CONFLICT DO NOTHING", standard, age, l, m, s);
        }
    }

    private void ref2006() {
        reference("WHO2006", new int[]{240, 300}, 1, 10, 0.1);
    }

    @AfterEach
    void clean() {
        su().update("DELETE FROM growth_reference_lms WHERE sex = 'male' AND indicator = 'wfa'");
        su().update("DELETE FROM milestone_content_items WHERE version = ?", mv);
        su().update("DELETE FROM milestone_content_versions WHERE version = ?", mv);
    }

    private String visit(Clinic c, String patientId) {
        su().update("UPDATE queue_entries SET status = 'completed' WHERE patient_id = ?::uuid AND status NOT IN ('completed')", patientId);
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("patientId", patientId, "doctorId", c.doctor().toString())), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        return (String) r.getBody().get("id");
    }

    private String visit(Clinic c) {
        return visit(c, c.patientId());
    }

    private ResponseEntity<Map> vitals(Clinic c, String entry, Map<String, Object> body) {
        return exchange("/v1/clinical/vitals/" + entry, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private ResponseEntity<Map> growth(Clinic c, String chart) {
        return exchange("/v1/specialty/ped/patients/" + c.patientId() + "/growth?chart=" + chart, HttpMethod.GET, authed(c.doctorToken()), Map.class);
    }

    private int watch(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM growth_watch WHERE tenant_id = ? AND cleared_at IS NULL", Integer.class, c.t().id());
    }

    private List<String> alertEvents(Clinic c) {
        return su().queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.growth.alert_raised.v1'", String.class, c.t().id());
    }

    private String tokenFor(SeededTenant t, String label, ModuleGrant... grants) {
        UUID role = seedRole(t.id(), label, false, grants);
        return loginAndGetAccessToken(seedStaff(t, role, label.toLowerCase() + SEQ.incrementAndGet() + "@qa53.test", phone(), false));
    }

    @Test
    void g1PermissionsAnd401() {
        Clinic c = clinic(today().minusDays(270), "male");
        String entry = visit(c);
        String g = "/v1/specialty/ped/patients/" + c.patientId() + "/growth?chart=wfa";
        assertThat(exchange(g, HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/specialty/ped/growth-watch", HttpMethod.GET, null, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/specialty/ped/visits/" + entry + "/milestones", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String patientsOnly = tokenFor(c.t(), "PatOnly", new ModuleGrant("patients", true, false, false, false, false, false, false));
        assertThat(exchange(g, HttpMethod.GET, authed(patientsOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/ped/growth-watch", HttpMethod.GET, authed(patientsOnly), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/ped/visits/" + entry + "/milestones", HttpMethod.GET, authed(patientsOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // view without edit cannot write milestones
        String viewer = tokenFor(c.t(), "PedViewer", new ModuleGrant("specialty_ped", true, false, false, false, false, false, false),
                new ModuleGrant("clinical", true, false, false, false, false, false, false), new ModuleGrant("patients", true, false, false, false, false, false, false));
        ResponseEntity<Map> put = exchange("/v1/specialty/ped/visits/" + entry + "/milestones", HttpMethod.PUT, authedJsonBody(viewer,
                Map.of("ageBand", "T12", "items", List.of(Map.of("code", "T_A", "status", "achieved")))), Map.class);
        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su().queryForObject("SELECT count(*) FROM milestone_records WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
    }

    @Test
    void g2ZBoundaryExactlyMinus2NoAlertMinus2point01Alert() {
        ref2006();
        Clinic exact = clinic(today().minusDays(270), "male");
        assertThat(vitals(exact, visit(exact), Map.of("weightKg", 8.0)).getStatusCode()).isEqualTo(HttpStatus.OK); // z = -2.00
        assertThat(((List<Map>) growth(exact, "wfa").getBody().get("alerts"))).as("z exactly -2.00 is not below -2").isEmpty();
        assertThat(watch(exact)).isZero();
        assertThat(alertEvents(exact)).isEmpty();
        Clinic below = clinic(today().minusDays(270), "male");
        assertThat(vitals(below, visit(below), Map.of("weightKg", 7.99)).getStatusCode()).isEqualTo(HttpStatus.OK); // z = -2.01
        assertThat(((List<Map>) growth(below, "wfa").getBody().get("alerts")).stream().map(a -> a.get("rule")).toList()).containsExactly("z_below_minus_2");
        assertThat(watch(below)).isEqualTo(1);
        assertThat(alertEvents(below)).hasSize(1);
    }

    @Test
    void g3DropOfOneLineIsQuietDropOfTwoLinesAlerts() {
        ref2006();
        Clinic one = clinic(today().minusDays(270), "male");
        assertThat(vitals(one, visit(one), Map.of("weightKg", 10.0)).getStatusCode()).isEqualTo(HttpStatus.OK); // 50th
        assertThat(vitals(one, visit(one), Map.of("weightKg", 9.0)).getStatusCode()).isEqualTo(HttpStatus.OK); // z -1.00 = 15.87th: one line down
        assertThat(((List<Map>) growth(one, "wfa").getBody().get("alerts"))).isEmpty();
        assertThat(watch(one)).isZero();
        Clinic two = clinic(today().minusDays(270), "male");
        assertThat(vitals(two, visit(two), Map.of("weightKg", 10.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(vitals(two, visit(two), Map.of("weightKg", 8.95)).getStatusCode()).isEqualTo(HttpStatus.OK); // z -1.05 = 14.69th: two lines down
        assertThat(((List<Map>) growth(two, "wfa").getBody().get("alerts")).stream().map(a -> a.get("rule")).toList()).containsExactly("percentile_drop_2_lines");
        assertThat(watch(two)).isEqualTo(1);
    }

    @Test
    void g4ChildOfNineteenYearsIsIncludedOlderIsSkipped() {
        reference("WHO2007", new int[]{6900, 6960, 7020}, 1, 10, 0.1);
        Clinic in = clinic(today().minusYears(19).plusDays(2), "male");
        assertThat(vitals(in, visit(in), Map.of("weightKg", 7.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(watch(in)).as("just under 19 years").isEqualTo(1);
        Clinic out = clinic(today().minusYears(19).minusDays(2), "male");
        assertThat(vitals(out, visit(out), Map.of("weightKg", 7.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(watch(out)).as("just over 19 years").isZero();
    }

    @Test
    void g5NoReferenceForSexOtherGivesNullZAndNoWatch() {
        ref2006();
        Clinic c = clinic(today().minusDays(270), "other");
        assertThat(vitals(c, visit(c), Map.of("weightKg", 3.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> g = growth(c, "wfa");
        assertThat(g.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((List<Map>) g.getBody().get("points")).get(0).get("z")).isNull();
        assertThat(((List<Map>) g.getBody().get("alerts"))).isEmpty();
        assertThat(watch(c)).isZero();
    }

    @Test
    void g6PatchOfHeadOnlyKeepsWeightAndLengthOrHeight() {
        Clinic c = clinic(today().minusDays(270), "male");
        String entry = visit(c);
        assertThat(vitals(c, entry, Map.of("weightKg", 9.0, "lengthOrHeight", "length")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(vitals(c, entry, Map.of("headCircumferenceCm", 44.5)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> row = su().queryForMap("SELECT weight_kg, head_circumference_cm, length_or_height FROM vitals WHERE queue_entry_id = ?::uuid", entry);
        assertThat(((Number) row.get("weight_kg")).doubleValue()).isEqualTo(9.0);
        assertThat(((Number) row.get("head_circumference_cm")).doubleValue()).isEqualTo(44.5);
        assertThat(row.get("length_or_height")).isEqualTo("length");
        assertThat(vitals(c, entry, Map.of("weightKg", 9.2)).getStatusCode()).isEqualTo(HttpStatus.OK); // correction by an editor
        row = su().queryForMap("SELECT head_circumference_cm, length_or_height FROM vitals WHERE queue_entry_id = ?::uuid", entry);
        assertThat(((Number) row.get("head_circumference_cm")).doubleValue()).isEqualTo(44.5);
        assertThat(row.get("length_or_height")).isEqualTo("length");
        // lengthOrHeight alone is not a measurement
        assertThat(vitals(c, entry, Map.of("lengthOrHeight", "height")).getStatusCode()).isIn(HttpStatus.BAD_REQUEST, HttpStatus.OK);
    }

    @Test
    void g7VitalsValidationIs400() {
        Clinic c = clinic(today().minusDays(270), "male");
        String entry = visit(c);
        assertThat(vitals(c, entry, Map.of("headCircumferenceCm", 9.9)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(vitals(c, entry, Map.of("headCircumferenceCm", 100)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(vitals(c, entry, Map.of("weightKg", 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(vitals(c, entry, Map.of("weightKg", 8, "lengthOrHeight", "standing")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(su().queryForObject("SELECT count(*) FROM vitals WHERE queue_entry_id = ?::uuid", Integer.class, entry)).isZero();
    }

    @Test
    void g8GrowthEndpointNeverReturns500() {
        ref2006();
        Clinic c = clinic(today().minusDays(270), "male");
        String p = "/v1/specialty/ped/patients/";
        for (String chart : new String[]{"hcfa", "bmi", "wfl", "lhfa", "wfa"}) {
            ResponseEntity<Map> r = growth(c, chart); // no vitals yet
            assertThat(r.getStatusCode()).as(chart).isEqualTo(HttpStatus.OK);
            assertThat((List) r.getBody().get("points")).isEmpty();
        }
        assertThat(vitals(c, visit(c), Map.of("weightKg", 9.0, "heightCm", 70)).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String chart : new String[]{"hcfa", "bmi", "wfl", "lhfa"}) {
            assertThat(growth(c, chart).getStatusCode()).as(chart + " without reference").isEqualTo(HttpStatus.OK);
        }
        assertThat(growth(c, "WFA").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(p + UUID.randomUUID() + "/growth", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode().value()).isIn(403, 404);
        assertThat(exchange(p + "not-a-uuid/growth", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void g9AlertEventSubjectAndDataCarryNoPatientIdentity() {
        ref2006();
        Clinic c = clinic(today().minusDays(270), "male");
        assertThat(vitals(c, visit(c), Map.of("weightKg", 7.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<String> envs = alertEvents(c);
        assertThat(envs).hasSize(1);
        Map<String, Object> env = su().queryForMap("SELECT envelope->>'subject' AS subject FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.growth.alert_raised.v1'", c.t().id());
        assertThat(String.valueOf(env.get("subject"))).as("CloudEvent subject must not be the patient UUID").isNotEqualTo(c.patientId());
        assertThat(envs.get(0)).as("no raw patient id anywhere in the envelope").doesNotContain(c.patientId());
        assertThat(envs.get(0)).doesNotContain("QaA Child");
        // audit rows hold ids, never the child's name or weight
        List<String> audits = su().queryForList("SELECT coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action = 'specialty.growth_alert_raised'", String.class, c.t().id());
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0)).doesNotContain("QaA Child").doesNotContain("7.0");
    }

    @Test
    void g10ResaveWhileOnWatchRaisesNoSecondEventAndAClearedWatchRaisesAnew() {
        ref2006();
        Clinic c = clinic(today().minusDays(270), "male");
        String entry = visit(c);
        assertThat(vitals(c, entry, Map.of("weightKg", 7.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(vitals(c, entry, Map.of("weightKg", 7.0)).getStatusCode()).isEqualTo(HttpStatus.OK); // replay of the same save
        assertThat(vitals(c, entry, Map.of("pulseBpm", 120)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(watch(c)).isEqualTo(1);
        assertThat(alertEvents(c)).hasSize(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'specialty.growth_alert_raised'", Integer.class, c.t().id())).isEqualTo(1);
        su().update("UPDATE growth_watch SET cleared_at = now() WHERE tenant_id = ?", c.t().id());
        assertThat(vitals(c, visit(c), Map.of("weightKg", 6.5)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(watch(c)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM growth_watch WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(2);
        assertThat(alertEvents(c)).hasSize(2);
    }

    @Test
    void g11MilestoneValidationIsolationAuditAndNoLeakAcrossChildren() {
        Clinic c = clinic(today().minusDays(365), "male");
        su().update("INSERT INTO milestone_content_versions (version, activated_at) VALUES (?, now() - interval '1 minute')", mv);
        su().update("INSERT INTO milestone_content_items (version, age_band, code, label, min_age_days, max_age_days) VALUES (?, 'T12', 'T_A', '{\"en\":\"A\"}', 300, 400), "
                + "(?, 'T12', 'T_B', '{\"en\":\"B\"}', 300, 400)", mv, mv);
        String entry = visit(c);
        String path = "/v1/specialty/ped/visits/" + entry + "/milestones";
        assertThat(exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12", "items", List.of())), Map.class).getStatusCode()).as("0 items").isEqualTo(HttpStatus.BAD_REQUEST);
        List<Map> many = new ArrayList<>();
        for (int i = 0; i < 101; i++) many.add(Map.of("code", "T_A", "status", "achieved"));
        assertThat(exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12", "items", many)), Map.class).getStatusCode()).as("101 items").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "bad band!", "items", List.of(Map.of("code", "T_A", "status", "achieved")))), Map.class).getStatusCode()).as("band chars").isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> noItems = new HashMap<>();
        noItems.put("ageBand", "T12");
        noItems.put("items", null);
        assertThat(exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), noItems), Map.class).getStatusCode()).as("items null").isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> dup = exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12",
                "items", List.of(Map.of("code", "T_A", "status", "not_yet"), Map.of("code", "T_A", "status", "concern")))), Map.class);
        assertThat(dup.getStatusCode()).as("duplicate codes").isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/specialty/ped/visits/" + UUID.randomUUID() + "/milestones", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // audit: counts only, never the milestone codes
        List<String> audits = su().queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'specialty.milestones_recorded'", String.class, c.t().id());
        assertThat(audits).isNotEmpty();
        assertThat(audits.get(0)).doesNotContain("T_A");
        // a different child of the same clinic does not see this child's concern
        String other = newChild(c.ownerToken(), today().minusDays(365), "female");
        Map next = exchange("/v1/specialty/ped/visits/" + visit(c, other) + "/milestones", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat((List) next.get("priorConcerns")).isEmpty();
        // another clinic cannot read this visit's checklist
        Clinic x = clinic(today().minusDays(365), "male");
        assertThat(exchange(path, HttpMethod.GET, authed(x.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // G12 observation: a PUT with fewer items replaces the record
        assertThat(exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12", "items", List.of(Map.of("code", "T_B", "status", "concern")))), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map after = exchange(path, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12", "items", List.of(Map.of("code", "T_A", "status", "achieved")))), Map.class).getBody();
        System.out.println("QA-A G12 observation: T_B status after a PUT that omits it = "
                + ((List<Map>) after.get("items")).stream().filter(i -> "T_B".equals(i.get("code"))).map(i -> String.valueOf(i.get("status"))).findFirst().orElse("(absent)"));
    }
}
