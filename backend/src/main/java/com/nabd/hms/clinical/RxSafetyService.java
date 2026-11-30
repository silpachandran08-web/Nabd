package com.nabd.hms.clinical;

import com.nabd.hms.shared.persistence.PrimaryOnly;
import java.time.LocalDate;
import java.util.List;

import static com.nabd.hms.clinical.AllergyModels.AllergyRow;

/**
 * PLT-034 / ADR-13: the port PrescriptionService asks for a line's safety findings (allergy, pregnancy/lactation,
 * controlled substance). Pure: no I/O, no decisions; the caller loads the inputs and owns the decision/sign flow.
 * LocalRulesRxSafetyService is the only implementation (the region safety dictionary plus coded allergy ids); a drug
 * knowledge-base adapter would be a second one.
 */
@PrimaryOnly // OPS-011: safety read, never from the replica
public interface RxSafetyService {

    /** One finding on a line. requiresDecision = signing is blocked until a named reason is recorded. tier (CLN-033) is
     * null as the checks return a finding (requiresDecision is then the built-in rule) and set by AlertTierService.apply. */
    record Finding(String kind, String severity, String message, String matched, boolean requiresDecision,
                   RxInteractionRules.Detail interaction, String tier) {

        /** Allergy, pregnancy and controlled findings: no other medicine involved. */
        Finding(String kind, String severity, String message, String matched, boolean requiresDecision) {
            this(kind, severity, message, matched, requiresDecision, null, null);
        }

        Finding(String kind, String severity, String message, String matched, boolean requiresDecision,
                RxInteractionRules.Detail interaction) {
            this(kind, severity, message, matched, requiresDecision, interaction, null);
        }
    }

    /** DOC-033: the checks run on the generic text AND the brand text (and CLN-021 coded ids); findings are not duplicated. */
    List<Finding> checkLine(String drugName, String brandName, DrugCoding.Codes codes, List<AllergyRow> allergies,
                            PrescriptionRepository.PatientProfile profile, SafetyDictionary dict, LocalDate today);

    /** CLN-032: drug-drug interaction and duplicate-therapy findings per draft line (same order as draft; a null entry is
     * an uncoded line) against the lines above it and the patient's active medicines. Pure, like checkLine: the caller
     * loads the medicines and the knowledge-base rows. */
    List<List<Finding>> checkInteractions(List<RxInteractionRules.Med> draft, List<RxInteractionRules.Med> active, RxInteractionRules.Kb kb);

    /** Two findings (or a finding and a stored decision) are about the same thing: case- and space-insensitive. */
    static boolean sameMatch(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }
}
