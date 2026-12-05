package com.nabd.hms.lab;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-046: bench receipt, manifests, rejection and the sample timeline. Accessions, ids and statuses only: no patient data. */
public final class LabBenchDtos {

    private LabBenchDtos() {
    }

    /** accessions: typed or scanned at the bench (at most 200 a call). manifestId: reconcile the batch against this manifest. */
    @Schema(name = "LabReceiptRequest")
    public record ReceiptRequest(@NotEmpty @Size(max = 200) List<@NotBlank @Size(max = 64) String> accessions, UUID manifestId) {
    }

    /**
     * received: accessions now at the bench (including ones received before, so a repeated scan changes nothing).
     * unknown: no such sample in this clinic. notReceivable: rejected, disposed or otherwise past the bench.
     * missing: lines of the manifest that are still not received (empty without a manifest).
     */
    @Schema(name = "LabReceiptResponse")
    public record ReceiptResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> received,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> unknown,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> notReceivable,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> missing) {
    }

    @Schema(name = "LabRejectRequest")
    public record RejectRequest(@NotNull @Pattern(regexp = "haemolysed|clotted|insufficient|mislabelled|other") String reason,
                                @Size(max = 500) String note) {
    }

    @Schema(name = "LabRejectResponse")
    public record RejectResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID recollectionTaskId,
                                 @Schema(description = "requested | blocked (no messaging consent) | template_missing (no approved lab_recollect template) | none")
                                 String patientNotice) {
    }

    /** accessions: the samples in the batch, 1 to 200. They move to in_transit. */
    @Schema(name = "LabManifestRequest")
    public record ManifestRequest(@NotBlank @Size(max = 120) String fromLocation, @Size(max = 120) String toLocation,
                                  @NotEmpty @Size(max = 200) List<@NotBlank @Size(max = 64) String> accessions) {
    }

    @Schema(name = "LabManifest")
    public record Manifest(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String fromLocation, String toLocation,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant sentAt, Instant receivedAt,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> accessions) {
    }

    @Schema(name = "LabManifests")
    public record Manifests(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Manifest> items) {
    }

    @Schema(name = "LabSampleEvent")
    public record SampleEvent(String fromStatus, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String toStatus,
                              UUID actorId, String actorName, @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant at, String note) {
    }

    @Schema(name = "LabSampleTimeline")
    public record Timeline(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sampleId,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accession,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status,
                           @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<SampleEvent> events) {
    }

    @Schema(name = "LabRecollectionTask")
    public record RecollectionTask(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sampleId,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accession,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String reason, String note,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant createdAt) {
    }

    @Schema(name = "LabRecollectionTasks")
    public record RecollectionTasks(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<RecollectionTask> items) {
    }
}
