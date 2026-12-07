package com.nabd.hms.exchange.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PHL-034: the e-Rx network. The issuing clinic publishes a manifest at sign (clinic, prescriber, medicines and quantities, never the patient);
 * another clinic's pharmacy looks it up and claims lines. Every call runs in the caller's tenant transaction and goes through the
 * V4940 SECURITY DEFINER functions, which take the tenant from the session and never from an argument.
 */
public interface RxNetwork {

    /** @param lineRef the issuer's prescription item id; qty = everything the line may dispense (the quantity once plus once per refill) */
    record Line(String lineRef, String drug, String sig, BigDecimal qty) {
    }

    record Remaining(String lineRef, String drug, String sig, BigDecimal qty, BigDecimal remaining) {
    }

    /** lines and prescriber are null when the Rx was issued in another region (nothing but the fact is shown, so it is treated as paper). */
    record Manifest(UUID issuerTenantId, String issuerClinic, String prescriberName, String prescriberRegNo, Instant signedAt, Instant validUntil,
                    Instant revokedAt, boolean crossRegion, List<Remaining> lines, Instant lastClaimAt, String lastClaimant) {
    }

    record Claim(String claimantDisplayName, Instant claimedAt) {
    }

    /** The issuer's tenant publishes its signed Rx; a repeat changes nothing. */
    void publish(UUID rxId, String prescriberName, String prescriberRegNo, Instant signedAt, Instant validUntil, List<Line> lines);

    /** The issuer withdraws its Rx: later lookups say revoked and every claim is refused. */
    void revoke(UUID rxId);

    /** What another clinic's pharmacy may see; empty for an unknown Rx or one this tenant issued itself. */
    Optional<Manifest> lookup(UUID rxId);

    /** The issuer's view of who dispensed its Rx: pharmacy display names and dates, never a patient. */
    List<Claim> claimsFor(UUID rxId);
}
