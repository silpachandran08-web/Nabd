package com.nabd.hms.insurance.web;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** FIN-038: request and response shapes of the cashless claims under /v1/insurance/claims. Money is in minor units of the claim's currency. */
public final class ClaimDtos {

    private ClaimDtos() {
    }

    /** preauthId: the approved FIN-037 pre-auth this claim finalises; documentIds: the claim pack and discharge documents (files of this clinic). */
    @Schema(name = "Fin038ClaimRequest")
    public record ClaimRequest(@NotNull UUID invoiceId, UUID preauthId, @Size(max = 20) List<@NotNull UUID> documentIds) {
    }

    /** One short-pay reason: what the insurer did not pay and why (reasonCode is the insurer's code). */
    @Schema(name = "Fin038Deduction")
    public record DeductionRequest(@NotNull @Min(1) Long amountMinor, @NotBlank @Size(max = 64) String reasonCode, @Size(max = 500) String reason) {
    }

    /** settlementRef is the insurer's remittance reference: posting the same reference twice changes nothing. */
    @Schema(name = "Fin038SettlementRequest")
    public record SettlementRequest(@NotBlank @Size(max = 100) String settlementRef, @NotNull @Min(0) Long paidMinor,
                                    @Size(max = 20) List<@Valid DeductionRequest> deductions) {
    }

    /** noticeRef is the insurer's rejection notice reference (idempotent like a settlement). */
    @Schema(name = "Fin038RejectionRequest")
    public record RejectionRequest(@NotBlank @Size(max = 100) String noticeRef, @NotBlank @Size(max = 64) String reasonCode, @Size(max = 500) String reason) {
    }

    @Schema(name = "Fin038QueryReply")
    public record QueryReplyRequest(@NotBlank @Size(max = 2000) String message) {
    }

    @Schema(name = "Fin038ClaimLine")
    public record ClaimLine(UUID id, UUID invoiceLineId, String codeSystem, String code, long claimedMinor, Long approvedMinor, String denialCode) {
    }

    @Schema(name = "Fin038ClaimDeduction")
    public record ClaimDeduction(UUID id, long amountMinor, String reasonCode, String reason, String decision, Instant createdAt) {
    }

    @Schema(name = "Fin038ClaimEvent")
    public record ClaimEvent(UUID id, String kind, String fromStatus, String toStatus, String message, Instant createdAt) {
    }

    /** outstandingMinor = claimed - paid: what the payer still owes on the invoice's payer share (a deduction waiting for a decision is still owed). */
    @Schema(name = "Fin038ClaimSummary")
    public record ClaimSummary(UUID claimId, UUID invoiceId, UUID patientId, UUID preauthId, UUID payerId, String payerName, String status, String externalRef,
                               String currency, long claimedMinor, Long approvedMinor, long paidMinor, long deductedMinor, long outstandingMinor,
                               Instant submittedAt, Instant settledAt, String failureReason) {
    }

    /** replayed: the settlement reference was already posted, nothing more was recorded. */
    @Schema(name = "Fin038ClaimDetail")
    public record ClaimDetail(UUID patientId, ClaimSummary claim, List<ClaimLine> lines, List<ClaimDeduction> deductions, List<ClaimEvent> events, boolean replayed) {
    }

    @Schema(name = "Fin038ClaimList")
    public record ClaimList(List<ClaimSummary> items, String nextCursor) {
    }

    /** Outstanding per ageing bucket, by days since submission on the asOf clinic date. */
    @Schema(name = "Fin038ReceivableBuckets")
    public record Buckets(long days0to30Minor, long days31to60Minor, long days61to90Minor, long daysOver90Minor, long totalMinor) {
    }

    @Schema(name = "Fin038PayerReceivable")
    public record PayerReceivable(UUID payerId, String payerName, String currency, int claimCount, Buckets buckets) {
    }

    @Schema(name = "Fin038Receivables")
    public record Receivables(LocalDate asOf, List<PayerReceivable> items) {
    }
}
