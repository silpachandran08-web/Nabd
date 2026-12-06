package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-B CLN-052 fix: the specialty.vaccine.due.v1 CloudEvent subject is an opaque UUID, never the patient id, and the payload carries no patient id. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaBVaccineSubjectApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);
    private final int v1 = 700_000 + (int) (System.nanoTime() % 50_000) * 2;

    @Autowired
    private VaccineScheduleJob job;
    @Autowired
    private com.nabd.hms.common.ClinicClock clock;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String phone() {
        return "+9195" + (10000000 + SEQ.incrementAndGet());
    }

    @AfterEach
    void cleanup() {
        su().update("DELETE FROM vaccine_schedule_definitions WHERE version = ?", v1);
        su().update("DELETE FROM vaccine_schedule_versions WHERE version = ?", v1);
    }

    @Test
    void v1_v2_v3_subjectIsOpaque() {
        LocalDate today = clock.today(java.time.ZoneId.of("Asia/Kolkata"));
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@w10v.test", phone(), false);
        String ownerToken = loginAndGetAccessToken(owner);
        String p1 = patient(ownerToken, today.minusDays(30));
        String p2 = patient(ownerToken, today.minusDays(30));
        su().update("INSERT INTO vaccine_schedule_versions (market, version, activated_at) VALUES ('IN', ?, ?)", v1, java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)));
        su().update("INSERT INTO vaccine_schedule_definitions (market, version, dose_code, vaccine_name, programme, min_age_days) VALUES ('IN',?,?,?,?,?)", v1, "QB_A", "QB vaccine", "UIP", 32);
        inTenantTx(t.id(), () -> {
            jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', 'Due {{1}}', 1, 'approved')",
                    t.id(), "vaccine_due", "m_" + UUID.randomUUID().toString().replace("-", ""));
            for (String p : List.of(p1, p2)) jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", t.id(), p);
        });
        job.runOnce();
        List<Map<String, Object>> due = inTenantTx(t.id(), () -> jdbc.queryForList(
                "SELECT envelope->>'subject' AS subject, envelope::text AS env FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.vaccine.due.v1'", t.id()));
        assertThat(due).hasSize(2);
        for (Map<String, Object> e : due) {
            String subject = (String) e.get("subject");
            assertThat(subject).isNotBlank();
            assertThat(UUID.fromString(subject)).as("subject is a UUID").isNotNull();
            assertThat(subject).isNotIn(p1, p2);
            assertThat((String) e.get("env")).as("no raw patient id anywhere in the envelope").doesNotContain(p1).doesNotContain(p2);
        }
        assertThat(due.get(0).get("subject")).as("opaque per event, not a stable per-child key").isNotEqualTo(due.get(1).get("subject"));
        job.runOnce();
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'specialty.vaccine.due.v1'", Integer.class, t.id())))
                .as("replay emits no second event").isEqualTo(2);
        // V2: observation only, reported (not asserted): subject of the comms event
        List<String> comms = inTenantTx(t.id(), () -> jdbc.queryForList("SELECT envelope->>'subject' FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1'", String.class, t.id()));
        System.out.println("W10QAB comms subjects=" + comms + " patients=" + p1 + "," + p2);
    }

    private String patient(String token, LocalDate dob) {
        String id = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "QB Child", "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        su().update("UPDATE patients SET dob = ? WHERE id = ?::uuid", java.sql.Date.valueOf(dob), id);
        return id;
    }
}
