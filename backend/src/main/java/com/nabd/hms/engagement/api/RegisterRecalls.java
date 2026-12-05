package com.nabd.hms.engagement.api;

import java.time.LocalDate;
import java.util.UUID;

/** CLN-046: called by the specialty registers in their overdue pass (same transaction, bound tenant). */
public interface RegisterRecalls {

    /** Creates the pending recall (source 'register', reason register_review) for an overdue register review; a second call for the same enrolment adds nothing. Returns true when one was created. */
    boolean reviewOverdue(UUID tenantId, UUID patientId, UUID enrolmentId, LocalDate dueOn);
}
