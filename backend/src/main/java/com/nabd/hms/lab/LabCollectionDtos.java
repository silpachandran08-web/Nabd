package com.nabd.hms.lab;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-045: sample collection. */
public final class LabCollectionDtos {

    private LabCollectionDtos() {
    }

    /** method: how the collector confirmed patient identity (name_dob, name_phone, name_mr_number, etc). */
    @Schema(name = "LabIdentityCheck")
    public record IdentityCheck(@NotNull @Pattern(regexp = "^[a-z_]{1,32}$") String method) {
    }

    /** container: type from the test catalogue (EDTA, plain, SST, etc). testItemIds: order items this container serves. */
    @Schema(name = "LabCollectionContainerRequest")
    public record ContainerRequest(@NotBlank @Size(max = 64) String container,
                                   @NotEmpty List<@NotNull UUID> testItemIds) {
    }

    /**
     * identityCheck: how the collector verified the patient. fastingHours: actual fasting duration before collection (null = not asked).
     * containers: grouped by sample type, in order of draw from catalogue. collectedAt: when samples were drawn.
     */
    @Schema(name = "LabCollectionRequest")
    public record CollectionRequest(@NotNull @Valid IdentityCheck identityCheck,
                                    @Min(0) @Max(24) Integer fastingHours,
                                    @NotEmpty List<@NotNull @Valid ContainerRequest> containers,
                                    @NotNull Instant collectedAt) {
    }

    @Schema(name = "LabSampleResponse")
    public record Sample(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sampleId,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accession,
                         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String container) {
    }

    @Schema(name = "LabCollectionResponse")
    public record CollectionResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Sample> samples) {
    }

    @Schema(name = "LabCollectionPlanItem")
    public record PlannedItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID itemId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name) {
    }

    /** drawSequence: position in the order of draw; null when no draw order is configured for this container (listed last). */
    @Schema(name = "LabCollectionPlanContainer")
    public record PlannedContainer(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String container,
                                   String sampleType, Integer drawSequence,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PlannedItem> items) {
    }

    /** What the collector confirms: patient name and MRN to check identity against, the order's fasting requirement, containers in order of draw. */
    @Schema(name = "LabCollectionPlan")
    public record CollectionPlan(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String patientName,
                                 String mrn, Integer fastingRequiredHours,
                                 @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PlannedContainer> containers) {
    }

    @Schema(name = "LabSampleLabel")
    public record SampleLabel(String zpl, @NotNull byte[] html) {
    }
}
