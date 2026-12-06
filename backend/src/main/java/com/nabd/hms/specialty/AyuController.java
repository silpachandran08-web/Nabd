package com.nabd.hms.specialty;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** CLN-057: Ayurveda formulation list, prakriti score and panchakarma blocks (see {@link AyuService}). */
@RestController
@RequestMapping("/v1/specialty")
public class AyuController {

    @Schema(name = "AyuFormulationRequest")
    public record FormulationRequest(@NotNull @Size(min = 1, max = 120) @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                                     @Size(max = 200) String classicalRef,
                                     @NotNull @Size(min = 1, max = 40) @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "e.g. churna, vati, kashayam") String form) {
    }

    @Schema(name = "AyuFormulationPatch")
    public record FormulationPatch(@Size(min = 1, max = 120) String name, @Size(max = 200) String classicalRef, @Size(min = 1, max = 40) String form, Boolean active) {
    }

    @Schema(name = "PrakritiRequest")
    public record PrakritiRequest(@NotEmpty @Size(max = 100) @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "One entry per questionnaire answer: V, P or K") List<@Pattern(regexp = "[VPK]") String> answers,
                                  @Valid @Schema(description = "Optional; refused (422) when it differs from the mix the answers give") AyuService.Prakriti result) {
    }

    @Schema(name = "PanchakarmaBlockRequest")
    public record BlockRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                               @NotNull @Size(min = 1, max = 120) @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                               @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "7", maximum = "21", description = "7, 14 or 21") Integer totalDays,
                               @Schema(description = "Clinic date of day 1; default today") LocalDate startDate,
                               UUID queueEntryId,
                               @Schema(description = "A package item the patient bought; each attended day redeems one session") UUID packageInstanceItemId) {
    }

    @Schema(name = "PanchakarmaDayRequest")
    public record DayRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Boolean attended, @Size(max = 2000) String therapistNote) {
    }

    private final AyuService service;

    AyuController(AyuService service) {
        this.service = service;
    }

    @PhiRead("ayu_formulations_list")
    @GetMapping("/ayu/formulations")
    @PreAuthorize("hasAuthority('specialty_ayu:view')")
    public AyuService.FormulationList formulations(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "false") boolean includeInactive) {
        return service.formulations(jwt, includeInactive);
    }

    @Idempotent
    @PostMapping("/ayu/formulations")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_ayu:edit')")
    public AyuService.FormulationView createFormulation(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody FormulationRequest req, HttpServletRequest http) {
        return service.createFormulation(jwt, req.name(), req.classicalRef(), req.form(), RequestMeta.clientIp(http));
    }

    @PatchMapping("/ayu/formulations/{id}")
    @PreAuthorize("hasAuthority('specialty_ayu:edit')")
    public AyuService.FormulationView updateFormulation(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody FormulationPatch req, HttpServletRequest http) {
        return service.updateFormulation(jwt, id, req.name(), req.classicalRef(), req.form(), req.active(), RequestMeta.clientIp(http));
    }

    /** More specific than the generic attribute PUT of CLN-044: the mix is computed here from the answers, never trusted from the client. */
    @PutMapping("/patients/{patientId}/attributes/prakriti")
    @PreAuthorize("hasAuthority('specialty_ayu:edit')")
    public AyuService.Prakriti savePrakriti(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId, @Valid @RequestBody PrakritiRequest req, HttpServletRequest http) {
        return service.savePrakriti(jwt, patientId, req.answers(), req.result(), RequestMeta.clientIp(http));
    }

    @Idempotent
    @PostMapping("/ayu/panchakarma")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_ayu:edit')")
    public AyuService.BlockView startBlock(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody BlockRequest req, HttpServletRequest http) {
        if (req.totalDays() != 7 && req.totalDays() != 14 && req.totalDays() != 21) {
            throw new com.nabd.hms.common.ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "block-length", "BLOCK_LENGTH", "A panchakarma block is 7, 14 or 21 days.",
                    java.util.Map.of("code", "BLOCK_LENGTH"));
        }
        return service.startBlock(jwt, req.patientId(), req.name(), req.totalDays(), req.startDate(), req.queueEntryId(), req.packageInstanceItemId(), RequestMeta.clientIp(http));
    }

    @PhiRead("panchakarma_blocks")
    @GetMapping("/ayu/patients/{patientId}/panchakarma")
    @PreAuthorize("hasAuthority('specialty_ayu:view')")
    public AyuService.BlockList blocks(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        return service.blocks(jwt, patientId);
    }

    @PutMapping("/ayu/panchakarma/{blockId}/days/{dayNo}")
    @PreAuthorize("hasAuthority('specialty_ayu:edit')")
    public AyuService.BlockView markDay(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID blockId, @PathVariable @Min(1) @Max(21) int dayNo,
                                        @Valid @RequestBody DayRequest req, HttpServletRequest http) {
        return service.markDay(jwt, blockId, dayNo, req.attended(), req.therapistNote(), RequestMeta.clientIp(http));
    }
}
