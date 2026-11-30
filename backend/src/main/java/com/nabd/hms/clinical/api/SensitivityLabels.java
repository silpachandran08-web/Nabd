package com.nabd.hms.clinical.api;

import java.util.UUID;

/** IDC-028: labelling on write for clinical rows another module writes (lab results). Implemented by clinical.SensitivityLabeler. */
public interface SensitivityLabels {

    /**
     * Adds the floor labels (department specialty, ICD-10 codes) the row is missing and never removes one. Call inside the
     * write's tenant transaction, after the write. @param resourceType notes, prescriptions, conditions, documents, allergies, lab-results
     */
    void label(UUID tenantId, String resourceType, UUID id);
}
