package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * CLN-049: dermatology patch tests, body map and photo follow-ups. Writes need specialty_derm:edit and the clinic's plan (SpecialtyWriteGuard);
 * every call passes the IDC-001 read gate for the patient the record belongs to.
 */
@RestController
@RequestMapping("/v1/specialty/derm")
public class DermController {

    @Schema(name = "DermPatchTestAllergen")
    public record AllergenRequest(@Min(1) @Max(100) int position, @NotBlank @Pattern(regexp = "^[A-Za-z0-9_.-]{1,40}$") String allergenCode) {
    }

    @Schema(name = "DermPatchTestRequest")
    public record PatchTestRequest(@NotNull UUID patientId, @NotNull UUID queueEntryId, @NotBlank @Pattern(regexp = "^[A-Za-z0-9_.-]{1,40}$") String seriesCode,
                                   @NotNull @Size(min = 1, max = 100) List<@Valid @NotNull AllergenRequest> allergens, Instant appliedAt) {
    }

    @Schema(name = "DermPatchTestCreated")
    public record PatchTestCreated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patchTestId,
                                   @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The 48 h and 72 h reading requests (held bookings for reception), in that order") List<UUID> readingRequests) {
    }

    @Schema(name = "DermReadingGradeRequest")
    public record GradeRequest(@Min(1) @Max(100) int position, @NotBlank @Size(max = 3) String grade) {
    }

    @Schema(name = "DermReadingRequest")
    public record ReadingRequest(@NotNull @Size(min = 1, max = 100) List<@Valid @NotNull GradeRequest> grades) {
    }

    @Schema(name = "DermBodyMark")
    public record MarkRequest(@Min(1) @Max(99) int n, @NotNull @Pattern(regexp = "front|back") String view, @Min(0) @Max(1) double x, @Min(0) @Max(1) double y,
                              @NotBlank @Size(max = 60) String morphology, @Size(max = 500) String note) {
    }

    @Schema(name = "DermBodyMapRequest")
    public record BodyMapRequest(@NotNull @Size(max = 99) List<@Valid @NotNull MarkRequest> marks) {
    }

    @Schema(name = "DermPhotoFollowupRequest")
    public record FollowupRequest(@Min(1) @Max(365) int intervalDays, @NotNull @Pattern(regexp = "visit|send_photo") String mode) {
    }

    @Schema(name = "DermPhotoFollowupCreated")
    public record FollowupCreated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID followupId) {
    }

    private final DermService service;
    private final ClinicalReadScope scopes;

    DermController(DermService service, ClinicalReadScope scopes) {
        this.service = service;
        this.scopes = scopes;
    }

    @Idempotent
    @PostMapping("/patch-tests")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_derm:edit')")
    public PatchTestCreated apply(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PatchTestRequest req, HttpServletRequest http) {
        var r = service.applyPatchTest(scopes.resolve(jwt), RequestMeta.clientIp(http), req.patientId(), req.queueEntryId(), req.seriesCode(),
                req.allergens().stream().map(a -> new DermService.Allergen(a.position(), a.allergenCode())).toList(), req.appliedAt());
        return new PatchTestCreated(r.patchTestId(), r.readingRequests());
    }

    @PutMapping("/patch-tests/{id}/readings/{hours}")
    @PreAuthorize("hasAuthority('specialty_derm:edit')")
    public DermService.ReadingResult reading(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @PathVariable @Pattern(regexp = "48|72") String hours,
                                             @Valid @RequestBody ReadingRequest req, HttpServletRequest http) {
        return service.recordReading(scopes.resolve(jwt), RequestMeta.clientIp(http), id, Integer.parseInt(hours),
                req.grades().stream().map(g -> new DermService.Grade(g.position(), g.grade())).toList());
    }

    @GetMapping("/patients/{patientId}/patch-tests")
    @PreAuthorize("hasAuthority('specialty_derm:view')")
    public List<DermService.PatchTest> patchTests(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        return service.patchTests(scopes.resolve(jwt), patientId);
    }

    @PutMapping("/visits/{queueEntryId}/body-map")
    @PreAuthorize("hasAuthority('specialty_derm:edit')")
    public DermService.BodyMap saveBodyMap(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId, @Valid @RequestBody BodyMapRequest req, HttpServletRequest http) {
        return service.saveBodyMap(scopes.resolve(jwt), RequestMeta.clientIp(http), queueEntryId,
                req.marks().stream().map(m -> new DermService.Mark(m.n(), m.view(), m.x(), m.y(), m.morphology(), m.note())).toList());
    }

    @GetMapping("/visits/{queueEntryId}/body-map")
    @PreAuthorize("hasAuthority('specialty_derm:view')")
    public DermService.BodyMap bodyMap(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        return service.bodyMap(scopes.resolve(jwt), queueEntryId);
    }

    @Idempotent
    @PostMapping("/patients/{patientId}/photo-followups")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('specialty_derm:edit')")
    public FollowupCreated followup(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId, @Valid @RequestBody FollowupRequest req, HttpServletRequest http) {
        return new FollowupCreated(service.scheduleFollowup(scopes.resolve(jwt), RequestMeta.clientIp(http), patientId, req.intervalDays(), req.mode()));
    }

    /** The dermatologist's today list: patch-test readings due, and the Photos-due widget. */
    @GetMapping("/my-day")
    @PreAuthorize("hasAuthority('specialty_derm:view')")
    public DermService.MyDay myDay(@AuthenticationPrincipal Jwt jwt) {
        return service.myDay(scopes.resolve(jwt));
    }
}
