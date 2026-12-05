package com.nabd.hms.pharmacy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

class PharmacyModels {

    record PharmacyItemRow(UUID id, String code, String name, boolean isRx, String hsnCode, BigDecimal price,
                            BigDecimal taxRatePercent, int stockQty, boolean active, String drugId,
                            String scheduleClass, String registerType, String genericName, Integer packSize, String unit, boolean inHouse,
                            Boolean priceInclusiveOfTax, boolean zeroRated, BigDecimal mrp, boolean coldChain, boolean returnable,
                            Integer reorderLevel, String gtin) {
    }

    record RuleRow(String code, String label, boolean requiresRx, String register, boolean duplicateRxCopy, Integer retentionYears,
                   boolean refillSelfServeAllowed, String drugMasterFlag,
                   boolean dispenseAckRequired, boolean pharmacistWarning) { // PHL-023
    }

    record SettingsRow(String mode, Instant modeChangedAt, String licenceJson, UUID pharmacistInChargeStaffId, UUID alertRecipientStaffId) {
    }

    record StockMovementRow(UUID id, long seq, String kind, int delta, int qtyBefore, int qtyAfter, String reason, UUID actorId,
                             String actorName, Instant occurredAt, UUID batchId, String batchNo, String sourceType, UUID sourceId) {
    }

    /** NB-179: a signed prescription whose visit hasn't reached checkout yet. */
    record DispensingQueueRow(UUID prescriptionId, UUID queueEntryId, UUID patientId, String patientName,
                               String doctorName, Instant signedAt, int token) {
    }

    record DispensingItemRow(String drugName, String dosage, String frequency, String duration, String instructions,
                              Integer stockQty) {
    }
}
