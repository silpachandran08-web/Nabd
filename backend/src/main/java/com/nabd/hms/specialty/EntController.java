package com.nabd.hms.specialty;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * CLN-054: ENT audiogram, visit media and pending consents. /v1/specialty/ent/** writes pass the plan guard
 * (SpecialtyWriteGuard); the shared media path names no module, so {@link EntService} checks the caller's specialty edit
 * authority and plan itself.
 */
@RestController
@RequestMapping("/v1/specialty")
public class EntController {

    @Schema(name = "EntAudiogramRequest")
    public record AudiogramRequest(@NotEmpty @Size(max = 64) @Valid @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<EntService.Threshold> thresholds) {
    }

    @Schema(name = "SpecialtyVisitMediaRequest")
    public record MediaRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "A PLT-029 upload that the scan marked available") UUID uploadId,
                               @NotNull @Pattern(regexp = "endoscopy_image|endoscopy_video|xray|ultrasound|other")
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"endoscopy_image", "endoscopy_video", "xray", "ultrasound", "other"}) String kind,
                               @Size(max = 500) String note) {
    }

    @Schema(name = "SpecialtyVisitMediaCreated")
    public record MediaCreated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID mediaId) {
    }

    private final EntService service;

    EntController(EntService service) {
        this.service = service;
    }

    @PutMapping("/ent/visits/{queueEntryId}/audiogram")
    @PreAuthorize("hasAuthority('specialty_ent:edit')")
    public SpecialtyFieldsController.Saved saveAudiogram(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                                                         @Valid @RequestBody AudiogramRequest req, HttpServletRequest http) {
        service.saveAudiogram(jwt, queueEntryId, req.thresholds(), RequestMeta.clientIp(http));
        return new SpecialtyFieldsController.Saved(true);
    }

    @PhiRead("audiogram")
    @GetMapping("/ent/visits/{queueEntryId}/audiogram")
    @PreAuthorize("hasAuthority('specialty_ent:view')")
    public EntService.Audiogram audiogram(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        return service.audiogram(jwt, queueEntryId);
    }

    @PhiRead("ent_pending_consents_list")
    @GetMapping("/ent/pending-consents")
    @PreAuthorize("hasAuthority('specialty_ent:view')")
    public EntService.PendingList pendingConsents(@AuthenticationPrincipal Jwt jwt) {
        return service.pendingConsents(jwt);
    }

    @Idempotent
    @PostMapping("/visits/{queueEntryId}/media")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("isAuthenticated()")
    public MediaCreated attachMedia(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, @Valid @RequestBody MediaRequest req,
                                    HttpServletRequest http) {
        return new MediaCreated(service.attachMedia(jwt, queueEntryId, req.uploadId(), req.kind(), req.note(), RequestMeta.clientIp(http)));
    }

    @PhiRead("visit_media")
    @GetMapping("/visits/{queueEntryId}/media")
    @PreAuthorize("hasAuthority('clinical:view')")
    public EntService.MediaList media(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        return service.media(jwt, queueEntryId);
    }
}
