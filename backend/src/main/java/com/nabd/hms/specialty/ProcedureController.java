package com.nabd.hms.specialty;

import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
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

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-048: procedure catalogue and sessions. The view/edit authority depends on the catalogue item's profile, which the path does
 * not always name, so it is checked in {@link SpecialtyProcedureService}; the catalogue write needs clinical:approve (content) and the
 * package template needs packages:create. The plan check (ENTITLEMENT_EXPIRED) and the clinical read gate run in the service.
 */
@RestController
@RequestMapping("/v1/specialty")
public class ProcedureController {

    @Schema(name = "SpecialtyProcedureRequest")
    public record ProcedureRequest(@NotBlank @Size(max = 120) String name,
                                   @NotBlank @Size(max = 64) String chargeCode,
                                   @NotNull @Pattern(regexp = "peel|laser|other") String kind,
                                   @Pattern(regexp = "^[A-Za-z]{2,8}$") @Schema(description = "Default DERM") String profile,
                                   @Size(max = 5000) String preCare,
                                   @Size(max = 5000) String postCare,
                                   @Schema(description = "Fitzpatrick type (I to VI) -> highest fluence in J/cm2 the clinic's CSO allows") Map<String, Double> fluenceLimits) {
    }

    @Schema(name = "SpecialtyProcedureCreated")
    public record ProcedureCreated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id) {
    }

    @Schema(name = "SpecialtyProcedurePackageRequest")
    public record PackageTemplateRequest(@Min(1) @Max(60) int sessions,
                                         @NotNull @DecimalMin("0") BigDecimal unitListPrice,
                                         @NotNull @DecimalMin("0") BigDecimal price,
                                         @Positive int validityDays) {
    }

    @Schema(name = "SpecialtyProcedurePackageCreated")
    public record PackageTemplateCreated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID packageId) {
    }

    @Schema(name = "SpecialtySessionRequest")
    public record SessionRequest(@NotNull UUID queueEntryId, @NotNull UUID procedureId, UUID packageInstanceItemId,
                                 @NotNull Map<String, Object> settings,
                                 @NotNull @Min(0) @Max(4) @Schema(description = "0 (none) to 4 (severe); the clinic's own reading of the scale") Integer reactionGrade,
                                 UUID photoId, @Min(1) @Max(730) Integer nextDueInDays,
                                 @Size(max = 500) @Schema(description = "Needed to save a fluence above the clinic's limit for the patient's Fitzpatrick type") String warningReason) {
    }

    @Schema(name = "SpecialtySessionCreated")
    public record SessionCreated(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID sessionId) {
    }

    private final SpecialtyProcedureService service;

    ProcedureController(SpecialtyProcedureService service) {
        this.service = service;
    }

    @GetMapping("/procedures")
    @PreAuthorize("isAuthenticated()")
    public SpecialtyProcedureService.ProcedureList catalogue(@CurrentTenant UUID tenantId, @AuthenticationPrincipal Jwt jwt,
                                                    @RequestParam(defaultValue = "DERM") @Pattern(regexp = "^[A-Za-z]{2,8}$") String profile) {
        return service.catalogue(jwt, tenantId, profile);
    }

    @PostMapping("/procedures")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('clinical:approve')")
    public ProcedureCreated save(@CurrentTenant UUID tenantId, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ProcedureRequest req, HttpServletRequest http) {
        return new ProcedureCreated(service.saveItem(jwt, tenantId, req.profile() == null ? "DERM" : req.profile(), req.name(), req.chargeCode(),
                req.kind(), req.preCare(), req.postCare(), req.fluenceLimits(), RequestMeta.clientIp(http)));
    }

    @PostMapping("/procedures/{procedureId}/package-template")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('packages:create')")
    public PackageTemplateCreated packageTemplate(@CurrentTenant UUID tenantId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID procedureId,
                                                  @Valid @RequestBody PackageTemplateRequest req, HttpServletRequest http) {
        return new PackageTemplateCreated(service.packageTemplate(jwt, tenantId, procedureId, req.sessions(), req.unitListPrice(), req.price(),
                req.validityDays(), RequestMeta.clientIp(http)));
    }

    @com.nabd.hms.shared.Idempotent
    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("isAuthenticated()")
    public SessionCreated record(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SessionRequest req, HttpServletRequest http) {
        return new SessionCreated(service.recordSession(jwt, req.queueEntryId(), req.procedureId(), req.packageInstanceItemId(), req.settings(),
                req.reactionGrade(), req.photoId(), req.nextDueInDays(), req.warningReason(), RequestMeta.clientIp(http)));
    }

    @GetMapping("/patients/{patientId}/sessions")
    @PreAuthorize("isAuthenticated()")
    public SpecialtyProcedureService.SessionList sessions(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        return service.sessions(jwt, patientId);
    }
}
