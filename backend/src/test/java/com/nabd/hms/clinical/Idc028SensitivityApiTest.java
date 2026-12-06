package com.nabd.hms.clinical;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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

/** IDC-028: sensitivity labels on write (AC1, AC2), the author's mark (AC3) and the resumable backfill (AC4). AC5 is FhirMapperTest. */
class Idc028SensitivityApiTest extends ApiTestBase {

    @Autowired
    SensitivityBackfillJob backfill;

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private record Visit(SeededTenant tenant, UUID roleId, String token, String patientId, String queueEntryId, String noteId) {
    }

    /** A doctor in a department with this specialty, a checked-in patient and a draft note. */
    private Visit visit(String specialty, String n) {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        if (specialty != null) {
            inTenantTx(tenant.id(), () -> jdbc.update("UPDATE departments SET specialty_code = ? WHERE tenant_id = ?", specialty, tenant.id()));
        }
        SeededStaff doc = seedStaff(tenant, roleId, "doc" + n + "@idc28.com", "+91960028000" + n, false);
        String token = loginAndGetAccessToken(doc);
        exchange("/v1/doctors/" + doc.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7,
                "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "S" + n, "phone", "+91999992800" + n, "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> note = exchange("/v1/clinical/notes/" + qe, HttpMethod.PATCH,
                authedJsonBody(token, Map.of("subjective", "Low mood", "plan", "")), Map.class);
        assertThat(note.getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Visit(tenant, roleId, token, patientId, qe, (String) note.getBody().get("id"));
    }

    private ResponseEntity<Map> mark(String token, String type, String id, List<String> categories) {
        return exchange("/v1/clinical/" + type + "/" + id + "/sensitivity", HttpMethod.POST,
                authedJsonBody(token, Map.of("categories", categories, "reason", "Patient asked")), Map.class);
    }

    private List<String> stored(UUID tenantId, String table, String id) {
        String joined = inTenantTx(tenantId, () -> jdbc.queryForObject(
                "SELECT array_to_string(sensitivity, ',') FROM " + table + " WHERE id = ?::uuid", String.class, id));
        return joined.isEmpty() ? List.of() : List.of(joined.split(","));
    }

    @Test
    void ac1_aNoteInAPsychiatryDepartmentIsLabelledMentalHealth() {
        Visit v = visit("psychiatry", "1");
        ResponseEntity<Map> again = exchange("/v1/clinical/notes/" + v.queueEntryId(), HttpMethod.PATCH,
                authedJsonBody(v.token(), Map.of("subjective", "Low mood, better", "plan", "")), Map.class);
        assertThat(again.getBody().get("sensitivity")).isEqualTo(List.of("mental_health"));
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).containsExactly("mental_health");
        // the event carries ids and categories only, published once (the second save changed nothing)
        List<String> payloads = inTenantTx(v.tenant().id(), () -> jdbc.queryForList(
                "SELECT payload::text FROM outbox_events WHERE event_type = 'clinical.record.sensitivity_changed.v1'", String.class));
        assertThat(payloads).hasSize(1);
        assertThat(payloads.get(0)).contains("\"resourceType\": \"notes\"", v.noteId(), "mental_health", v.tenant().id().toString())
                .doesNotContain("Low mood");
    }

    @Test
    void ac2_aConditionCodedB20LabelsTheConditionAndTheEncountersNote() {
        Visit v = visit(null, "2");
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).isEmpty();
        ResponseEntity<Map> add = exchange("/v1/clinical/patients/" + v.patientId() + "/conditions", HttpMethod.POST,
                authedJsonBody(v.token(), Map.of("condition", "B20 HIV disease", "reviewDueDate", "2030-01-01")), Map.class);
        assertThat(add.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(stored(v.tenant().id(), "chronic_conditions", (String) add.getBody().get("id"))).containsExactly("hiv_sti");
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).containsExactly("hiv_sti");
    }

