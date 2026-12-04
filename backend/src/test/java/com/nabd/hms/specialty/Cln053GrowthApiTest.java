package com.nabd.hms.specialty;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-053: growth series with z-scores from the reference table, the faltering rules on vitals save (growth-watch + event), no values without a
 * reference, head circumference, the milestone checklist and tenant isolation. The LMS rows and milestone items are SYNTHETIC test fixtures
 * (L=1, M=10, S=0.1 gives z = weight - 10); no WHO values are used.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln053GrowthApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private final int mv = 800_000 + (int) (System.nanoTime() % 50_000);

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

    private Clinic clinic(LocalDate dob, String gender) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c53.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("nursing", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c53.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "PED")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", "C53 Child", "phone", phone(),
                "dob", "1990-01-01", "gender", gender)), Map.class).getBody().get("id");
        su().update("UPDATE patients SET dob = ? WHERE id = ?::uuid", java.sql.Date.valueOf(dob), patientId); // registering a minor needs a guardian (not under test)
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), doctor.id(), patientId);
    }

    /** Synthetic reference: L=1, M=10, S=0.1 at days 240 and 300 for the given indicator (male). */
    private void reference(String indicator, double l, double m, double s) {
        for (int age : new int[]{240, 300}) {
            su().update("INSERT INTO growth_reference_lms (standard, indicator, sex, age_days, l, m, s) VALUES ('WHO2006', ?, 'male', ?, ?, ?, ?) ON CONFLICT DO NOTHING", indicator, age, l, m, s);
        }
    }

    @AfterEach
    void clean() {
        su().update("DELETE FROM growth_reference_lms WHERE standard = 'WHO2006' AND sex = 'male'");
        su().update("DELETE FROM milestone_content_items WHERE version = ?", mv);
        su().update("DELETE FROM milestone_content_versions WHERE version = ?", mv);
    }

    private String visit(Clinic c) {
        su().update("UPDATE queue_entries SET status = 'completed' WHERE patient_id = ?::uuid AND status NOT IN ('completed')", c.patientId());
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("patientId", c.patientId(), "doctorId", c.doctor().toString())), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> vitals(Clinic c, String queueEntryId, Map<String, Object> body) {
        return exchange("/v1/clinical/vitals/" + queueEntryId, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private ResponseEntity<Map> growth(Clinic c, String token, String chart) {
        return exchange("/v1/specialty/ped/patients/" + c.patientId() + "/growth?chart=" + chart, HttpMethod.GET, authed(token), Map.class);
    }

    private int events(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.growth.alert_raised.v1'", Integer.class, c.t().id()));
    }

    private int watchRows(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM growth_watch WHERE tenant_id = ? AND cleared_at IS NULL", Integer.class, c.t().id()));
    }

    @Test
    void zScoreAndPercentileFromTheReferenceAndNoneWithoutIt() {
        LocalDate today = clock.today(java.time.ZoneId.of("Asia/Kolkata"));
        Clinic c = clinic(today.minusDays(270), "male");
        assertThat(vitals(c, visit(c), Map.of("weightKg", 9.0, "headCircumferenceCm", 44.5, "lengthOrHeight", "length")).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map none = growth(c, c.doctorToken(), "wfa").getBody();
        List<Map> p0 = (List<Map>) none.get("points");
        assertThat(p0).hasSize(1);
        assertThat(p0.get(0).get("z")).as("no reference loaded: no z-score invented").isNull();
        assertThat(p0.get(0).get("percentile")).isNull();
        assertThat(((Map) none.get("referenceCurves")).get("p50")).isEqualTo(List.of());

        reference("wfa", 1, 10, 0.1);
        reference("hcfa", 1, 45, 0.05);
        Map wfa = growth(c, c.doctorToken(), "wfa").getBody();
        Map pt = ((List<Map>) wfa.get("points")).get(0);
        assertThat(((Number) pt.get("z")).doubleValue()).isEqualTo(-1.0); // (9/10 - 1) / 0.1
        assertThat(((Number) pt.get("percentile")).doubleValue()).isEqualTo(15.87); // normal CDF(-1) = 15.865%
        assertThat(((Number) pt.get("ageDays")).intValue()).as("the clinic zone may be a day off the test zone").isBetween(269, 270);
        List<Map> p50 = (List<Map>) ((Map) wfa.get("referenceCurves")).get("p50");
        assertThat(p50).isNotEmpty();
        assertThat(((Number) p50.get(0).get("value")).doubleValue()).isEqualTo(10.0);

        Map hc = growth(c, c.doctorToken(), "hcfa").getBody(); // AC3: head circumference charted
        assertThat(((List<Map>) hc.get("points"))).hasSize(1);
        assertThat(((Number) ((List<Map>) hc.get("points")).get(0).get("value")).doubleValue()).isEqualTo(44.5);
        assertThat(((Number) ((List<Map>) hc.get("points")).get(0).get("z")).doubleValue()).isEqualTo(-0.22); // (44.5/45)^1 - 1)/.05 = -0.2222
        assertThat(growth(c, c.doctorToken(), "nope").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void percentileDropAcrossTwoLinesRaisesAlertWatchAndOneEvent() {
        LocalDate today = clock.today(java.time.ZoneId.of("Asia/Kolkata"));
        Clinic c = clinic(today.minusDays(270), "male");
        reference("wfa", 1, 10, 0.1);
        assertThat(vitals(c, visit(c), Map.of("weightKg", 10.0)).getStatusCode()).isEqualTo(HttpStatus.OK); // z 0, 50th
        assertThat(watchRows(c)).isZero();
        assertThat(vitals(c, visit(c), Map.of("weightKg", 8.8)).getStatusCode()).isEqualTo(HttpStatus.OK); // z -1.2, 11.5th: two lines down, not below -2

        Map g = growth(c, c.doctorToken(), "wfa").getBody();
        List<Map> alerts = (List<Map>) g.get("alerts");
        assertThat(alerts).extracting(a -> a.get("rule")).containsExactly("percentile_drop_2_lines");
        assertThat(g.get("onGrowthWatch")).isEqualTo(true);
        assertThat(watchRows(c)).isEqualTo(1);
        assertThat(events(c)).isEqualTo(1);
        ResponseEntity<List> list = exchange("/v1/specialty/ped/growth-watch", HttpMethod.GET, authed(c.doctorToken()), List.class);
        assertThat(list.getBody()).hasSize(1);
        assertThat(((Map) list.getBody().get(0)).get("patientId")).isEqualTo(c.patientId());

        // a later low reading while already on the watch list: still one open entry, no second event
        assertThat(vitals(c, visit(c), Map.of("weightKg", 7.0)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((List<Map>) growth(c, c.doctorToken(), "wfa").getBody().get("alerts")).stream().map(a -> a.get("rule")).toList()).contains("z_below_minus_2");
        assertThat(watchRows(c)).isEqualTo(1);
        assertThat(events(c)).isEqualTo(1);

        Clinic other = clinic(today.minusDays(270), "male"); // another clinic cannot see this child, the series or the list
        assertThat(exchange("/v1/specialty/ped/patients/" + c.patientId() + "/growth?chart=wfa", HttpMethod.GET, authed(other.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/ped/growth-watch", HttpMethod.GET, authed(other.doctorToken()), List.class).getBody()).isEmpty();
        assertThat(inTenantTx(other.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM growth_watch", Integer.class))).as("RLS").isZero();
    }

    @Test
    void zBelowMinusTwoRaisesAlertAndAnAdultNeverDoes() {
        LocalDate today = clock.today(java.time.ZoneId.of("Asia/Kolkata"));
        Clinic c = clinic(today.minusDays(270), "male");
        reference("wfa", 1, 10, 0.1);
        assertThat(vitals(c, visit(c), Map.of("weightKg", 7.5)).getStatusCode()).isEqualTo(HttpStatus.OK); // z -2.5
        assertThat(((List<Map>) growth(c, c.doctorToken(), "wfa").getBody().get("alerts")).stream().map(a -> a.get("rule")).toList()).containsExactly("z_below_minus_2");
        assertThat(watchRows(c)).isEqualTo(1);
        assertThat(events(c)).isEqualTo(1);

        Clinic adult = clinic(today.minusYears(30), "male");
        assertThat(vitals(adult, visit(adult), Map.of("weightKg", 7.5)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(watchRows(adult)).isZero();
    }

    @Test
    void milestoneChecklistRecordConcernAndNextVisitSummary() {
        LocalDate today = clock.today(java.time.ZoneId.of("Asia/Kolkata"));
        Clinic c = clinic(today.minusDays(365), "male");
        String q1 = visit(c);
        ResponseEntity<Map> empty = exchange("/v1/specialty/ped/visits/" + q1 + "/milestones", HttpMethod.GET, authed(c.doctorToken()), Map.class);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) empty.getBody().get("items")).as("no content loaded: empty checklist").isEmpty();
        assertThat(exchange("/v1/specialty/ped/visits/" + q1 + "/milestones", HttpMethod.PUT, authedJsonBody(c.doctorToken(),
                Map.of("ageBand", "T12", "items", List.of(Map.of("code", "T_A", "status", "achieved")))), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        su().update("INSERT INTO milestone_content_versions (version, activated_at) VALUES (?, now() - interval '1 minute')", mv);
        su().update("INSERT INTO milestone_content_items (version, age_band, code, label, min_age_days, max_age_days) VALUES (?, 'T12', 'T_A', '{\"en\":\"Test item A\"}', 300, 400), " +
                "(?, 'T12', 'T_B', '{\"en\":\"Test item B\"}', 300, 400), (?, 'T6', 'T_C', '{\"en\":\"Test item C\"}', 100, 200)", mv, mv, mv);
        Map cl = exchange("/v1/specialty/ped/visits/" + q1 + "/milestones", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat(cl.get("ageBand")).isEqualTo("T12");
        assertThat(((List<Map>) cl.get("items")).stream().map(i -> i.get("code")).toList()).containsExactly("T_A", "T_B");

        String put = "/v1/specialty/ped/visits/" + q1 + "/milestones";
        Map body = Map.of("ageBand", "T12", "items", List.of(Map.of("code", "T_A", "status", "achieved"), Map.of("code", "T_B", "status", "concern")));
        for (int i = 0; i < 2; i++) { // idempotent
            ResponseEntity<Map> r = exchange(put, HttpMethod.PUT, authedJsonBody(c.doctorToken(), body), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(su().queryForObject("SELECT count(*) FROM milestone_records WHERE queue_entry_id = ?::uuid", Integer.class, q1)).isEqualTo(1);
        assertThat(exchange(put, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12", "items", List.of(Map.of("code", "NOPE", "status", "achieved")))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(put, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("ageBand", "T12", "items", List.of(Map.of("code", "T_A", "status", "maybe")))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        String q2 = visit(c);
        Map next = exchange("/v1/specialty/ped/visits/" + q2 + "/milestones", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        assertThat(((List<Map>) next.get("priorConcerns")).stream().map(i -> i.get("code")).toList()).containsExactly("T_B");
        assertThat(((List<Map>) next.get("items")).stream().map(i -> i.get("status")).toList()).as("this visit's items start unrecorded").containsOnlyNulls();

        Clinic other = clinic(today.minusDays(365), "male");
        assertThat(exchange(put, HttpMethod.PUT, authedJsonBody(other.doctorToken(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
