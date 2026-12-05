package com.nabd.hms.billing.dues;

import io.swagger.v3.oas.annotations.media.Schema;

/** FIN-014: the clinic's dues automation switches (both off by default). */
public record DuesSettings(Integer autoRemindDays, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean leakageDigestEnabled) {
}
