package com.nabd.hms.exchange.api;

import com.nabd.hms.exchange.api.ConsultFhir.Facility;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * IDC-056 (extends IDC-055): the rest of the clinical record as FHIR R4 resources with the same mapper ({@code FhirMapper}):
 * Observation (vitals, lab values), DiagnosticReport, AllergyIntolerance, Condition, Immunization, DocumentReference. Each row's IDC-028
 * sensitivity labels become meta.security HL7 v3-ActCode. Pure: takes already-loaded rows, no database. Every result starts with
 * the Patient so references resolve; wrapping in a document Bundle with a Composition is the caller's job (IDC-044).
 *
 * <p>Like {@link ConsultFhir} this is a system read: the caller must have checked consent and purpose and must record the disclosure.
 * The caller also decides which rows are in scope: this mapper never widens a request, it only maps what it is given.
 */
public interface ClinicalFhir {

    /** ABDM health-information types and the resources each one carries (OPConsultation and Prescription are mapped by {@link ConsultFhir}). */
    enum HiType {
        OP_CONSULTATION("OPConsultation", "Composition", "Encounter", "MedicationRequest", "AllergyIntolerance", "Condition"),
        PRESCRIPTION("Prescription", "MedicationRequest"),
        DIAGNOSTIC_REPORT("DiagnosticReport", "DiagnosticReport", "Observation"),
        DISCHARGE_SUMMARY("DischargeSummary", "DocumentReference"),
        IMMUNIZATION_RECORD("ImmunizationRecord", "Immunization"),
        HEALTH_DOCUMENT_RECORD("HealthDocumentRecord", "DocumentReference"),
        WELLNESS_RECORD("WellnessRecord", "Observation");

        public final String abdm;
        private final List<String> resourceTypes;

        HiType(String abdm, String... resourceTypes) {
            this.abdm = abdm;
            this.resourceTypes = List.of(resourceTypes);
        }

        /** Clinical resource types of this hiType, Patient and the consult-mapper types included where they apply. */
        public List<String> resourceTypes() {
            return resourceTypes;
        }

        /** @throws IllegalArgumentException for a hiType ABDM does not define (or one Nabd does not map): never a silent empty set */
        public static HiType of(String abdm) {
            for (HiType t : values()) {
                if (t.abdm.equals(abdm)) return t;
            }
            throw new IllegalArgumentException("unsupported hiType");
        }
    }

    /** Labels are the IDC-028 categories (mental_health, hiv_sti, ...); vitals and immunisations have no label column today. */
    record Vitals(UUID id, Instant recordedAt, BigDecimal heightCm, BigDecimal weightKg, Integer bpSystolic, Integer bpDiastolic,
                  Integer pulseBpm, BigDecimal tempCelsius, Integer spo2Percent) {
    }

    /** @param status lab_results.status: only released and amended results are mapped; @param flag N, H, L, HH, LL, C or A; @param loinc the test's LOINC code (PHL-041), null when none */
    record LabResult(UUID id, String testName, BigDecimal valueNumeric, String valueText, String unit, String flag, String comment,
                     String status, Instant effectiveAt, List<String> sensitivity, String loinc) {
        /** PHL-051: without a LOINC code (the test master's loinc is optional): the observation code is text only. */
        public LabResult(UUID id, String testName, BigDecimal valueNumeric, String valueText, String unit, String flag, String comment,
                         String status, Instant effectiveAt, List<String> sensitivity) {
            this(id, testName, valueNumeric, valueText, unit, flag, comment, status, effectiveAt, sensitivity, null);
        }
    }

    /** @param status released maps to final, amended (PHL-051: a corrected version) to amended, superseded rows are not mapped; @param resultIds the LabResult ids the report lists */
    record LabReport(UUID id, String title, String status, Instant issuedAt, List<UUID> resultIds, List<String> sensitivity) {
    }

    record Allergy(UUID id, String substance, String severity, String reaction, boolean active, Instant recordedAt, List<String> sensitivity) {
    }

    /** @param status active or resolved */
    record Condition(UUID id, String condition, String status, Instant recordedAt, List<String> sensitivity) {
    }

    record Immunisation(UUID id, String vaccineName, String dose, String route, String site, String lotNumber, LocalDate expiryDate,
                        Instant administeredAt) {
    }

    /** @param docType visit_summary, referral, certificate, imported_history or discharge_summary; @param status only issued is mapped; @param text the issued document as plain text */
    record Document(UUID id, String docType, String status, Instant issuedAt, String text, List<String> sensitivity) {
    }

    record Records(Facility facility, Patient patient, List<Vitals> vitals, List<LabResult> labResults, List<LabReport> labReports,
                   List<Allergy> allergies, List<Condition> conditions, List<Immunisation> immunisations, List<Document> documents) {
    }

    /** Patient first, then only the resource types of {@code hiType} built from the matching rows. */
    List<ObjectNode> map(HiType hiType, Records records);
}
