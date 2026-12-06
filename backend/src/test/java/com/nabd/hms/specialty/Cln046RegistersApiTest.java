package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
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
 * CLN-046: a saved E11.9 enrols the patient (and not when auto-enrol is off), register rows with overdue and out-of-range filters, one active enrolment
 * (409 ALREADY_ENROLLED), a flagged BP 168/98 on the vitals save, the trend series with its band, the overdue pass (one recall, one event, once), glucose
 * units (mmol/L refused for India, exact conversion), and no cross-clinic reads. Thresholds are configured by the test: the product ships none.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln046RegistersApiTest extends ApiTestBase {

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }


    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 400_000);

    @Autowired
    private RegisterOverdueJob job;
    @Autowired
    private com.nabd.hms.common.ClinicClock clock;

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, UUID doctor, String patientId) {
    }

    private String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic(String region) {
        SeededTenant t = seedTenant();
        if (!"IN".equals(region)) {
            // region is immutable (OPS-061); a test fixture has to bypass the trigger, exactly as S17QaFin017PriceTemplateApiTest does
            su().execute("SET session_replication_role = replica; UPDATE tenants SET region_code = '" + region + "' WHERE id = '" + t.id() + "'; SET session_replication_role = origin");
        }
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c46.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c46.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", "GP")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), doctor.id(), patient(ownerToken));
    }

    private Clinic clinic() {
        return clinic("IN");
    }

    private String patient(String ownerToken) {
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "C46 Patient " + SEQ.incrementAndGet(), "phone", phone(), "dob", java.time.LocalDate.of(1970, 1, 1).plusDays(SEQ.incrementAndGet() % 10000).toString(), "gender", "male")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String visit(Clinic c) {
        su().update("UPDATE queue_entries SET status = 'completed' WHERE patient_id = ?::uuid AND status NOT IN ('completed')", c.patientId());
        ResponseEntity<Map> r = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "patientId", c.patientId(), "doctorId", c.doctor().toString())), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> vitals(Clinic c, String visitId, Map<String, Object> body) {
        return exchange("/v1/clinical/vitals/" + visitId, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private String register(Clinic c, String condition) {
        List<Map<String, Object>> items = (List<Map<String, Object>>) exchange("/v1/specialty/registers", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        return (String) items.stream().filter(r -> condition.equals(r.get("condition"))).findFirst().orElseThrow().get("id");
    }

    private List<Map<String, Object>> rows(Clinic c, String registerId, String status) {
        return (List<Map<String, Object>>) exchange("/v1/specialty/registers/" + registerId + "/patients?status=" + status, HttpMethod.GET,
                authed(c.doctorToken()), Map.class).getBody().get("items");
    }

    private void configure(Clinic c, String registerId, Map<String, Object> body) {
        ResponseEntity<Map> r = exchange("/v1/specialty/registers/" + registerId + "/config", HttpMethod.PUT, authedJsonBody(c.ownerToken(), body), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
    }

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    @Test
    void ac1_savedE119_enrolsInDiabetes_notWhenAutoEnrolIsOff_oneActiveEnrolment() {
        Clinic c = clinic();
        String diabetes = register(c, "diabetes");
        assertThat(exchange("/v1/clinical/patients/" + c.patientId() + "/conditions", HttpMethod.POST,
                authedJsonBody(c.doctorToken(), Map.of("condition", "Type 2 diabetes", "icd10Code", "E11.9")), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        List<Map<String, Object>> rows = rows(c, diabetes, "all");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("patientId", c.patientId());
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'register.enrolled'")).isEqualTo(1);
        assertThat(rows(c, register(c, "hypertension"), "all")).as("E11.9 is not hypertension").isEmpty();

        ResponseEntity<Map> again = exchange("/v1/specialty/registers/" + diabetes + "/enrolments", HttpMethod.POST,
                authedJsonBody(c.doctorToken(), Map.of("patientId", c.patientId())), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_ENROLLED");
        assertThat(exchange("/v1/specialty/registers/" + diabetes + "/enrolments", HttpMethod.POST,
                authedJsonBody(c.doctorToken(), Map.of("patientId", UUID.randomUUID())), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // auto-enrol off: a second patient's E11.9 is not enrolled, but the doctor can enrol by hand
        configure(c, diabetes, Map.of("autoEnrol", false));
        String second = patient(c.ownerToken());
        exchange("/v1/clinical/patients/" + second + "/conditions", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("condition", "T2DM", "icd10Code", "E11.9")), Map.class);
        assertThat(rows(c, diabetes, "all")).hasSize(1);
        ResponseEntity<Map> manual = exchange("/v1/specialty/registers/" + diabetes + "/enrolments", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("patientId", second)), Map.class);
        assertThat(manual.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rows(c, diabetes, "all")).hasSize(2);

        // another clinic: no rows, and this clinic's register id is unknown there
        Clinic other = clinic();
        assertThat(rows(other, register(other, "diabetes"), "all")).isEmpty();
        assertThat(exchange("/v1/specialty/registers/" + diabetes + "/patients", HttpMethod.GET, authed(other.doctorToken()), Map.class).getStatusCode().is2xxSuccessful())
                .as("a shared default register id is readable but lists only the caller's own clinic").isTrue();
        assertThat(exchange("/v1/specialty/registers/" + diabetes + "/enrolments", HttpMethod.POST, authedJsonBody(other.ownerToken(), Map.of("patientId", c.patientId())), Map.class)
                .getStatusCode()).as("the owner holds no specialty_gp:edit").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/registers/" + diabetes + "/enrolments", HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of("patientId", c.patientId())), Map.class)
                .getStatusCode()).as("another clinic's patient").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void config_isValidated_andNothingIsFlaggedUntilTheClinicSetsATarget() {
        Clinic c = clinic();
        String htn = register(c, "hypertension");
        Map<String, Object> item = ((List<Map<String, Object>>) exchange("/v1/specialty/registers", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items"))
                .stream().filter(r -> htn.equals(r.get("id"))).findFirst().orElseThrow();
        assertThat(item).containsEntry("configured", false);
        assertThat((Map) item.get("targets")).isEmpty();
        assertThat(item.get("reviewDays")).isNull();

        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("targets", Map.of("bpp", Map.of("systolicMax", 140))),
                Map.of("targets", Map.of("bp", Map.of("systolicMin", 150, "systolicMax", 140))),
                Map.of("targets", Map.of("bp", Map.of("systolicMax", -1))),
                Map.of("reviewDays", 0))) {
            assertThat(exchange("/v1/specialty/registers/" + htn + "/config", HttpMethod.PUT, authedJsonBody(c.ownerToken(), bad), Map.class).getStatusCode())
                    .as("%s", bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(exchange("/v1/specialty/registers/" + htn + "/config", HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("reviewDays", 30)), Map.class).getStatusCode())
                .as("a doctor without clinical:approve").isEqualTo(HttpStatus.FORBIDDEN);

        // unconfigured: a BP of 168/98 carries no register flag
        exchange("/v1/specialty/registers/" + htn + "/enrolments", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("patientId", c.patientId())), Map.class);
        ResponseEntity<Map> v = vitals(c, visit(c), Map.of("bpSystolic", 168, "bpDiastolic", 98));
        assertThat(v.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((List<String>) v.getBody().get("abnormalFlags")).stream().noneMatch(f -> f.contains("register target"))).isTrue();
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'register.configured'")).isZero();
    }

    @Test
    void ac2_ac3_ac4_bpFlagged_registerRowsAndTheTrendSeriesWithItsBand() {
        Clinic c = clinic();
        String htn = register(c, "hypertension");
        configure(c, htn, Map.of("reviewDays", 30, "targets", Map.of("bp", Map.of("systolicMax", 140, "diastolicMax", 90))));
        assertThat(exchange("/v1/specialty/registers/" + htn + "/enrolments", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("patientId", c.patientId())), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'register.configured'")).isEqualTo(1);

        // 8 readings over time; the last is 168/98
        int[][] bps = {{120, 80}, {124, 82}, {128, 84}, {132, 86}, {136, 88}, {138, 88}, {142, 92}, {168, 98}};
        String last = null;
        for (int[] bp : bps) {
            last = visit(c);
            ResponseEntity<Map> r = vitals(c, last, Map.of("bpSystolic", bp[0], "bpDiastolic", bp[1]));
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<Map> got = exchange("/v1/clinical/vitals/" + last, HttpMethod.GET, authed(c.doctorToken()), Map.class);
        assertThat((List<String>) got.getBody().get("abnormalFlags")).anyMatch(f -> f.contains("BP 168/98") && f.contains("register target"));

        List<Map<String, Object>> out = rows(c, htn, "out_of_range");
        assertThat(out).hasSize(1);
        assertThat(out.get(0)).containsEntry("outOfRange", true);
        assertThat((List<Map<String, Object>>) out.get(0).get("lastReading")).anyMatch(r -> "bp".equals(r.get("measure")) && Integer.valueOf(168).equals(r.get("systolic")));
        assertThat(out.get(0).get("nextReview")).as("a vitals save rolls the review forward by the register's interval")
                .isEqualTo(clock.clinicDate(c.t().id()).plusDays(30).toString());
        assertThat(out.get(0).get("lastVisit")).isNotNull();
        assertThat(rows(c, htn, "overdue")).isEmpty();

        Map<String, Object> body = exchange("/v1/clinical/patients/" + c.patientId() + "/trends?measures=bp,glucose,hba1c", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        List<Map<String, Object>> series = (List<Map<String, Object>>) body.get("series");
        Map<String, Object> bp = series.stream().filter(s -> "bp".equals(s.get("measure"))).findFirst().orElseThrow();
        List<Map<String, Object>> pts = (List<Map<String, Object>>) bp.get("points");
        assertThat(pts).hasSize(8);
        assertThat(pts.stream().filter(p -> Boolean.TRUE.equals(p.get("outOfRange"))).count()).as("142/92 and 168/98").isEqualTo(2);
        assertThat((Map) bp.get("targetBand")).containsKey("systolicMax");
        assertThat(((Map<String, Object>) series.stream().filter(s -> "glucose".equals(s.get("measure"))).findFirst().orElseThrow()).get("points")).isEqualTo(List.of());
        assertThat(exchange("/v1/clinical/patients/" + c.patientId() + "/trends?measures=pulse", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/clinical/patients/" + UUID.randomUUID() + "/trends", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Clinic other = clinic();
        assertThat(exchange("/v1/clinical/patients/" + c.patientId() + "/trends", HttpMethod.GET, authed(other.doctorToken()), Map.class).getStatusCode()).as("another clinic").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void ac2_ac5_overdueIsRed_andFourteenDaysLateMakesOneRecallAndOneEvent() {
        Clinic c = clinic();
        String diabetes = register(c, "diabetes");
        configure(c, diabetes, Map.of("reviewDays", 90));
        exchange("/v1/specialty/registers/" + diabetes + "/enrolments", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("patientId", c.patientId())), Map.class);
        LocalDate today = clock.clinicDate(c.t().id());

        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE register_enrolments SET next_review_on = ?", java.sql.Date.valueOf(today.minusDays(13))));
        assertThat(rows(c, diabetes, "overdue")).as("overdue but inside the 14-day grace").hasSize(1);
        assertThat(rows(c, diabetes, "overdue").get(0)).containsEntry("overdue", true);
        job.runOnce();
        assertThat(count(c, "SELECT count(*) FROM recall_orders WHERE source = 'register'")).isZero();

        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE register_enrolments SET next_review_on = ?", java.sql.Date.valueOf(today.minusDays(14))));
        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM recall_orders WHERE source = 'register' AND reason_code = 'register_review'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = '" + c.t().id() + "' AND envelope->>'type' = 'specialty.register.review_overdue.v1'")).isEqualTo(1);
        job.runOnce();
        assertThat(count(c, "SELECT count(*) FROM recall_orders WHERE source = 'register'")).as("once per enrolment").isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = '" + c.t().id() + "' AND envelope->>'type' = 'specialty.register.review_overdue.v1'")).isEqualTo(1);
    }

    @Test
    void ac6_indiaRefusesMmol_gccAcceptsIt_andTheTrendIsInExactMgDl() {
        Clinic in = clinic("IN");
        ResponseEntity<Map> refused = vitals(in, visit(in), Map.of("bloodSugar", 5.5, "glucoseUnit", "mmol_l", "glucoseContext", "fasting"));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(refused.getBody()).containsEntry("code", "UNIT_NOT_ALLOWED");
        assertThat(vitals(in, visit(in), Map.of("bloodSugar", 99)).getStatusCode()).as("mg/dL is the default").isEqualTo(HttpStatus.OK);
        assertThat(vitals(in, visit(in), Map.of("glucoseUnit", "mg_dl", "bpSystolic", 120, "bpDiastolic", 80)).getStatusCode()).as("a unit without a value").isEqualTo(HttpStatus.BAD_REQUEST);

        Clinic gcc = clinic("AE");
        String v = visit(gcc);
        ResponseEntity<Map> noUnit = vitals(gcc, visit(gcc), Map.of("bloodSugar", 6.5));
        assertThat(noUnit.getStatusCode()).as("non-IN: a glucose with no unit is refused, never read as mg/dL").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(noUnit.getBody()).containsEntry("code", "GLUCOSE_UNIT_REQUIRED");
        ResponseEntity<Map> ok = vitals(gcc, v, Map.of("bloodSugar", 5.5, "glucoseUnit", "mmol_l", "glucoseContext", "fasting"));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("glucoseUnit", "mmol_l").containsEntry("glucoseContext", "fasting");
        assertThat(vitals(gcc, v, Map.of("pulseBpm", 80)).getBody()).as("a later save keeps the number's own unit").containsEntry("glucoseUnit", "mmol_l");
        List<Map<String, Object>> series = (List<Map<String, Object>>) exchange("/v1/clinical/patients/" + gcc.patientId() + "/trends?measures=glucose", HttpMethod.GET,
                authed(gcc.doctorToken()), Map.class).getBody().get("series");
        List<Map<String, Object>> pts = (List<Map<String, Object>>) series.get(0).get("points");
        assertThat(pts).hasSize(1);
        assertThat(new java.math.BigDecimal(pts.get(0).get("value").toString())).as("5.5 x 18.016").isEqualByComparingTo("99.088");
    }
}
