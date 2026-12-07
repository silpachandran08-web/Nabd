package com.nabd.hms.queue.api;

import java.util.UUID;

/**
 * CLN-013: the visit module's command for a doctor's referral. Opens a waiting leg of the same encounter in the target
 * department, parented to the referring leg, in the caller's transaction (so the referral row and the leg commit together).
 * The referring leg is left as it is (it is still billed). 409 NO_DOCTOR_ON_DUTY when nobody in the department is in today.
 */
public interface VisitReferrals {

    record Leg(UUID queueEntryId, UUID doctorId, int tokenNumber) {
    }

    /** @param toDoctorId null = the on-duty doctor of the department with the shortest open queue; set = that doctor, who must be on duty. */
    Leg openReferredLeg(UUID tenantId, UUID staffId, UUID fromQueueEntryId, UUID toDepartmentId, UUID toDoctorId, String reason);
}
