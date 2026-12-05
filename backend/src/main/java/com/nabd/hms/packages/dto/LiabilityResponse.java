package com.nabd.hms.packages.dto;

import java.math.BigDecimal;

public record LiabilityResponse(
        long activePatientPackages, long sessionsOwed, BigDecimal remainingListValue,
        BigDecimal remainingAllocatedValue, long inGracePeriod, long expiringIn30Days,
        BigDecimal potentialExpiryLoss, long refundsAwaitingApproval,
        /* FIN-026: instalment packages, paid and unpaid portions of the live plans, shown separately */
        BigDecimal instalmentsPaid, BigDecimal instalmentsUnpaid
) {
}
