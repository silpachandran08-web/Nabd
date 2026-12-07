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

/** CLN-052: the child's calendar from the live reference version, recording a dose, skip, version update, tenant isolation and the one combined reminder. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln052VaccineScheduleApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    /** Reference rows are global: use versions no other test (or the real import) uses, and remove them after. */
    private final int v1 = 900_000 + (int) (System.nanoTime() % 50_000) * 2;

    @Autowired
    private VaccineScheduleJob job;
    @Autowired
    private com.nabd.hms.common.ClinicClock clock;

    private record Clinic(SeededTenant t, String doctorToken, UUID doctor, String patientId) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String phone() {
        return "+9195" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic(int dobDaysAgo) {
        SeededTenant t = seedTenant();
        LocalDate dob = clock.clinicDate(t.id()).minusDays(dobDaysAgo); // the clinic's day, as the job counts it (not IST wall time)
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c52.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("nursing", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c52.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "PED")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", "C52 Child", "phone", phone(),
                "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        su().update("UPDATE patients SET dob = ? WHERE id = ?::uuid", java.sql.Date.valueOf(dob), patientId); // registering a minor needs a guardian (not under test)
        assertThat(exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("patientId", patientId, "doctorId", doctor.id().toString())),
                Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        return new Clinic(t, loginAndGetAccessToken(doctor), doctor.id(), patientId);
    }

    private void version(int v, boolean live, String... defs) {
        su().update("INSERT INTO vaccine_schedule_versions (market, version, activated_at) VALUES ('IN', ?, ?)", v, live ? java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)) : null);
        for (String d : defs) { // code|name|programme|minAge|interval|after
            String[] p = d.split("\\|");
            su().update("INSERT INTO vaccine_schedule_definitions (market, version, dose_code, vaccine_name, programme, min_age_days, min_interval_days, after_dose_code) VALUES ('IN',?,?,?,?,?,?,?)",
                    v, p[0], p[1], p[2], Integer.parseInt(p[3]), p.length > 4 && !p[4].isEmpty() ? Integer.valueOf(p[4]) : null, p.length > 5 && !p[5].isEmpty() ? p[5] : null);
        }
    }

    @AfterEach
    void cleanReference() {
        su().update("DELETE FROM vaccine_schedule_definitions WHERE version IN (?, ?)", v1, v1 + 1);
        su().update("DELETE FROM vaccine_schedule_versions WHERE version IN (?, ?)", v1, v1 + 1);
    }

    private ResponseEntity<Map> get(Clinic c, String token) {
        return exchange("/v1/specialty/ped/patients/" + c.patientId() + "/vaccine-schedule", HttpMethod.GET, authed(token), Map.class);
    }

    private Map<String, Map<String, Object>> doses(Clinic c) {
        ResponseEntity<Map> r = get(c, c.doctorToken());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Map<String, Object>> out = new java.util.LinkedHashMap<>();
        for (Map<String, Object> d : (List<Map<String, Object>>) r.getBody().get("doses")) out.put((String) d.get("code"), d);
        return out;
    }

    private ResponseEntity<Map> record(Clinic c, String doseCode) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("patientId", c.patientId(), "vaccineName", "Test vaccine A", "dose", "1", "route", "IM",
                "site", "left thigh", "lotNumber", "LOT1"));
        if (doseCode != null) body.put("scheduleDoseCode", doseCode);
        return exchange("/v1/nursing/vaccine-records", HttpMethod.POST, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    @Test
    void calendarRecordSkipVersionUpdateAndIsolation() {
        Clinic c = clinic(30);
        LocalDate today = clock.clinicDate(c.t().id());
        assertThat(doses(c)).as("no live version yet: empty calendar").isEmpty();

        version(v1, true, "T_A|Test vaccine A|UIP|0", "T_B|Test vaccine B|UIP|20|28|T_A", "T_C|Test vaccine C|IAP|100", "T_D|Test vaccine D|IAP|10");
        Map<String, Map<String, Object>> d = doses(c);
        assertThat(d.keySet()).containsExactly("T_A", "T_D", "T_B", "T_C");
        assertThat(d.get("T_A").get("dueOn")).isEqualTo(today.minusDays(30).toString());
        assertThat(d.get("T_A").get("status")).isEqualTo("overdue");
        assertThat(d.get("T_C").get("status")).isEqualTo("due");

        ResponseEntity<Map> rec = record(c, "T_A");
        assertThat(rec.getStatusCode()).as("%s", rec.getBody()).isEqualTo(HttpStatus.CREATED);
        d = doses(c);
        assertThat(d.get("T_A").get("status")).isEqualTo("given");
        assertThat(d.get("T_A").get("givenRecordId")).isEqualTo(rec.getBody().get("id"));
        assertThat(d.get("T_B").get("dueOn")).as("interval after the given dose, not the age alone").isEqualTo(today.plusDays(28).toString());
        ResponseEntity<Map> again = record(c, "T_A");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().get("code")).isEqualTo("DOSE_ALREADY_GIVEN");
        assertThat(record(c, "NOPE").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(record(c, null).getStatusCode()).as("a record without a dose link still works").isEqualTo(HttpStatus.CREATED);

        String skip = "/v1/specialty/ped/patients/" + c.patientId() + "/vaccine-schedule/T_D/skip";
        for (int i = 0; i < 2; i++) { // idempotent
            ResponseEntity<Map> s = exchange(skip, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("reason", "Parent declined")), Map.class);
            assertThat(s.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(s.getBody().get("status")).isEqualTo("skipped");
        }
        assertThat(exchange("/v1/specialty/ped/patients/" + c.patientId() + "/vaccine-schedule/T_A/skip", HttpMethod.PUT,
                authedJsonBody(c.doctorToken(), Map.of("reason", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange(skip, HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("reason", " ")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // a new version: open doses recompute, given and skipped stay
        version(v1 + 1, true, "T_A|Test vaccine A|UIP|0", "T_B|Test vaccine B|UIP|20|28|T_A", "T_C|Test vaccine C|IAP|200", "T_D|Test vaccine D|IAP|10");
        d = doses(c);
        assertThat(d.get("T_C").get("dueOn")).isEqualTo(today.minusDays(30).plusDays(200).toString());
        assertThat(d.get("T_A").get("status")).isEqualTo("given");
        assertThat(d.get("T_D").get("status")).isEqualTo("skipped");
        assertThat(((Number) get(c, c.doctorToken()).getBody().get("scheduleVersion")).intValue()).isEqualTo(v1 + 1);

        // another clinic cannot read or touch this child
        Clinic other = clinic(5);
        assertThat(get(c, other.doctorToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void oneCombinedReminderForADueDoseAndABookedVisit() {
        Clinic c = clinic(30);
        LocalDate today = clock.clinicDate(c.t().id());
        version(v1, true, "T_A|Test vaccine A|UIP|32", "T_B|Test vaccine B|UIP|300");
        assertThat(doses(c).get("T_A").get("dueOn")).isEqualTo(today.plusDays(2).toString());
        UUID t = c.t().id();
        inTenantTx(t, () -> {
            jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}} and {{2}}', 2, 'approved')",
                    t, "vaccine_due_with_visit", "m_" + UUID.randomUUID().toString().replace("-", ""));
            jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", t, c.patientId());
            jdbc.update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time) VALUES (?, ?::uuid, ?, now() + interval '3 days', now() + interval '3 days 15 minutes')",
                    t, c.patientId(), c.doctor());
        });
        job.runOnce();
        List<String> sent = inTenantTx(t, () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'", String.class, t));
        assertThat(sent).as("one message covering the dose and the visit").hasSize(1);
        assertThat(sent.get(0)).contains("vaccine_due_with_visit");
        job.runOnce();
        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'", Integer.class, t)))
                .as("a dose is reminded once").isEqualTo(1);
        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.vaccine.due.v1'", Integer.class, t))).isEqualTo(1);
    }
}
