package com.nabd.hms.lab.api;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-015: what the doctor's results inbox (clinical) may ask of the lab: released results by id, the critical-value clock of a result,
 * and closing that clock when the doctor acknowledges. The escalation itself stays the lab's (PHL-050). */
public interface LabReleasedResults {

    /** flag is the lab's stored code (N, H, L, HH, LL, C, A) or null when no reference band applied; the inbox maps it. */
    record Released(UUID resultId, UUID orderId, UUID patientId, UUID orderingDoctorId, String flag, String testName, String value, String unit,
                    Instant releasedAt) {
    }

    /** Only results that are validated and released; any other id is left out. */
    List<Released> released(UUID tenantId, Collection<UUID> resultIds);

    /** ackDeadline = when the alert was raised plus the lab's acknowledgement limit (PHL-050). */
    record CriticalClock(UUID alertId, String status, Instant ackDeadline) {
    }

    /** The newest alert of the result; empty when none was raised. */
    Optional<CriticalClock> criticalClock(UUID tenantId, UUID resultId);

    /** Acknowledges the open alert of the result with the doctor's read-back, which stops the escalation. False when none is open (already closed). */
    boolean acknowledgeCritical(UUID tenantId, UUID staffId, String ip, UUID resultId, String readBack);
}
