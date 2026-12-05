package com.nabd.hms.specialty;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * CLN-056: gynaecology pregnancy episodes, ANC schedule, ultrasound sign-off. Writes under /v1/specialty/gyn/** pass the plan guard
 * (SpecialtyWriteGuard, module specialty_gyn). Authority: specialty_gyn:view / specialty_gyn:edit.
 */
@RestController
@RequestMapping("/v1/specialty/gyn")
public class GynController {

    @Schema(name = "GynStartPregnancyRequest")
    public record StartRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Last menstrual period, a past date within the last year") LocalDate lmp,
                               @Min(21) @Max(45) @Schema(description = "Cycle length in days (default 28); EDD = LMP + 280 + (cycle - 28)") Integer cycleDays,
                               @Schema(description = "EDD from a dating scan") LocalDate scanEdd,
                               @Min(1) @Max(30) Integer gravida, @Min(0) @Max(30) Integer para,
                               @Size(max = 20) List<@Size(max = 60) String> riskFlags) {
    }

    @Schema(name = "GynUpdatePregnancyRequest")
    public record UpdateRequest(@Schema(description = "Must equal the EDD by LMP or the EDD by dating scan") LocalDate workingEdd,
                                @Size(max = 20) List<@Size(max = 60) String> riskFlags,
                                @Pattern(regexp = "delivered|miscarriage|termination")
                                @Schema(allowableValues = {"delivered", "miscarriage", "termination"}, description = "Closes the episode") String outcome,
                                @Schema(description = "Defaults to today in the clinic's calendar") LocalDate outcomeOn,
                                @Schema(description = "With outcome delivered: the patient's status becomes lactating instead of not_pregnant") Boolean lactating) {
    }

    @Schema(name = "GynUltrasoundReviewRequest")
    public record ReviewRequest(@NotBlank @Size(max = 500) @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Short finding, at most 500 characters") String finding) {
    }

    @Schema(name = "GynAncItemCompleted")
    public record Completed(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate completedOn) {
    }

    private final GynService service;

    GynController(GynService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/patients/{patientId}/pregnancies")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_gyn:edit')")
    public GynService.EpisodeView start(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId, @Valid @RequestBody StartRequest req, HttpServletRequest http) {
        return service.start(jwt, patientId, req.lmp(), req.cycleDays(), req.scanEdd(), req.gravida(), req.para(), req.riskFlags(), RequestMeta.clientIp(http));
    }

    @Idempotent
    @PatchMapping("/pregnancies/{episodeId}")
    @PreAuthorize("hasAuthority('specialty_gyn:edit')")
    public GynService.EpisodeView update(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID episodeId, @Valid @RequestBody UpdateRequest req, HttpServletRequest http) {
        return service.update(jwt, episodeId, req.workingEdd(), req.riskFlags(), req.outcome(), req.outcomeOn(), req.lactating(), RequestMeta.clientIp(http));
    }

    @PhiRead("pregnancy_episodes")
    @GetMapping("/patients/{patientId}/pregnancies")
    @PreAuthorize("hasAuthority('specialty_gyn:view')")
    public GynService.EpisodeList episodes(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        return service.episodes(jwt, patientId);
    }

    @PhiRead("gyn_pregnancy_badges")
    @GetMapping("/pregnancy-badges")
    @PreAuthorize("hasAuthority('specialty_gyn:view')")
    public GynService.BadgeList badges(@AuthenticationPrincipal Jwt jwt, @RequestParam List<UUID> patientIds) {
        return service.badges(jwt, patientIds);
    }

    @PhiRead("gyn_anc_overdue_list")
    @GetMapping("/anc-overdue")
    @PreAuthorize("hasAuthority('specialty_gyn:view')")
    public GynService.OverdueList ancOverdue(@AuthenticationPrincipal Jwt jwt) {
        return service.ancOverdue(jwt);
    }

    @PostMapping("/anc-items/{itemId}/complete")
    @PreAuthorize("hasAuthority('specialty_gyn:edit')")
    public Completed complete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID itemId, HttpServletRequest http) {
        return new Completed(service.completeItem(jwt, itemId, RequestMeta.clientIp(http)));
    }

    @PhiRead("gyn_pending_ultrasounds_list")
    @GetMapping("/pending-ultrasounds")
    @PreAuthorize("hasAuthority('specialty_gyn:view')")
    public GynService.PendingList pendingUltrasounds(@AuthenticationPrincipal Jwt jwt) {
        return service.pendingUltrasounds(jwt);
    }

    @Idempotent
    @PostMapping("/ultrasounds/{mediaId}/review")
    @PreAuthorize("hasAuthority('specialty_gyn:edit')")
    public GynService.Reviewed review(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID mediaId, @Valid @RequestBody ReviewRequest req, HttpServletRequest http) {
        return service.reviewUltrasound(jwt, mediaId, req.finding(), RequestMeta.clientIp(http));
    }
}
