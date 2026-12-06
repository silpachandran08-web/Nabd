package com.nabd.hms.lab;

import com.nabd.hms.lab.LabResultDtos.Entry;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PHL-055: partner labs and send-out manifests. Ids, accessions, statuses and the partner's costs only: no patient data. */
public final class LabSendOutDtos {

    private LabSendOutDtos() {
    }

    /** costList: the partner's price per test code. linkedTenantRef: set when the partner is a Nabd lab (electronic mirror, not built yet). */
    @Schema(name = "LabPartnerLabRequest")
    public record PartnerRequest(@NotBlank @Size(max = 120) String name, @Size(max = 120) String accreditation, @Size(max = 200) String contact,
                                 @Size(max = 64) String linkedTenantRef, @NotNull @Min(1) @Max(43200) Integer tatMinutes,
                                 Map<@NotBlank @Size(max = 40) String, @NotNull @DecimalMin("0") BigDecimal> costList) {
    }

    @Schema(name = "LabPartnerLab")
    public record Partner(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                          String accreditation, String contact, String linkedTenantRef,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int tatMinutes,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, BigDecimal> costList) {
    }

    /** sampleIds: the collected samples to send; every test on them goes. */
    @Schema(name = "LabSendOutRequest")
    public record SendOutRequest(@NotNull UUID partnerLabId, @NotEmpty @Size(max = 200) List<@NotNull UUID> sampleIds) {
    }

    @Schema(name = "LabSendOutCreated")
    public record Created(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID manifestId) {
    }

    @Schema(name = "LabSendOutLine")
    public record Line(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderItemId, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sampleId,
                       @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accession, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String testCode,
                       String partnerRef, BigDecimal cost, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status, UUID resultDocumentId) {
    }

    /** overdue: not completed and past dueAt (dispatch plus the partner's TAT, transit included). */
    @Schema(name = "LabSendOut")
    public record SendOut(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID partnerLabId,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String partnerName, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant dispatchedAt, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant dueAt,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean overdue, Instant completedAt,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Line> lines) {
    }

    /**
     * Attach what the partner returned. documentId: the uploaded partner PDF; orderItemIds: the tests that PDF covers (needed with documentId
     * when results are not typed); results: the values the technician enters or confirms (the same entries as PHL-047). At least one of them.
     */
    @Schema(name = "LabSendOutResultsRequest")
    public record ResultsRequest(UUID documentId, @Size(max = 100) List<@NotNull UUID> orderItemIds, @Size(max = 100) List<@NotNull @Valid Entry> results) {
    }
}
