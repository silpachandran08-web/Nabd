package com.nabd.hms.clinical;

import java.time.Instant;
import java.util.UUID;

final class PrescriptionModels {

    private PrescriptionModels() {
    }

    /** allergySnapshotJson (DOC-R3): prescriptions.allergy_snapshot as text; null for drafts and pre-V79 signed rows. */
    record PrescriptionRow(UUID id, UUID queueEntryId, UUID patientId, UUID doctorId, String status,
                            Instant createdAt, Instant signedAt, String allergySnapshotJson, String safetyDictionaryVersion,
                            UUID signedBy, String signedByRegistrationNo, Instant revokedAt,
                            String cdsSource, String cdsRuleVersionsJson) {
    }

    record PrescriptionItemRow(UUID id, UUID prescriptionId, String drugName, String dosage, String frequency,
                                String duration, String instructions, String allergyOverrideReason, int displayOrder,
                                String overridesJson, String brandName, String sigPattern, String route,
                                java.math.BigDecimal quantity, String quantityUnit, String drugId, String genericName,
                                // CLN-024: requested (draft) or applied (signed) validity days, null = class default / none; refills after the first dispense
                                Integer validityDays, int refillsAllowed,
                                // PHL-016: the prescriber forbids a pharmacist substitution (set on the draft, final once signed)
                                boolean noSubstitution,
                                // CLN-057: line_kind plus the remedy / herbal JSON text (null for the other kinds)
                                String lineKind, String remedyJson, String herbalJson) {
    }

    /** DOC-033: tenant-scoped drug name suggestion (see DrugSuggestionResponse). */
    record DrugSuggestionRow(String name, String source, String code, Boolean inStock, Boolean prescriptionOnly,
                              String drugId, String brand, String strength, String form, java.util.List<String> generic,
                              java.util.List<String> schedule) {
    }

    /** NB-114: a saved prescription set — doctorId null means a clinic default, visible to every doctor. */
    record FavouriteSetRow(UUID id, UUID doctorId, String name, Instant createdAt, boolean shared, Instant updatedAt,
                            Instant lastUsedAt, String ownerName) {
    }

    record FavouriteSetItemRow(UUID id, String drugName, String dosage, String frequency, String duration,
                                String instructions, int displayOrder, String brandName, String sigPattern, String route,
                                java.math.BigDecimal quantity, String quantityUnit, String drugId, String genericName) {
    }
}
