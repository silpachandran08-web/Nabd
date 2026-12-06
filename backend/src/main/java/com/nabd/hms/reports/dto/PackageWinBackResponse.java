package com.nabd.hms.reports.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * ADM-049: counts only (no patient data). Each lapsed package is one candidate; requested + alreadyRequested + skippedNoConsent +
 * skippedNoName + heldNoTemplate = candidates.
 *
 * @param heldNoTemplate not sent because the clinic has no approved package_winback template yet; asking again later sends them
 */
@Schema(name = "PackageWinBackResponse")
public record PackageWinBackResponse(int candidates, int requested, int alreadyRequested, int skippedNoConsent, int skippedNoName, int heldNoTemplate) {
}
