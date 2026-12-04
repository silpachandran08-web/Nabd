package com.nabd.hms.clinical.documents;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-013: refer a patient to another department. */
class ReferralApiTest extends ApiTestBase {

    // every seeded staff member is a registered clinician (CLN-005), as in ClinicalDocumentApiTest
    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private record Ctx(SeededTenant tenant, String token, String entryId, String patientId, SeededStaff doctor, SeededStaff cardiologist,
                       UUID cardiology, JdbcTemplate admin) {
    }

    private Ctx seed(boolean cardiologistOnDuty) {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doc = seedStaff(tenant, roleId, "ref-gp@a.com", "+919600070001", false);
        SeededStaff cardio = seedStaff(tenant, roleId, "ref-cardio@a.com", "+919600070002", false);
        String token = loginAndGetAccessToken(doc);
        JdbcTemplate admin = new JdbcTemplate(superuserDataSource());
        UUID cardiology = UUID.randomUUID();
        admin.update("INSERT INTO departments (id, tenant_id, name) VALUES (?,?,'Cardiology')", cardiology, tenant.id());
        admin.update("UPDATE staff SET department_id = ? WHERE id = ?", cardiology, cardio.id());
        int dow = LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7;
        exchange("/v1/doctors/" + doc.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", dow, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        if (cardiologistOnDuty) {
            ResponseEntity<Map> start = exchange("/v1/doctors/" + cardio.id() + "/session/start", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class);
            assertThat(start.getStatusCode().is2xxSuccessful()).isTrue();
        }
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Referral Patient", "phone", "+919999970001", "dob", "1985-05-05", "gender", "female")), Map.class).getBody().get("id");
        String entryId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        return new Ctx(tenant, token, entryId, patientId, doc, cardio, cardiology, admin);
    }

