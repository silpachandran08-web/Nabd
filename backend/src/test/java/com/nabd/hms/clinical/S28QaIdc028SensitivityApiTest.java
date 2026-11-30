package com.nabd.hms.clinical;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.exchange.api.ConsultFhir.Consult;
import com.nabd.hms.exchange.api.ConsultFhir.Encounter;
import com.nabd.hms.exchange.api.ConsultFhir.Facility;
import com.nabd.hms.exchange.api.ConsultFhir.Note;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;
import com.nabd.hms.exchange.api.ConsultFhir.Practitioner;
import com.nabd.hms.exchange.api.ConsultFhir.Prescription;
import com.nabd.hms.exchange.api.ConsultFhir.RxLine;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S28 QA for IDC-028 (independent of Idc028SensitivityApiTest). Covers: ICD/specialty boundaries, labelling on write per
 * table, the floor on unmark, the DB check constraint, the mark endpoint (permission, not-author, idempotent, audited,
 * cross-tenant), the backfill (all rows in one run, re-run changes nothing, tenant isolation), the event (once per change,
 * no PHI) and the FHIR meta.security code of each of the six categories.
 */
class S28QaIdc028SensitivityApiTest extends ApiTestBase {

    @Autowired
    SensitivityBackfillJob backfill;

    private static final String EVENT = "clinical.record.sensitivity_changed.v1";

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private record Doc(SeededTenant tenant, UUID roleId, SeededStaff staff, String token) {
    }

    private record Visit(Doc doc, String patientId, String queueEntryId) {
    }

    private Doc doctor(String specialty, String n) {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        if (specialty != null) {
            inTenantTx(tenant.id(), () -> jdbc.update("UPDATE departments SET specialty_code = ? WHERE tenant_id = ?", specialty, tenant.id()));
        }
        SeededStaff doc = seedStaff(tenant, roleId, "qa" + n + "@idc28qa.com", "+9196002810" + n, false);
        String token = loginAndGetAccessToken(doc);
        exchange("/v1/doctors/" + doc.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7,
                "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
        return new Doc(tenant, roleId, doc, token);
    }

    private Visit checkIn(Doc d, String n) {
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(d.token(), Map.of(
                "name", "Qa Patient " + n, "phone", "+9199999281" + n, "dob", "1990-01-01", "gender", "female", "confirmedNotDuplicate", true)), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(d.token(), Map.of(
                "patientId", patientId, "doctorId", d.staff().id().toString())), Map.class).getBody().get("id");
        return new Visit(d, patientId, qe);
    }

    private ResponseEntity<Map> saveNote(Visit v, String subjective, String diagnosis) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("subjective", subjective);
        body.put("plan", "");
        if (diagnosis != null) body.put("diagnosis", diagnosis);
        ResponseEntity<Map> r = exchange("/v1/clinical/notes/" + v.queueEntryId(), HttpMethod.PATCH, authedJsonBody(v.doc().token(), body), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r;
    }

    private ResponseEntity<Map> mark(String token, String type, String id, List<String> categories, String reason) {
        return exchange("/v1/clinical/" + type + "/" + id + "/sensitivity", HttpMethod.POST,
                authedJsonBody(token, Map.of("categories", categories, "reason", reason)), Map.class);
    }

    private List<String> stored(UUID tenantId, String table, String id) {
        String joined = inTenantTx(tenantId, () -> jdbc.queryForObject(
                "SELECT array_to_string(sensitivity, ',') FROM " + table + " WHERE id = ?::uuid", String.class, id));
        return joined.isEmpty() ? List.of() : List.of(joined.split(","));
    }

