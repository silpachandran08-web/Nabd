package com.nabd.hms.engagement.api;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-059: how billing (which owns the money) learns who earned a referral reward and tells engagement it was issued. Runs in the caller's
 * tenant transaction (TenantScope.run). Billing decides "paid" from its own invoice; engagement decides cap and eligibility.
 */
public interface ReferralRewards {

    /** An attribution whose referred patient has a completed first visit and is not decided yet. */
    record Waiting(UUID attributionId, UUID entryId) {
    }

    /** What billing issues. amountMinor is set for discount and wallet_credit; addonChargeCode for addon (billing prices it from its catalogue). */
    record Reward(UUID attributionId, UUID referrerPatientId, String rewardType, Long amountMinor, String addonChargeCode, Instant expiresAt) {
    }

    /** Empty while the programme is off. */
    List<Waiting> waiting(int limit);

    /** Decides one waiting attribution once billing saw the visit paid: empty when it was capped, already decided or the programme is off. Publishes engagement.referral.qualified.v1. */
    Optional<Reward> qualify(UUID attributionId);

    /** Billing issued the credit (rewardRef = its id): the attribution becomes rewarded. */
    void rewarded(UUID attributionId, UUID rewardRef);
}
