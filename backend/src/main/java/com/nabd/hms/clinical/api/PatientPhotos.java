package com.nabd.hms.clinical.api;

import java.util.UUID;

/** CLN-049: files a photo the patient sent themselves (through a follow-up upload link) in the dermatology timeline. Runs in the caller's transaction, bound to the clinic. */
public interface PatientPhotos {

    /**
     * Binds the clean, scanned image upload to the patient and registers it under the patient's active photo consent as 'patient submitted'.
     * @throws com.nabd.hms.common.ApiException 409 PHOTO_CONSENT_REQUIRED without an active consent; 422 UPLOAD_NOT_CLEAN
     */
    UUID addPatientSubmitted(UUID patientId, UUID uploadId);
}
