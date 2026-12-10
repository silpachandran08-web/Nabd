package com.nabd.hms.organization.api;

import java.util.UUID;

/** ADM-005: lets another module tell the activation funnel that a wizard step failed (ids and an error code only, never patient data).
 * Joins the caller's transaction; the control plane opens a support ticket on the second failed attempt of the whatsapp or import step. */
public interface SetupStepReporter {

    void failed(UUID tenantId, String step, String errorCode);
}
