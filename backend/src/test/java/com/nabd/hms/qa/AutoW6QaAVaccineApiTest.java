package com.nabd.hms.qa;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.specialty.VaccineScheduleJob;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 6 QA-A, CLN-052: permissions, validation, replay, concurrency, reminders (once, window boundary, consent), PHI, isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW6QaAVaccineApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);
    private final int v1 = 920_000 + (int) (System.nanoTime() % 40_000) * 2;
    private static final String CHILD = "Zorbaxa Kidd";

    @Autowired
    private VaccineScheduleJob job;
    @Autowired
    private com.nabd.hms.common.ClinicClock clock;

    private record Clinic(SeededTenant t, String doctorToken, String nursingOnlyToken, String noGrantToken, UUID doctor, String patientId, String phone) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String phone() {
        return "+9197" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic(LocalDate dob) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@w6v.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("nursing", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@w6v.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        SeededStaff nurse = seedStaff(t, seedRole(t.id(), "NurseView", false, new ModuleGrant("nursing", true, false, false, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false)), "n" + SEQ.incrementAndGet() + "@w6v.test", phone(), false);
        SeededStaff none = seedStaff(t, seedRole(t.id(), "Nothing", false, new ModuleGrant("billing", true, false, false, false, false, false, false)),
                "z" + SEQ.incrementAndGet() + "@w6v.test", phone(), false);
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "PED")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String ph = phone();
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", CHILD, "phone", ph, "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        su().update("UPDATE patients SET dob = ? WHERE id = ?::uuid", java.sql.Date.valueOf(dob), patientId);
        assertThat(exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        return new Clinic(t, loginAndGetAccessToken(doctor), loginAndGetAccessToken(nurse), loginAndGetAccessToken(none), doctor.id(), patientId, ph);
    }

    private void version(int v, String... defs) {
        su().update("INSERT INTO vaccine_schedule_versions (market, version, activated_at) VALUES ('IN', ?, ?)", v, java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)));
        for (String d : defs) {
            String[] p = d.split("\\|");
            su().update("INSERT INTO vaccine_schedule_definitions (market, version, dose_code, vaccine_name, programme, min_age_days, min_interval_days, after_dose_code) VALUES ('IN',?,?,?,?,?,?,?)",
                    v, p[0], p[1], p[2], Integer.parseInt(p[3]), p.length > 4 && !p[4].isEmpty() ? Integer.valueOf(p[4]) : null, p.length > 5 && !p[5].isEmpty() ? p[5] : null);
        }
    }

    @AfterEach
    void cleanReference() {
        su().update("DELETE FROM vaccine_schedule_definitions WHERE version = ?", v1);
        su().update("DELETE FROM vaccine_schedule_versions WHERE version = ?", v1);
    }

    private String sched(Clinic c) {
        return "/v1/specialty/ped/patients/" + c.patientId() + "/vaccine-schedule";
    }

    private ResponseEntity<Map> get(Clinic c, String token) {
        return exchange(sched(c), HttpMethod.GET, authed(token), Map.class);
    }

    private Map<String, Map<String, Object>> doses(Clinic c) {
        ResponseEntity<Map> r = get(c, c.doctorToken());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Map<String, Object>> out = new java.util.LinkedHashMap<>();
        for (Map<String, Object> d : (List<Map<String, Object>>) r.getBody().get("doses")) out.put((String) d.get("code"), d);
        return out;
    }

    private ResponseEntity<Map> skip(Clinic c, String token, String code, Object body) {
        return exchange(sched(c) + "/" + code + "/skip", HttpMethod.PUT, body == null ? authed(token) : authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> record(Clinic c, String token, String doseCode, String key) {
        Map<String, Object> body = new HashMap<>(Map.of("patientId", c.patientId(), "vaccineName", "Test vaccine A", "dose", "1", "route", "IM", "site", "left thigh", "lotNumber", "LOT1"));
        if (doseCode != null) body.put("scheduleDoseCode", doseCode);
        return exchange("/v1/nursing/vaccine-records", HttpMethod.POST, key == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "Idempotency-Key", key, body), Map.class);
    }

    private void messaging(Clinic c, boolean consent) {
        UUID t = c.t().id();
        inTenantTx(t, () -> {
            jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, 'vaccine_due', ?, 'en', 'UTILITY', 'Clinic', 'Dose due {{1}}', 1, 'approved')",
                    t, "m_" + UUID.randomUUID().toString().replace("-", ""));
            jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, 'vaccine_due_with_visit', ?, 'en', 'UTILITY', 'Clinic', 'Dose {{1}} visit {{2}}', 2, 'approved')",
                    t, "m_" + UUID.randomUUID().toString().replace("-", ""));
        });
        if (consent) consent(c);
    }

    private void consent(Clinic c) {
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", c.t().id(), c.patientId()));
    }

    private void visitOn(Clinic c, LocalDate d, String status) {
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?, ?::uuid, ?, ?::timestamptz, ?::timestamptz + interval '15 minutes', ?)",
                c.t().id(), c.patientId(), c.doctor(), d + "T12:00:00Z", d + "T12:00:00Z", status));
    }

    private void visit(Clinic c, int days, String status) {
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?, ?::uuid, ?, now() + (? || ' days')::interval, now() + (? || ' days')::interval + interval '15 minutes', ?)",
                c.t().id(), c.patientId(), c.doctor(), String.valueOf(days), String.valueOf(days), status));
    }

    private List<String> requests(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'", String.class, c.t().id()));
    }

    private LocalDate today() {
        return clock.today(java.time.ZoneId.of("Asia/Kolkata"));
    }

    @Test
    void v1_v2_v3_v4_permissionsAndValidation() {
        Clinic c = clinic(today().minusDays(30));
        version(v1, "T_A|Test vaccine A|UIP|0", "T_D|Test vaccine D|IAP|10");
        assertThat(get(c, c.noGrantToken()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(skip(c, c.noGrantToken(), "T_D", Map.of("reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(c, c.nursingOnlyToken()).getStatusCode()).as("nursing:view reads the calendar").isEqualTo(HttpStatus.OK);
        assertThat(skip(c, c.nursingOnlyToken(), "T_D", Map.of("reason", "x")).getStatusCode()).as("view only cannot skip").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(sched(c), HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange(sched(c) + "/T_D/skip", HttpMethod.PUT, jsonBody(Map.of("reason", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(doses(c).get("T_D").get("status")).as("denied calls changed nothing").isNotEqualTo("skipped");

        String ghost = UUID.randomUUID().toString();
        assertThat(exchange("/v1/specialty/ped/patients/" + ghost + "/vaccine-schedule", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/ped/patients/" + ghost + "/vaccine-schedule/T_D/skip", HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("reason", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/ped/patients/not-a-uuid/vaccine-schedule", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        for (String code : List.of("X".repeat(41), "a%20b", "%3Cscript%3E", "NO_SUCH")) {
            ResponseEntity<Map> r = skip(c, c.doctorToken(), code, Map.of("reason", "x"));
            assertThat(r.getStatusCode().value()).as("doseCode %s -> %s", code, r.getBody()).isBetween(400, 499);
        }
        assertThat(skip(c, c.doctorToken(), "T_D", Map.of("reason", "r".repeat(501))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(skip(c, c.doctorToken(), "T_D", Map.of("reason", "r".repeat(500))).getStatusCode()).as("500 chars is the boundary").isEqualTo(HttpStatus.OK);
        assertThat(skip(c, c.doctorToken(), "T_A", null).getStatusCode().is4xxClientError()).isTrue();
        assertThat(skip(c, c.doctorToken(), "T_A", new HashMap<>()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void v5_v6_v7_skipAuditHasNoReasonSkippedDoseCanStillBeGivenAndRecordReplayIsSafe() {
        Clinic c = clinic(today().minusDays(30));
        version(v1, "T_A|Test vaccine A|UIP|0", "T_D|Test vaccine D|IAP|10");
        assertThat(skip(c, c.doctorToken(), "T_D", Map.of("reason", "Parent said Quillworth allergy")).getStatusCode()).isEqualTo(HttpStatus.OK);
        String after = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT after::text FROM audit_log WHERE action = 'specialty.vaccine_dose_skipped' ORDER BY id DESC LIMIT 1", String.class));
        assertThat(after).contains("T_D").doesNotContain("Quillworth").doesNotContain(CHILD);

        ResponseEntity<Map> given = record(c, c.doctorToken(), "T_D", null);
        assertThat(given.getStatusCode()).as("%s", given.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> d = doses(c).get("T_D");
        assertThat(d.get("status")).isEqualTo("given");
        assertThat(d.get("skipReason")).as("skip reason cleared once given").isNull();

        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> a = record(c, c.doctorToken(), "T_A", key);
        ResponseEntity<Map> b = record(c, c.doctorToken(), "T_A", key);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).as("replay must not 409").isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("id")).isEqualTo(a.getBody().get("id"));
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM vaccine_records WHERE patient_id = ?::uuid", Integer.class, c.patientId()))).isEqualTo(2);
    }

    @Test
    void v8_parallelRecordsOfOneDoseOnAFreshChildGiveOneRecord() throws Exception {
        for (int round = 0; round < 3; round++) {
            Clinic c = clinic(today().minusDays(30));
            version(v1 + 0, "T_A|Test vaccine A|UIP|0");
            ExecutorService ex = Executors.newFixedThreadPool(2);
            try {
                List<Callable<ResponseEntity<Map>>> jobs = new ArrayList<>();
                for (int i = 0; i < 2; i++) jobs.add(() -> record(c, c.doctorToken(), "T_A", null));
                List<Integer> codes = new ArrayList<>();
                for (Future<ResponseEntity<Map>> f : ex.invokeAll(jobs)) codes.add(f.get().getStatusCode().value());
                assertThat(codes).as("round %d", round).containsExactlyInAnyOrder(201, 409);
                assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM vaccine_records WHERE patient_id = ?::uuid", Integer.class, c.patientId()))).isEqualTo(1);
                assertThat(doses(c).get("T_A").get("status")).isEqualTo("given");
            } finally {
                ex.shutdownNow();
                cleanReference();
            }
        }
    }

    @Test
    void v9_aChildWhoseCalendarWasNeverOpenedStillGetsTheOverdueReminder() {
        Clinic c = clinic(today().minusDays(30));
        version(v1, "T_A|Test vaccine A|UIP|0");
        messaging(c, true);
        job.runOnce(); // no GET of the calendar has happened
        assertThat(requests(c)).as("AC4: an overdue dose is reminded without anyone opening the calendar").hasSize(1);
    }

    @Test
    void v10_overdueSevenDaysIsRemindedOnceOnly() {
        Clinic c = clinic(today().minusDays(37));
        version(v1, "T_A|Test vaccine A|UIP|30");
        assertThat(doses(c).get("T_A").get("status")).isEqualTo("overdue");
        messaging(c, true);
        job.runOnce();
        job.runOnce();
        assertThat(requests(c)).hasSize(1);
        assertThat(requests(c).get(0)).contains("vaccine_due").doesNotContain("with_visit");
    }

    @Test
    void v11_visitWindowBoundaryAndCancelledBookingIgnored() {
        Clinic in = clinic(today().minusDays(30));
        Clinic out = clinic(today().minusDays(30));
        Clinic cancelled = clinic(today().minusDays(30));
        version(v1, "T_A|Test vaccine A|UIP|31"); // due in 1 day (0 or 1 depending on the tenant clock)
        for (Clinic c : List.of(in, out, cancelled)) {
            doses(c);
            messaging(c, true);
        }
        LocalDate due = LocalDate.parse((String) doses(in).get("T_A").get("dueOn"));
        visitOn(in, due.plusDays(3), "scheduled"); // 3 days after the due date: inside the window
        visitOn(out, due.plusDays(4), "scheduled"); // 4 days: outside
        visitOn(cancelled, due.plusDays(1), "cancelled");
        job.runOnce();
        assertThat(requests(in)).hasSize(1);
        assertThat(requests(in).get(0)).contains("vaccine_due_with_visit");
        assertThat(requests(out)).hasSize(1);
        assertThat(requests(out).get(0)).contains("vaccine_due").doesNotContain("with_visit");
        assertThat(requests(cancelled)).hasSize(1);
        assertThat(requests(cancelled).get(0)).doesNotContain("with_visit");
    }

    @Test
    void v12_noConsentAtRunTimeMustNotLoseTheReminderForever() {
        Clinic c = clinic(today().minusDays(30));
        version(v1, "T_A|Test vaccine A|UIP|0");
        doses(c);
        messaging(c, false);
        job.runOnce();
        assertThat(requests(c)).as("blocked without consent").isEmpty();
        consent(c);
        job.runOnce();
        assertThat(requests(c)).as("after consent is given the overdue dose is still reminded").hasSize(1);
    }

    @Test
    void v13_v14_noPhiInEventsAndOtherClinicCannotTouchTheChild() {
        Clinic c = clinic(today().minusDays(30));
        Clinic other = clinic(today().minusDays(5));
        version(v1, "T_A|Test vaccine A|UIP|0");
        doses(c);
        messaging(c, true);
        job.runOnce();
        List<String> ev = inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' IN ('specialty.vaccine.due.v1','comms.notification.requested.v1')", String.class, c.t().id()));
        assertThat(ev).hasSize(2);
        for (String e : ev) assertThat(e).doesNotContain(CHILD).doesNotContain("Zorbaxa").doesNotContain(c.phone());
        assertThat(ev.stream().filter(e -> e.contains("specialty.vaccine.due.v1")).findFirst().orElseThrow().replaceAll("\"subject\": \"[^\"]*\",", "")).as("data payload (subject is the platform aggregate id)").doesNotContain(c.patientId());

        assertThat(get(c, other.doctorToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(skip(c, other.doctorToken(), "T_A", Map.of("reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(record(c, other.doctorToken(), "T_A", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(doses(c).get("T_A").get("status")).isIn("due", "overdue");
    }
}
