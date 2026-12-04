package com.nabd.hms.billing.dues;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** FIN-014: autoRemindDays null switches the automatic reminder off. */
public record DuesSettingsRequest(@Min(1) @Max(90) Integer autoRemindDays, boolean leakageDigestEnabled) {
}
