package com.nabd.hms.clinical.dental.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** CLN-051: staged dental plans, their lab work and the lab due-back list. Stage names, teeth and dates are the dentist's own input. */
public final class DentalPlanDtos {

    private DentalPlanDtos() {
    }

    @Schema(name = "DentalPlanStageInput")
    public record StageInput(@NotBlank @Size(max = 120) String name, @Size(max = 32) List<Integer> teeth, LocalDate plannedOn,
                             @Size(max = 120) String labPartner) {
    }

    /**
     * stages: the dentist's stages in order; empty when estimateId is sent (the approved estimate items become the stages) or for ortho
     * with adjustments. adjustments (ortho only): that many monthly adjustment visits from startOn, each one a bookable package item.
     * packageInstanceId: an existing package whose session items back the stages one by one (same count).
     */
    @Schema(name = "DentalPlanRequest")
    public record PlanRequest(@NotNull UUID patientId, @NotNull @Pattern(regexp = "implant|crown|ortho|general") String kind, UUID estimateId,
                              @Size(max = 40) List<@Valid StageInput> stages, @Min(1) @Max(36) Integer adjustments, LocalDate startOn,
                              UUID packageInstanceId) {
    }

    @Schema(name = "DentalPlanCreated")
    public record PlanCreated(UUID planId) {
    }

    /** All fields optional; only the ones sent change. dueBackOn is required with labStatus sent or due_back. */
    @Schema(name = "DentalPlanStageRequest")
    public record StageUpdate(@Pattern(regexp = "planned|in_progress|done|skipped") String status,
                              @Pattern(regexp = "sent|due_back|received|remake") String labStatus, LocalDate dueBackOn, LocalDate actualOn,
                              @Size(max = 200) String wireChange) {
    }

    /** missedAdjustment: ortho stage still open 45 days after its planned date. overdue: lab work not received and past its due-back date. */
    @Schema(name = "DentalPlanStage")
    public record StageView(UUID id, int seq, String name, List<Integer> teeth, LocalDate plannedOn, LocalDate actualOn, String status,
                            String labPartner, String labStatus, LocalDate dueBackOn, String wireChange, UUID packageInstanceItemId,
                            boolean redeemed, boolean missedAdjustment, boolean overdue) {
    }

    @Schema(name = "DentalPlan")
    public record PlanView(UUID id, UUID patientId, String kind, String status, UUID estimateId, UUID packageInstanceId, List<StageView> stages) {
    }

    @Schema(name = "DentalPlanList")
    public record PlanList(List<PlanView> items) {
    }

    @Schema(name = "DentalLabWorkItem")
    public record LabItem(UUID planId, UUID stageId, UUID patientId, String patientName, String stageName, List<Integer> teeth,
                          String labPartner, String labStatus, LocalDate dueBackOn, boolean overdue) {
    }

    @Schema(name = "DentalLabWorkList")
    public record LabWorkList(List<LabItem> items) {
    }
}
