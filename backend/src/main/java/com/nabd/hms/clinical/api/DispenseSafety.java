package com.nabd.hms.clinical.api;

import java.util.List;
import java.util.UUID;

/** PHL-017: the pharmacist's safety check of what is about to be dispensed, through the same rules as prescribing (allergy,
 * pregnancy and lactation, controlled, drug interaction and duplicate therapy) against the patient's current record. */
public interface DispenseSafety {

    /** ref = the caller's key for the line (the prescription item); drugId = the stocked item's drug master id (null = free text). */
    @io.swagger.v3.oas.annotations.media.Schema(name = "DispenseSafetyItem")
    record Item(String ref, String drugName, String drugId) {
    }

    /** code = stable id of the finding (kind:severity:matched); requiresDecision = the dispense is blocked until a reason is recorded. */
    record Alert(String ref, String code, String kind, String severity, String message, boolean requiresDecision) {
    }

    /** Findings per item (any order); an item with none has no entry. prescriptionId is excluded from the patient's active medicines. */
    List<Alert> check(UUID patientId, UUID prescriptionId, List<Item> items);
}
