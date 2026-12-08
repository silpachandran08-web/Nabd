package com.nabd.hms.insurance.web;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * FIN-037: request and response shapes of /v1/insurance/preauths. Amounts in requests are major units of the clinic's region
 * currency (never a currency code: the server takes it from the regions table); amounts in responses are minor units.
 */
public final class PreauthDtos {

    private PreauthDtos() {
    }

    @Schema(name = "Fin037ProcedureInput")
    public record ProcedureInput(@Size(max = 40) String code, @NotBlank @Size(max = 200) String description) {
    }

    @Schema(name = "Fin037PreauthRequest")
    public record PreauthRequest(@NotNull UUID visitId, @NotNull UUID policyId,
                                 @NotEmpty @Size(max = 10) List<@Pattern(regexp = "^[A-Z][0-9]{2}(\\.[A-Z0-9]{1,4})?$", flags = Pattern.Flag.CASE_INSENSITIVE) String> diagnosisCodes,
                                 @NotEmpty @Size(max = 20) List<@Valid ProcedureInput> procedures,
                                 @NotNull @DecimalMin("0.01") @Digits(integer = 12, fraction = 3) BigDecimal estimatedAmount,
                                 @Size(max = 20) List<UUID> documentIds) {
    }

    @Schema(name = "Fin037EnhancementRequest")
    public record EnhancementRequest(@NotNull @DecimalMin("0.01") @Digits(integer = 12, fraction = 3) BigDecimal additionalAmount,
                                     @NotBlank @Size(max = 1000) String reason, @Size(max = 20) List<UUID> documentIds) {
    }

    @Schema(name = "Fin037QueryResponseRequest")
    public record QueryResponseRequest(@NotBlank @Size(max = 2000) String text, @Size(max = 20) List<UUID> documentIds) {
    }

    @Schema(name = "Fin037PackageCheckRequest")
    public record PackageCheckRequest(@NotNull UUID policyId, @NotEmpty @Size(max = 20) List<@Valid ProcedureInput> procedures) {
    }

    @Schema(name = "Fin037PackageRequest")
    public record PackageRequest(@NotBlank @Size(max = 40) String code, @NotBlank @Size(max = 200) String name,
                                 @NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 3) BigDecimal rate) {
    }

    /** inPackage is null unless the payer is a government scheme; a procedure outside the package is flagged before submission. */
    @Schema(name = "Fin037ProcedureView")
    public record ProcedureView(String code, String description, Boolean inPackage, String packageName, Long packageRateMinor) {
    }

    @Schema(name = "Fin037PackageCheck")
    public record PackageCheck(boolean governmentScheme, List<ProcedureView> procedures, List<String> outsidePackage) {
    }

    @Schema(name = "Fin037PackageItem")
    public record PackageItem(UUID id, String code, String name, long rateMinor) {
    }

    @Schema(name = "Fin037PackageList")
    public record PackageList(List<PackageItem> items) {
    }

    @Schema(name = "Fin037Created")
    public record Created(UUID preauthId, String status, String externalRef, List<String> outsidePackage) {
    }

    @Schema(name = "Fin037EnhancementCreated")
    public record EnhancementCreated(UUID enhancementId, String status) {
    }

    /** slaDueAt: when the insurer's decision-time target ends (null = the market sets none); patientShareEstimateMinor is null until decided. */
    @Schema(name = "Fin037Preauth")
    public record Preauth(UUID id, UUID patientId, String patientName, UUID visitId, UUID policyId, String payerName, String payerKind, UUID parentId, String externalRef,
                          String status, List<String> diagnosisCodes, List<ProcedureView> procedures, String reason, long requestedMinor, Long approvedMinor,
                          String currency, List<UUID> documentIds, String queryText, Instant slaDueAt, boolean slaBreached, int attempts, String lastError,
                          Long patientShareEstimateMinor, Instant decidedAt, Instant createdAt) {
    }

    @Schema(name = "Fin037PreauthList")
    public record PreauthList(List<Preauth> items, Instant asOf) {
    }

    @Schema(name = "Fin037Event")
    public record Event(UUID id, String kind, String message, List<UUID> documentIds, Long approvedMinor, UUID actorId, Instant createdAt) {
    }

    /** cumulative*: the pre-auth and its approved enhancements together; patientShareEstimateMinor = requested minus approved of the decided ones, never below 0. */
    @Schema(name = "Fin037PreauthDetail")
    public record PreauthDetail(UUID patientId, Preauth preauth, List<Preauth> enhancements, List<Event> events, long cumulativeApprovedMinor, long cumulativeRequestedMinor,
                                Long patientShareEstimateMinor, Instant asOf) {
    }
}
