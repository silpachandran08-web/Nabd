package com.nabd.hms.common;

/**
 * The provisioning job's WhatsApp step. COM-017: a clinic's own number is connected later by its owner (embedded signup), so the step
 * only has to leave the clinic able to send: {@link SharedNumberWabaProvisioningGateway} in prod, {@link LoggingWabaProvisioningGateway} elsewhere.
 */
public interface WabaProvisioningGateway {
    void provisionNumber(String tenantSlug);
}