    private ResponseEntity<Map> refer(Ctx c, Map<String, Object> body) {
        return exchange("/v1/clinical/visits/" + c.entryId() + "/referrals", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    @Test
    void todayIssuesTheLetterAndPutsThePatientInTheTargetQueueOnTheSameEncounter() {
        Ctx c = seed(true);
        ResponseEntity<Map> r = refer(c, Map.of("toDepartmentId", c.cardiology().toString(), "when", "today",
                "reason", "Chest pain on exertion", "urgency", "urgent"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String newEntry = (String) r.getBody().get("newQueueEntryId");
        assertThat(newEntry).isNotNull();
        assertThat(r.getBody().get("bookingRequestId")).isNull();
        assertThat(r.getBody().get("tokenNumber")).isEqualTo(1);

        Map<String, Object> from = c.admin().queryForMap("SELECT encounter_id, patient_id FROM queue_entries WHERE id = ?::uuid", c.entryId());
        Map<String, Object> to = c.admin().queryForMap("SELECT encounter_id, patient_id, parent_queue_entry_id, department_id, doctor_id, status, source "
                + "FROM queue_entries WHERE id = ?::uuid", newEntry);
        assertThat(to.get("encounter_id")).isEqualTo(from.get("encounter_id"));
        assertThat(to.get("patient_id")).isEqualTo(from.get("patient_id")); // no re-registration
        assertThat(to.get("parent_queue_entry_id").toString()).isEqualTo(c.entryId());
        assertThat(to.get("department_id")).isEqualTo(c.cardiology());
        assertThat(to.get("doctor_id")).isEqualTo(c.cardiologist().id());
        assertThat(to.get("status")).isEqualTo("waiting");
        assertThat(to.get("source")).isEqualTo("referral");
        assertThat(c.admin().queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(0); // no fee raised by referring

        // the letter is issued and carries the doctor's typed reason
        ResponseEntity<Map> doc = exchange("/v1/clinical/documents/" + r.getBody().get("documentId"), HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(doc.getBody().get("status")).isEqualTo("issued");
        assertThat(doc.getBody().get("type")).isEqualTo("referral");
        assertThat(((Map<?, ?>) doc.getBody().get("body")).get("reason")).isEqualTo("Chest pain on exertion");
        assertThat(((Map<?, ?>) doc.getBody().get("body")).get("department")).isEqualTo("Cardiology");

        // the receiving doctor sees the referral and letter on the new visit; the original visit has none
        ResponseEntity<Map> in = exchange("/v1/clinical/visits/" + newEntry + "/referral-in", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(in.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(in.getBody().get("reason")).isEqualTo("Chest pain on exertion");
        assertThat(in.getBody().get("urgency")).isEqualTo("urgent");
        assertThat(((Map<?, ?>) in.getBody().get("document")).get("status")).isEqualTo("issued");
        assertThat(exchange("/v1/clinical/visits/" + c.entryId() + "/referral-in", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(c.admin().queryForObject("SELECT count(*) FROM referrals WHERE tenant_id = ? AND new_queue_entry_id = ?::uuid AND status = 'open'",
                Integer.class, c.tenant().id(), newEntry)).isEqualTo(1);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical.referral.created' AND after::text NOT LIKE '%Chest%'",
                Integer.class, c.tenant().id())).isEqualTo(1);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'clinical.referral.created.v1' AND tenant_id = ?",
                Integer.class, c.tenant().id())).isEqualTo(1);
    }

    @Test
    void noDoctorOnDutyIs409SuggestsLaterAndLeavesNothingBehind() {
        Ctx c = seed(false);
        ResponseEntity<Map> r = refer(c, Map.of("toDepartmentId", c.cardiology().toString(), "when", "today", "reason", "Review"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("NO_DOCTOR_ON_DUTY");
        assertThat(r.getBody().get("suggest")).isEqualTo("later");
        assertThat(c.admin().queryForObject("SELECT count(*) FROM referrals WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(0);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM clinical_documents WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(0);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    @Test
    void laterRecordsAPendingRequestForTheDeskWithoutQueueing() {
        Ctx c = seed(false);
        ResponseEntity<Map> r = refer(c, Map.of("toDepartmentId", c.cardiology().toString(), "when", "later", "reason", "Echo next week"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody().get("newQueueEntryId")).isNull();
        assertThat(r.getBody().get("documentId")).isNotNull();
        assertThat(c.admin().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);

        ResponseEntity<Object> pending = exchange("/v1/clinical/referrals/pending", HttpMethod.GET, authed(c.token()), Object.class);
        assertThat(pending.getStatusCode()).as(String.valueOf(pending.getBody())).isEqualTo(HttpStatus.OK);
        List<?> rows = (List<?>) pending.getBody();
        assertThat(rows).hasSize(1);
        Map<?, ?> row = (Map<?, ?>) rows.get(0);
        assertThat(row.get("patientName")).isEqualTo("Referral Patient");
        assertThat(row.get("toDepartmentName")).isEqualTo("Cardiology");
        assertThat(row.containsKey("reason")).isFalse(); // clinical text stays off the desk list
    }

    @Test
    void validationAndUnknownTargets() {
        Ctx c = seed(true);
        assertThat(refer(c, Map.of("toDepartmentId", UUID.randomUUID().toString(), "when", "today", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(refer(c, Map.of("toDepartmentId", c.cardiology().toString(), "when", "tomorrow", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refer(c, Map.of("toDepartmentId", c.cardiology().toString(), "when", "today", "reason", " ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/clinical/visits/" + UUID.randomUUID() + "/referrals", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("toDepartmentId", c.cardiology().toString(), "when", "later", "reason", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM referrals WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(0);
    }

    @Test
    void anotherTenantCannotSeeTheReferral() {
        Ctx c = seed(true);
        assertThat(refer(c, Map.of("toDepartmentId", c.cardiology().toString(), "when", "today", "reason", "Chest pain")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        SeededTenant other = seedTenant();
        assertThat(inTenantTx(other.id(), () -> jdbc.queryForObject("SELECT count(*) FROM referrals WHERE tenant_id = ?", Integer.class, c.tenant().id()))).isEqualTo(0);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM referrals WHERE tenant_id = ?", Integer.class, c.tenant().id()))).isEqualTo(1);
    }
}
