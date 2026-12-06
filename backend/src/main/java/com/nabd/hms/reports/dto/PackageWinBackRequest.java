package com.nabd.hms.reports.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;
import java.util.UUID;

/** ADM-049: the same window the expiry-loss report was run with (clinic days; default the last 30 days). */
@Schema(name = "PackageWinBackRequest")
public record PackageWinBackRequest(LocalDate from, LocalDate to, UUID branch) {
}
