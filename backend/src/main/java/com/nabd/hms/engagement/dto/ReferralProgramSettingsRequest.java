package com.nabd.hms.engagement.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * COM-059: PUT /v1/setup/referral-program. rewardType is a String on purpose: anything but discount, addon or wallet_credit (cash, payout,
 * a bank transfer) is answered 422 CASH_NOT_ALLOWED, never silently accepted. amountMinor is the credit in minor units (discount and wallet_credit);
 * addonChargeCode is the free add-on's catalogue code (addon). advertisingPermitAcknowledged is needed to turn the programme on where the region requires a permit.
 */
@Schema(name = "ReferralProgramSettingsRequest")
public record ReferralProgramSettingsRequest(boolean enabled, @Size(max = 30) String rewardType, Long amountMinor, @Size(max = 40) String addonChargeCode,
                                             Integer monthlyCap, Integer expiryDays, Boolean advertisingPermitAcknowledged) {
}