    private List<String> events(UUID tenantId, String resourceId) {
        return inTenantTx(tenantId, () -> jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE event_type = ? "
                + "AND payload->>'resourceId' = ? ORDER BY id", String.class, EVENT, resourceId));
    }

    private int audits(UUID tenantId, String entityId) {
        return inTenantTx(tenantId, () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? "
                + "AND action = 'clinical_record.sensitivity_marked' AND entity_id = ?::uuid", Integer.class, tenantId, entityId));
    }

    // ---------- ICD and specialty rules (pure) ----------

    @Test
    void icdRulesMatchTheirRangesAndNotTheNeighbours() {
        // HIV: B20-B24 and Z21, not B19/B25/Z20/Z22
        for (String c : List.of("B20", "B24", "b20.1", "B22.7", "Z21", "z21.")) {
            assertThat(SensitivityRules.forIcdText(c)).as(c).containsExactly("hiv_sti");
        }
        for (String c : List.of("B19", "B25", "B2", "B200", "Z20", "Z22", "Z29", "Z40", "Z3")) {
            assertThat(SensitivityRules.forIcdText(c)).as(c).isEmpty();
        }
        // F: mental health; F10-F19 also substance use
        assertThat(SensitivityRules.forIcdText("f32.1")).containsExactly("mental_health");
        assertThat(SensitivityRules.forIcdText("F09")).containsExactly("mental_health");
        assertThat(SensitivityRules.forIcdText("F20.0")).containsExactly("mental_health");
        assertThat(SensitivityRules.forIcdText("F10")).containsExactlyInAnyOrder("mental_health", "substance_use");
        assertThat(SensitivityRules.forIcdText("f19.9")).containsExactlyInAnyOrder("mental_health", "substance_use");
        assertThat(SensitivityRules.forIcdText("Dx (F32), see notes")).containsExactly("mental_health");
        assertThat(SensitivityRules.forIcdText("Depression F32.")).containsExactly("mental_health");
        // reproductive: any O code, Z30-Z39
        for (String c : List.of("O00", "o99.8", "Z30", "Z34.0", "Z39", "z37")) {
            assertThat(SensitivityRules.forIcdText(c)).as(c).containsExactly("reproductive");
        }
        // code-like tokens inside words or clinical shorthand are not codes
        assertThat(SensitivityRules.forIcdText("SpO2 98, COVID-19 negative, HbA1c 6.1, G6PD normal, vitamin B12 low")).isEmpty();
        // the union across several codes
        assertThat(SensitivityRules.forIcdText("B20; F32; O80")).containsExactly("hiv_sti", "mental_health", "reproductive");
    }

    @Test
    void specialtyFloorAndUnknownSpecialty() {
        assertThat(SensitivityRules.forSpecialty("PSYCHIATRY")).containsExactly("mental_health");
        assertThat(SensitivityRules.forSpecialty("Sexual Health")).containsExactly("hiv_sti");
        assertThat(SensitivityRules.forSpecialty("ivf")).containsExactly("reproductive");
        assertThat(SensitivityRules.forSpecialty("general_medicine")).isEmpty();
        assertThat(SensitivityRules.floor("ivf", "F10")).containsExactly("mental_health", "reproductive", "substance_use");
    }

    // ---------- AC5: FHIR meta.security for each category ----------

    @Test
    void ac5_eachOfTheSixCategoriesMapsToItsHl7SecurityCode() {
        Map<String, String> expected = Map.of("mental_health", "PSY", "hiv_sti", "HIV", "reproductive", "SEX",
                "substance_use", "ETH", "genetic", "GDIS", "sexual_violence", "SDV");
        for (Map.Entry<String, String> e : expected.entrySet()) {
            JsonNode sec = composition(List.of(e.getKey())).get("meta").get("security");
            JsonNode rxSec = resource(List.of(e.getKey()), "MedicationRequest").get("meta").get("security");
            assertThat(rxSec.get(0).get("code").asString()).as("rx " + e.getKey()).isEqualTo(e.getValue());
            assertThat(sec.size()).as(e.getKey()).isEqualTo(1);
            assertThat(sec.get(0).get("system").asString()).isEqualTo("http://terminology.hl7.org/CodeSystem/v3-ActCode");
            assertThat(sec.get(0).get("code").asString()).as(e.getKey()).isEqualTo(e.getValue());
            assertThat(sec.get(0).get("display").asString()).isNotBlank();
        }
        JsonNode all = composition(List.copyOf(expected.keySet())).get("meta").get("security");
        List<String> codes = new ArrayList<>();
        all.forEach(n -> codes.add(n.get("code").asString()));
        assertThat(codes).containsExactlyInAnyOrderElementsOf(expected.values());
        assertThat(composition(List.of()).get("meta").has("security")).isFalse();
    }

    private static JsonNode composition(List<String> labels) {
        return resource(labels, "Composition");
    }

    private static JsonNode resource(List<String> labels, String type) {
        UUID dr = UUID.nameUUIDFromBytes("qa-dr".getBytes());
        Consult c = new Consult(new Facility(UUID.nameUUIDFromBytes("qa-f".getBytes()), "Test Clinic", "IN-TEST-HFR-1"),
                new Patient(UUID.nameUUIDFromBytes("qa-p".getBytes()), "MRN-QA", "Test Patient", "female", LocalDate.of(1990, 1, 1), null, null),
                new Encounter(UUID.nameUUIDFromBytes("qa-e".getBytes()), "completed", Instant.parse("2026-02-01T05:00:00Z"), dr),
                new Note(UUID.nameUUIDFromBytes("qa-n".getBytes()), dr, Instant.parse("2026-02-01T05:20:00Z"), "Test", null, null, null, null,
                        List.of(), labels),
                new Prescription(dr, Instant.parse("2026-02-01T05:21:00Z"), List.of(new RxLine(UUID.nameUUIDFromBytes("qa-l".getBytes()),
                        "Test drug", null, "1 tab", null, "OD", "5 days", "oral", null, java.math.BigDecimal.ONE, "tab")), labels),
                List.of(new Practitioner(dr, "Dr Test", "71-0000-0000-0001", "TEST/REG/1")));
        List<ObjectNode> out = FhirMapper.map(c);
        return out.stream().filter(r -> type.equals(r.get("resourceType").asString())).findFirst().orElseThrow();
    }

    // ---------- DB check constraint ----------

    @Test
    void theCheckConstraintGuardsEveryLabelledTableAndRejectsAnUnknownCategory() {
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        assertThat(su.queryForList("SELECT conrelid::regclass::text FROM pg_constraint WHERE contype = 'c' AND conname LIKE '%sensitivity_chk'",
                String.class)).containsExactlyInAnyOrder("clinical_notes", "prescriptions", "chronic_conditions", "clinical_documents",
                "patient_allergies", "lab_results");
        Visit v = checkIn(doctor(null, "1"), "01");
        String noteId = (String) saveNote(v, "Test", null).getBody().get("id");
        assertThatThrownBy(() -> su.update("UPDATE clinical_notes SET sensitivity = '{astrology}' WHERE id = ?::uuid", noteId))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("clinical_notes_sensitivity_chk");
        assertThatThrownBy(() -> su.update("UPDATE clinical_notes SET sensitivity = NULL WHERE id = ?::uuid", noteId))
                .isInstanceOf(DataAccessException.class);
        assertThat(stored(v.doc().tenant().id(), "clinical_notes", noteId)).isEmpty();
    }

    // ---------- Labelling on write per table ----------

    @Test
    void prescriptionsDocumentsConditionsAndNotesAreLabelledOnWrite_allergiesHaveNoFloor() {
        Doc d = doctor("psychiatry", "2");
        Visit v = checkIn(d, "02");
        UUID t = d.tenant().id();

        ResponseEntity<Map> rx = exchange("/v1/clinical/prescriptions/" + v.queueEntryId(), HttpMethod.PATCH, authedJsonBody(d.token(), Map.of(
                "items", List.of(Map.of("drugName", "Sertraline", "dosage", "50mg", "frequency", "OD", "duration", "30 days")))), Map.class);
        assertThat(rx.getStatusCode()).isEqualTo(HttpStatus.OK);
        String rxId = inTenantTx(t, () -> jdbc.queryForObject("SELECT id::text FROM prescriptions WHERE queue_entry_id = ?::uuid", String.class, v.queueEntryId()));
        assertThat(stored(t, "prescriptions", rxId)).containsExactly("mental_health");

        ResponseEntity<Map> doc = exchange("/v1/clinical/visits/" + v.queueEntryId() + "/documents", HttpMethod.POST,
                authedJsonBody(d.token(), Map.of("type", "referral", "body", Map.of("referredTo", "Cardiology"))), Map.class);
        assertThat(doc.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(stored(t, "clinical_documents", (String) doc.getBody().get("id"))).containsExactly("mental_health");

        // a condition carries only its own ICD floor (no department), F10 adds substance use
        ResponseEntity<Map> cond = exchange("/v1/clinical/patients/" + v.patientId() + "/conditions", HttpMethod.POST,
                authedJsonBody(d.token(), Map.of("condition", "F10.2 alcohol dependence", "reviewDueDate", "2030-01-01")), Map.class);
        assertThat(cond.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String condId = (String) cond.getBody().get("id");
        assertThat(stored(t, "chronic_conditions", condId)).containsExactly("mental_health", "substance_use");

        // AC2 ordering: the condition came first; the note written afterwards in the same visit still takes its codes
        String noteId = (String) saveNote(v, "Test", null).getBody().get("id");
        assertThat(stored(t, "clinical_notes", noteId)).containsExactly("mental_health", "substance_use");

        // allergies: no rule labels them; the author's mark does
        ResponseEntity<Map> allergy = exchange("/v1/clinical/patients/" + v.patientId() + "/allergies", HttpMethod.POST,
                authedJsonBody(d.token(), Map.of("substance", "Penicillin", "severity", "severe", "reaction", "rash")), Map.class);
        assertThat(allergy.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String allergyId = (String) allergy.getBody().get("id");
        assertThat(stored(t, "patient_allergies", allergyId)).isEmpty();
        assertThat(mark(d.token(), "allergies", allergyId, List.of("genetic"), "Inherited reaction").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(stored(t, "patient_allergies", allergyId)).containsExactly("genetic");

        // the floor: unmarking a prescription or a condition keeps the rule-derived labels
        // since the D1 fix the visit's F10 condition is part of the draft prescription's floor too
        assertThat(mark(d.token(), "prescriptions", rxId, List.of(), "Not sensitive").getBody().get("sensitivity"))
                .isEqualTo(List.of("mental_health", "substance_use"));
        assertThat(mark(d.token(), "conditions", condId, List.of(), "Not sensitive").getBody().get("sensitivity"))
                .isEqualTo(List.of("mental_health", "substance_use"));
        assertThat(stored(t, "chronic_conditions", condId)).containsExactly("mental_health", "substance_use");
    }

    @Test
    void aDiagnosisCodeOnTheNoteLabelsIt_eventOncePerChangeWithoutPhi_markOnASignedNoteIsAuditedAndKeepsTheFloor() {
        Doc d = doctor(null, "3");
        Visit v = checkIn(d, "03");
        UUID t = d.tenant().id();
        String noteId = (String) saveNote(v, "Hears voices at night", null).getBody().get("id");
        assertThat(stored(t, "clinical_notes", noteId)).isEmpty();
        assertThat(events(t, noteId)).isEmpty();

        ResponseEntity<Map> coded = saveNote(v, "Hears voices at night", "f32.1 moderate depression");
        assertThat(coded.getBody().get("sensitivity")).isEqualTo(List.of("mental_health"));
        saveNote(v, "Hears voices at night, calmer", "f32.1 moderate depression"); // autosave, label unchanged
        List<String> ev = events(t, noteId);
        assertThat(ev).hasSize(1);
        Map<?, ?> payload = objectMapper.readValue(ev.get(0), Map.class);
        assertThat(payload.keySet().stream().map(String::valueOf).toList()).containsExactlyInAnyOrder("tenantId", "resourceType", "resourceId", "categories", "version");
        assertThat(payload.get("tenantId")).isEqualTo(t.toString());
        assertThat(payload.get("resourceType")).isEqualTo("notes");
        assertThat(payload.get("categories")).isEqualTo(List.of("mental_health"));
        assertThat(ev.get(0)).doesNotContain("voices", "depression", "Qa Patient", "f32", v.patientId());

        // mark adds; a repeat is a no-op (no event, no audit)
        assertThat(mark(d.token(), "notes", noteId, List.of("sexual_violence"), "Disclosed assault").getBody().get("sensitivity"))
                .isEqualTo(List.of("mental_health", "sexual_violence"));
        assertThat(mark(d.token(), "notes", noteId, List.of("sexual_violence"), "Disclosed assault").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(events(t, noteId)).hasSize(2);
        assertThat(audits(t, noteId)).isEqualTo(1);
        assertThat(events(t, noteId).get(1)).doesNotContain("Disclosed assault");

        // the label still reaches a signed note; unmark keeps the ICD floor; the reason is audited
        assertThat(exchange("/v1/clinical/notes/" + v.queueEntryId() + "/sign", HttpMethod.POST, authed(d.token()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> unmark = mark(d.token(), "notes", noteId, List.of(), "Entered in error");
        assertThat(unmark.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(unmark.getBody().get("sensitivity")).isEqualTo(List.of("mental_health"));
        assertThat(stored(t, "clinical_notes", noteId)).containsExactly("mental_health");
        assertThat(audits(t, noteId)).isEqualTo(2);
        assertThat(inTenantTx(t, () -> jdbc.queryForObject("SELECT after->>'reason' FROM audit_log WHERE tenant_id = ? AND entity_id = ?::uuid "
                + "AND action = 'clinical_record.sensitivity_marked' ORDER BY id DESC LIMIT 1", String.class, t, noteId)))
                .isEqualTo("Entered in error");
        assertThat(events(t, noteId)).hasSize(3);
    }

    /** IDC-028-D1 (medium): the prescriptions facts query has no ICD source, so an HIV visit's prescription carries no hiv_sti label. */
    @Test // IDC-028-D1 fixed: the prescription takes the visit note's ICD floor
    void d1_aPrescriptionInAVisitCodedB20IsLabelledHivSti() {
        Doc d = doctor(null, "0");
        Visit v = checkIn(d, "05");
        saveNote(v, "Test", "B20 HIV disease");
        assertThat(exchange("/v1/clinical/prescriptions/" + v.queueEntryId(), HttpMethod.PATCH, authedJsonBody(d.token(), Map.of(
                "items", List.of(Map.of("drugName", "Test drug", "dosage", "1 tab", "frequency", "OD", "duration", "30 days")))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String rxId = inTenantTx(d.tenant().id(), () -> jdbc.queryForObject("SELECT id::text FROM prescriptions WHERE queue_entry_id = ?::uuid",
                String.class, v.queueEntryId()));
        assertThat(stored(d.tenant().id(), "prescriptions", rxId)).contains("hiv_sti");
    }

    // ---------- The mark endpoint's guards ----------

    @Test
    void markNeedsClinicalEditTheCareTeamAReasonAndTheSameTenant() {
        Doc d = doctor(null, "4");
        Visit v = checkIn(d, "04");
        UUID t = d.tenant().id();
        String noteId = (String) saveNote(v, "Test", null).getBody().get("id");

        UUID viewOnly = seedRole(t, "Viewer", false, new ModuleGrant("patients", true, false, false, false, false, false, false),
                new ModuleGrant("clinical", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(d.tenant(), viewOnly, "qa5@idc28qa.com", "+919600281005", false));
        assertThat(mark(viewer, "notes", noteId, List.of("genetic"), "Family history").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        String outsider = loginAndGetAccessToken(seedStaff(d.tenant(), d.roleId(), "qa6@idc28qa.com", "+919600281006", false));
        ResponseEntity<Map> notAuthor = mark(outsider, "notes", noteId, List.of("genetic"), "Family history");
        assertThat(notAuthor.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(notAuthor.getBody().get("type")).asString().contains("not-author");

        assertThat(mark(d.token(), "notes", noteId, List.of("genetic"), "  ").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mark(d.token(), "notes", noteId, List.of("GENETIC"), "Family history").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mark(d.token(), "notes", UUID.randomUUID().toString(), List.of("genetic"), "Family history").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        Doc other = doctor(null, "7");
        assertThat(mark(other.token(), "notes", noteId, List.of("genetic"), "Family history").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(stored(t, "clinical_notes", noteId)).isEmpty();
        assertThat(audits(t, noteId)).isZero();
        assertThat(events(t, noteId)).isEmpty();
    }

    // ---------- AC4: backfill ----------

    @Test
    void ac4_backfillLabelsAllRowsInOneRun_aRerunChangesNothing_andTouchesNoOtherTenant() {
        Doc a = doctor("psychiatry", "8");
        Visit a1 = checkIn(a, "08");
        Visit a2 = checkIn(a, "18");
        Visit a3 = checkIn(a, "28");
        List<String> aNotes = List.of(a1, a2, a3).stream().map(v -> (String) saveNote(v, "Test", null).getBody().get("id")).toList();
        Doc b = doctor("psychiatry", "9");
        Visit b1 = checkIn(b, "09");
        String bNote = (String) saveNote(b1, "Test", null).getBody().get("id");
        UUID ta = a.tenant().id();
        UUID tb = b.tenant().id();

        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        su.update("UPDATE clinical_notes SET sensitivity = '{}' WHERE tenant_id IN (?, ?)", ta, tb);

        // stop after one batch of one row, then resume: every row labelled, nothing walked twice
        backfill.run(ta, 1, 1);
        assertThat(aNotes.stream().filter(id -> !stored(ta, "clinical_notes", id).isEmpty()).count()).isEqualTo(1);
        backfill.run(ta, 1, Integer.MAX_VALUE);
        aNotes.forEach(id -> assertThat(stored(ta, "clinical_notes", id)).as(id).containsExactly("mental_health"));
        assertThat(su.queryForObject("SELECT rows_done FROM sensitivity_backfill_progress WHERE tenant_id = ? AND resource = 'notes'",
                Long.class, ta)).isEqualTo(3L);

        // tenant B: untouched, no checkpoint rows, and cannot see A's
        assertThat(stored(tb, "clinical_notes", bNote)).isEmpty();
        assertThat(su.queryForObject("SELECT count(*) FROM sensitivity_backfill_progress WHERE tenant_id = ?", Integer.class, tb)).isZero();
        assertThat(inTenantTx(tb, () -> jdbc.queryForObject("SELECT count(*) FROM sensitivity_backfill_progress", Integer.class))).isZero();

        // a full re-run from scratch (checkpoints cleared) changes nothing and publishes nothing
        int eventsBefore = su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = ?", Integer.class, ta, EVENT);
        su.update("DELETE FROM sensitivity_backfill_progress WHERE tenant_id = ?", ta);
        assertThat(backfill.run(ta, 2, Integer.MAX_VALUE)).isGreaterThanOrEqualTo(3);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = ?", Integer.class, ta, EVENT))
                .isEqualTo(eventsBefore);
        aNotes.forEach(id -> assertThat(stored(ta, "clinical_notes", id)).containsExactly("mental_health"));
        // and a re-run with the checkpoints in place walks nothing
        assertThat(backfill.run(ta, 2, Integer.MAX_VALUE)).isZero();

        // B's own run labels B
        backfill.run(tb, 500, Integer.MAX_VALUE);
        assertThat(stored(tb, "clinical_notes", bNote)).containsExactly("mental_health");
    }
}
