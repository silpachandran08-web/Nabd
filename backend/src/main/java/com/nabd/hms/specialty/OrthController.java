package com.nabd.hms.specialty;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/**
 * CLN-055: orthopaedic X-ray sign-off, pending list, immobilisations and the cast-removal-due list. Writes under /v1/specialty/orth/** pass the
 * plan guard (SpecialtyWriteGuard, module specialty_orth, the CLN-042 registry's ORTH profile); the shared media path names no module, so
 * {@link OrthService} checks the plan itself.
 */
@RestController
@RequestMapping("/v1/specialty")
public class OrthController {

    @Schema(name = "OrthXrayReviewRequest")
    public record ReviewRequest(@NotBlank @Size(max = 500) @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Short finding, at most 500 characters") String finding) {
    }

    @Schema(name = "OrthImmobilisationRequest")
    public record ImmobilisationRequest(@NotBlank @Size(max = 100) @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String site,
                                        @NotNull @Pattern(regexp = "left|right|both|not_applicable")
                                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"left", "right", "both", "not_applicable"}) String side,
                                        @NotNull @Pattern(regexp = "cast|splint|sling|brace|other")
                                        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"cast", "splint", "sling", "brace", "other"}) String kind,
                                        @Size(max = 200) String mechanism,
                                        @Size(max = 200) String classification,
                                        @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate appliedOn,
                                        @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate removalDueOn) {
    }

    @Schema(name = "OrthImmobilisationCreated")
    public record Created(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id) {
    }

    @Schema(name = "OrthImmobilisationRemoved")
    public record Removed(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate removedOn) {
    }

    private final OrthService service;

    OrthController(OrthService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/visits/media/{mediaId}/review")
    @PreAuthorize("hasAuthority('specialty_orth:edit')")
    public OrthService.Reviewed review(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID mediaId, @Valid @RequestBody ReviewRequest req, HttpServletRequest http) {
        return service.review(jwt, mediaId, req.finding(), RequestMeta.clientIp(http));
    }

    @PhiRead("ortho_pending_xrays_list")
    @GetMapping("/orth/pending-xrays")
    @PreAuthorize("hasAuthority('specialty_orth:view')")
    public OrthService.PendingList pendingXrays(@AuthenticationPrincipal Jwt jwt) {
        return service.pendingXrays(jwt);
    }

    @Idempotent
    @PostMapping("/orth/visits/{queueEntryId}/immobilisations")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_orth:edit')")
    public Created addImmobilisation(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, @Valid @RequestBody ImmobilisationRequest req,
                                     HttpServletRequest http) {
        return new Created(service.addImmobilisation(jwt, queueEntryId, req.site(), req.side(), req.kind(), req.mechanism(), req.classification(),
                req.appliedOn(), req.removalDueOn(), RequestMeta.clientIp(http)));
    }

    @PostMapping("/orth/immobilisations/{id}/removal")
    @PreAuthorize("hasAuthority('specialty_orth:edit')")
    public Removed remove(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return new Removed(service.markRemoved(jwt, id, RequestMeta.clientIp(http)));
    }

    @PhiRead("ortho_cast_removals_list")
    @GetMapping("/orth/cast-removals")
    @PreAuthorize("hasAuthority('specialty_orth:view')")
    public OrthService.CastList castRemovals(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.castRemovals(jwt, from, to);
    }
}
