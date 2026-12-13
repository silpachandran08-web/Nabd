package com.nabd.hms.pharmacy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * PHL-037: an offline bill is already paid and handed over when it syncs, so for two Rx findings the gate records the finding
 * instead of refusing the bill: an Rx-only item without a valid link (rx_unlinked) and an Rx line already fully dispensed
 * elsewhere (rx_already_dispensed). Every other refusal (unsigned, revoked, expired, wrong patient, refill too soon, paper Rx) still
 * refuses. Active only between {@link #begin()} and {@link #end()} on the sync thread; the normal checkout never sees it.
 */
public final class OfflineGateRelax {

    record Finding(String type, String chargeCode, String reason, java.util.UUID rxItemId, java.util.UUID paperRxLineId) {
    }

    /** gate refusal type -> conflict type; anything not listed keeps refusing */
    private static final Map<String, String> RELAXED = Map.of("rx-required", "rx_unlinked", "rx-quantity-exhausted", "rx_already_dispensed",
            "REFILLS_EXHAUSTED", "rx_already_dispensed", "rx-claimed-elsewhere", "rx_already_dispensed");
    static final String UNVERIFIED_LICENCE = "unverified_licence";
    private static final ThreadLocal<List<Finding>> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<java.time.Instant> SOLD_AT = new ThreadLocal<>();

    private OfflineGateRelax() {
    }

    static void begin(java.time.Instant soldAt) {
        ACTIVE.set(new ArrayList<>());
        SOLD_AT.set(soldAt);
    }

    static List<Finding> end() {
        List<Finding> f = ACTIVE.get();
        ACTIVE.remove();
        SOLD_AT.remove();
        return f == null ? List.of() : f;
    }

    /** PHL-038: the device's sale time while an offline bill is being synced, else null (the register stamps it and marks the row recorded late). */
    public static java.time.Instant soldAt() {
        return SOLD_AT.get();
    }

    /** true when the finding was recorded and the bill goes on; false when this is a normal checkout or the refusal is not relaxed. */
    static boolean collect(String gateType, String chargeCode, java.util.UUID rxItemId, java.util.UUID paperRxLineId) {
        List<Finding> f = ACTIVE.get();
        String type = RELAXED.get(gateType);
        if (f == null || type == null) return false;
        f.add(new Finding(type, chargeCode, gateType, rxItemId, paperRxLineId));
        return true;
    }

    /** IN4-O10: true (once per bill) while an offline bill syncs: the unverified drug licence is a finding for the operator, the register row is still written. */
    static boolean collectUnverifiedLicence() {
        List<Finding> f = ACTIVE.get();
        if (f == null) return false;
        if (f.stream().noneMatch(x -> x.type().equals(UNVERIFIED_LICENCE))) f.add(new Finding(UNVERIFIED_LICENCE, "controlled-register", "VERIFICATION_REQUIRED", null, null));
        return true;
    }

    /** Billing asks while it writes the invoice lines: this line had no valid Rx link (rx_unlinked), so it is stored unlinked and marked. */
    public static boolean unlinked(String chargeCode, java.util.UUID rxItemId, java.util.UUID paperRxLineId) {
        List<Finding> f = ACTIVE.get();
        return f != null && f.stream().anyMatch(x -> x.type().equals("rx_unlinked") && x.chargeCode().equals(chargeCode)
                && java.util.Objects.equals(x.rxItemId(), rxItemId) && java.util.Objects.equals(x.paperRxLineId(), paperRxLineId));
    }
}
