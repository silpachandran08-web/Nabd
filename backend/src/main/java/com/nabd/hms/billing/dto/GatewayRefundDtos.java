package com.nabd.hms.billing.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** FIN-021: refund an approved request back to the original payment (gateway) or by hand (cash). Amounts in major units. */
public final class GatewayRefundDtos {

    private GatewayRefundDtos() {
    }

    public record RefundToSourceRequest(@NotNull UUID paymentId, @NotNull @DecimalMin(value = "0.01") BigDecimal amount) {
    }

    /** status processing, or failed when the gateway refused the request outright (failureReason then says why). */
    public record Started(UUID gatewayRefundId, String status, String failureReason) {
    }

    public record Attempt(UUID gatewayRefundId, BigDecimal amount, String status, String failureReason, Instant createdAt, Instant completedAt) {
    }

    /** One refund-to payment of the request: what it was, what went back, what is in flight and what is left. */
    public record Source(UUID paymentId, String method, boolean gateway, BigDecimal allocated, BigDecimal refunded, BigDecimal processing,
                         BigDecimal remaining, List<Attempt> attempts) {
    }

    public record Sources(UUID refundRequestId, String currency, String status, List<Source> sources) {
    }
}
