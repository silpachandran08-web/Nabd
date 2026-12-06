package com.nabd.hms.engagement.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;

/** COM-059: the clinic's referral programme. advertisingPermitRequired is true where the clinic's region requires it (programme off by default, owner sees the permit note). currency and minorUnits are the clinic's, so the screen can show the credit in major units. */
@Schema(name = "ReferralProgramSettingsResponse")
public record ReferralProgramSettingsResponse(boolean enabled, String rewardType, Long amountMinor, String addonChargeCode, int monthlyCap, int expiryDays,
                                              boolean advertisingPermitRequired, Instant advertisingPermitAcknowledgedAt, List<String> rewardTypes,
                                              String currency, int minorUnits) {
}
