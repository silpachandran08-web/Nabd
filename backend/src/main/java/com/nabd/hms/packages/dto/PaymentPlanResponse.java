package com.nabd.hms.packages.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** FIN-026: the plan on an instance. subState is 'payment_pending' while any instalment is unpaid, else null. */
public record PaymentPlanResponse(
        String id, String kind, String status, String subState, BigDecimal total, String currency, String taxPoint,
        Instant agreedAt, String agreedChannel, List<Instalment> schedule
) {
    public record Instalment(int seq, LocalDate dueOn, BigDecimal amount, String status, Instant paidAt) {
    }
}