    @Test
    void conditionsCarryAStructuredIcdCodeThatDecidesTheFloorNotTheFreeText() {
        Visit v = visit(null, "6");
        String path = "/v1/clinical/patients/" + v.patientId() + "/conditions";
        ResponseEntity<Map> coded = exchange(path, HttpMethod.POST,
                authedJsonBody(v.token(), Map.of("condition", "Viral illness", "icd10Code", "b20")), Map.class);
        assertThat(coded.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(coded.getBody().get("icd10Code")).isEqualTo("B20");
        assertThat(stored(v.tenant().id(), "chronic_conditions", (String) coded.getBody().get("id"))).containsExactly("hiv_sti");
        // a code typed into the text does not label a condition whose structured code says otherwise
        ResponseEntity<Map> other = exchange(path, HttpMethod.POST,
                authedJsonBody(v.token(), Map.of("condition", "Hypertension (not B20)", "icd10Code", "I10")), Map.class);
        assertThat(stored(v.tenant().id(), "chronic_conditions", (String) other.getBody().get("id"))).isEmpty();
        // not an ICD-10 shape: refused, nothing stored
        assertThat(exchange(path, HttpMethod.POST, authedJsonBody(v.token(), Map.of("condition", "x", "icd10Code", "HIV")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void anAllergyShowsItsLabelsAndTheAuthorCanUnmarkThem() {
        Visit v = visit(null, "7");
        ResponseEntity<Map> add = exchange("/v1/clinical/patients/" + v.patientId() + "/allergies", HttpMethod.POST,
                authedJsonBody(v.token(), Map.of("substance", "Penicillin", "severity", "mild")), Map.class);
        assertThat(add.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) add.getBody().get("id");
        assertThat(mark(v.token(), "allergies", id, List.of("genetic")).getBody().get("sensitivity")).isEqualTo(List.of("genetic"));
        List<Map> list = exchange("/v1/clinical/patients/" + v.patientId() + "/allergies", HttpMethod.GET, authed(v.token()), List.class).getBody();
        assertThat(list.get(0).get("sensitivity")).isEqualTo(List.of("genetic"));
        assertThat(mark(v.token(), "allergies", id, List.of()).getBody().get("sensitivity")).isEqualTo(List.of());
        assertThat(stored(v.tenant().id(), "patient_allergies", id)).isEmpty();
    }

    @Test
    void ac3_theAuthorsMarkIsStoredAuditedIdempotentAndCannotRemoveTheFloor() {
        Visit v = visit("psychiatry", "3");
        ResponseEntity<Map> first = mark(v.token(), "notes", v.noteId(), List.of("sexual_violence"));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().get("sensitivity")).isEqualTo(List.of("mental_health", "sexual_violence"));
        ResponseEntity<Map> repeat = mark(v.token(), "notes", v.noteId(), List.of("sexual_violence"));
        assertThat(repeat.getBody().get("sensitivity")).isEqualTo(List.of("mental_health", "sexual_violence"));
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).containsExactly("mental_health", "sexual_violence");
        assertThat(inTenantTx(v.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? "
                + "AND action = 'clinical_record.sensitivity_marked' AND after->>'reason' = 'Patient asked'", Integer.class, v.tenant().id())))
                .isEqualTo(1);

        // unmarking removes the author's label, never the floor
        ResponseEntity<Map> unmark = mark(v.token(), "notes", v.noteId(), List.of());
        assertThat(unmark.getBody().get("sensitivity")).isEqualTo(List.of("mental_health"));
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).containsExactly("mental_health");
    }

    @Test
    void onlyTheAuthorOrCareTeamMarks_unknownCategoriesAndOtherTenantsAreRefused() {
        Visit v = visit(null, "4");
        SeededStaff other = seedStaff(v.tenant(), v.roleId(), "doc5@idc28.com", "+919600280005", false);
        ResponseEntity<Map> notAuthor = mark(loginAndGetAccessToken(other), "notes", v.noteId(), List.of("genetic"));
        assertThat(notAuthor.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(notAuthor.getBody().get("type")).asString().contains("not-author");

        assertThat(mark(v.token(), "notes", v.noteId(), List.of("astrology")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mark(v.token(), "invoices", v.noteId(), List.of("genetic")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        Visit b = visit(null, "6");
        assertThat(mark(b.token(), "notes", v.noteId(), List.of("genetic")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).isEmpty();
    }

    @Test
    void ac4_theBackfillLabelsExistingRowsAndResumesFromItsCheckpoint() {
        Visit v = visit("psychiatry", "7");
        String conditionId = (String) exchange("/v1/clinical/patients/" + v.patientId() + "/conditions", HttpMethod.POST,
                authedJsonBody(v.token(), Map.of("condition", "Z21 asymptomatic HIV", "reviewDueDate", "2030-01-01")), Map.class).getBody().get("id");
        // rows written before labelling existed
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        su.update("UPDATE clinical_notes SET sensitivity = '{}' WHERE tenant_id = ?", v.tenant().id());
        su.update("UPDATE chronic_conditions SET sensitivity = '{}' WHERE tenant_id = ?", v.tenant().id());

        backfill.run(v.tenant().id(), 1, 1); // stopped after one batch: the note
        assertThat(stored(v.tenant().id(), "clinical_notes", v.noteId())).containsExactly("hiv_sti", "mental_health");
        assertThat(stored(v.tenant().id(), "chronic_conditions", conditionId)).isEmpty();
        Map<String, Object> notes = su.queryForMap("SELECT last_id::text AS last_id, rows_done, finished_at FROM sensitivity_backfill_progress "
                + "WHERE tenant_id = ? AND resource = 'notes'", v.tenant().id());
        assertThat(notes.get("last_id")).isEqualTo(v.noteId());
        assertThat(notes.get("finished_at")).isNull();

        backfill.run(v.tenant().id(), 1, Integer.MAX_VALUE); // resumes after the note, then finishes every resource
        assertThat(stored(v.tenant().id(), "chronic_conditions", conditionId)).containsExactly("hiv_sti");
        assertThat(su.queryForObject("SELECT rows_done FROM sensitivity_backfill_progress WHERE tenant_id = ? AND resource = 'notes'",
                Long.class, v.tenant().id())).isEqualTo(1L); // the note was not walked twice
        assertThat(su.queryForObject("SELECT count(*) FROM sensitivity_backfill_progress WHERE tenant_id = ? AND finished_at IS NOT NULL",
                Integer.class, v.tenant().id())).isEqualTo(6);
        assertThat(backfill.run(v.tenant().id(), 1, Integer.MAX_VALUE)).isZero(); // a finished tenant is skipped

        // RLS: another tenant sees none of this tenant's checkpoints
        Visit b = visit(null, "8");
        assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM sensitivity_backfill_progress WHERE tenant_id = ?", Integer.class, v.tenant().id()))).isZero();
    }
}
