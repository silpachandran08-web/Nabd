package com.nabd.hms.insurance.api;

import java.util.Optional;
import java.util.UUID;

/**
 * FIN-038: what a claim may know of the cashless pre-authorisation (FIN-037) it is linked to. FIN-037 implements this port in its own
 * service; FIN-038 holds only the pre-auth's id (claims.preauth_id, a loose reference) and asks here whether it is approved. Without an
 * implementation a claim cannot name a pre-auth (422 PREAUTH_UNVERIFIABLE): it never trusts an id it cannot check.
 */
public interface ApprovedPreauthSource {

    /** @param externalRef the partner's reference, sent with the claim; approvedMinor in minor units of {@code currency} */
    record Approved(UUID id, UUID payerId, UUID patientId, String externalRef, long approvedMinor, String currency) {
    }

    /** The pre-auth when it is approved (fully or partly) and belongs to this tenant; empty for an unknown, pending or rejected one. */
    Optional<Approved> approved(UUID tenantId, UUID preauthId);
}
