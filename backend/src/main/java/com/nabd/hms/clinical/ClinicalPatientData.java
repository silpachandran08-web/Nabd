package com.nabd.hms.clinical;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-047: what the clinical module hands over in a patient's data export (its own tables only; see PatientDataExporter). */
@Component
class ClinicalPatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "clinical";
    }

    @Override
    public List<Table> tables() {
        // only signed notes, signed prescriptions and issued documents leave the clinic: a draft is not part of the record yet
        Table notes = Table.of("clinical_notes").where("t.status = 'signed'").retain("clinical");
        Table rx = Table.of("prescriptions").where("t.status = 'signed'").retain("clinical");
        return List.of(Table.of("visit_intake_submissions").omit("answers_enc").delete(), Table.of("visit_intake_offers").delete(), // COM-047 (patient-reported answers; confirmed allergies live in the register)
                notes,
                Table.child("note_amendments", "note_id", notes).retain("clinical"),
                rx,
                Table.child("prescription_items", "prescription_id", rx).retain("clinical"),
                Table.of("clinical_documents").where("t.status = 'issued'").retain("clinical"),
                Table.of("vitals").retain("clinical"),
                Table.of("rx_purchase_reports").delete(), // CLN-027: the patient's own answers; deleted on erasure, never in the clinical exchange
                Table.of("patient_reported_medicines").retain("clinical"), // PLT-048-D1: was declared by no module
                Table.of("chronic_conditions").retain("clinical"),
                Table.of("patient_allergies").retain("clinical"),
                Table.of("patient_allergy_assessments").retain("clinical"),
                Table.of("patient_allergy_events").retain("clinical"),
                Table.of("patient_pregnancy_status").retain("clinical"),
                Table.of("patient_pregnancy_events").retain("clinical"),
                Table.of("clinical_photos").retain("clinical"),
                Table.of("photo_consents").retain("consent"),
                Table.of("dental_chart_entries").retain("clinical"),
                Table.of("dental_chart_events").retain("clinical"),
                Table.of("dental_chair_notes").retain("clinical"),
                Table.of("dental_images").retain("clinical"),
                Table.of("dental_plans").retain("clinical"),
                Table.of("visit_attachments").retain("clinical"),
                Table.of("result_reviews").retain("clinical"), // CLN-015: who reviewed which result, with the critical read-back; a clinical record, kept on erasure
                Table.of("referrals").retain("clinical"), // W17 CI: declared by no module
                Table.of("visit_diagnoses").retain("clinical"), // CLN-012: coded diagnoses of a visit; a clinical record, kept on erasure
                Table.of("register_enrolments").retain("clinical"),
                Table.of("teleconsult_sessions").retain("clinical")); // CLN-059: consent and identity checks and call times of a teleconsult; part of the visit record
    }
}
