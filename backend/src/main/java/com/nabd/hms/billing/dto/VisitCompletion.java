package com.nabd.hms.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CLN-010: POST /v1/visits/{queueEntryId}/complete, the solo doctor's one-tap close of a visit from the phone. */
public final class VisitCompletion {

    private VisitCompletion() {
    }

    /** reason is a code (same pattern as a recall reason code), never free text: it may reach a patient message. */
    @Schema(name = "VisitCompleteFollowUp")
    public record FollowUp(@Min(1) @Max(730) int inDays, @Pattern(regexp = "^[a-z0-9_.-]{1,64}$") String reason) {
    }

    @Schema(name = "VisitCompletePayment")
    public record Payment(@NotNull @Pattern(regexp = "cash|upi_link") String method) {
    }

    @Schema(name = "VisitCompleteShare")
    public record Share(boolean rx, boolean receipt) {
    }

    @Schema(name = "VisitCompleteRequest")
    public record Request(@Valid FollowUp followUp, @NotNull @Valid Payment payment, @NotNull @Valid Share share) {
    }

    /** status is checkout_pending only when the department's flow has another billing stop; warnings are codes of steps that did not run
     * (follow_up_failed, payment_failed, payment_link_failed, rx_share_failed, receipt_share_failed, receipt_after_payment, rx_not_signed). */
    @Schema(name = "VisitCompleteResponse")
    public record Response(UUID invoiceId, UUID paymentLinkId, String paymentUrl, String qrPayload, Instant linkExpiresAt, String status,
                           boolean paid, boolean rxShared, boolean receiptShared, boolean followUpSet, List<String> warnings) {
    }
}
