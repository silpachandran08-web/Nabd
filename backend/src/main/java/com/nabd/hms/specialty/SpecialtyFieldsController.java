package com.nabd.hms.specialty;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.phiread.PhiRead;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * CLN-044: structured specialty fields. The caller's specialty_&lt;module&gt;:view|edit authority depends on the field set's profile,
 * which the path does not name, so it is checked in {@link SpecialtyFieldsService} (isAuthenticated here is the gate for the
 * dynamic check). The clinical read gate (IDC-027) and the plan check run there too.
 */
@RestController
@RequestMapping("/v1/specialty")
public class SpecialtyFieldsController {

    @Schema(name = "SpecialtyObservationRequest")
    public record ObservationRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The field set version the form was rendered from") Integer version,
                                     @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> values,
                                     @Size(max = 500) @Schema(description = "Required when the visit's note is signed (the amendment flow)") String amendmentReason) {
    }

    @Schema(name = "SpecialtyAttributeRequest")
    public record AttributeRequest(@NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Integer version,
                                   @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "A JSON value valid for the attribute's schema") Object value) {
    }

    @Schema(name = "SpecialtySaved")
    public record Saved(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean saved) {
    }

    private final SpecialtyFieldsService service;

    SpecialtyFieldsController(SpecialtyFieldsService service) {
        this.service = service;
    }

    @GetMapping("/field-sets/{code}")
    @PreAuthorize("isAuthenticated()")
    public SpecialtyFieldsService.FieldSets fieldSets(@AuthenticationPrincipal Jwt jwt, @PathVariable @Pattern(regexp = "^[A-Za-z]{2,8}$") String code) {
        return service.fieldSets(jwt, code);
    }

    @PutMapping("/visits/{queueEntryId}/observations/{fieldSetId}")
    @PreAuthorize("isAuthenticated()")
    public Saved saveObservation(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId,
                                 @PathVariable @Pattern(regexp = "^[a-z][a-z0-9_]{1,40}$") String fieldSetId,
                                 @Valid @RequestBody ObservationRequest req, HttpServletRequest http) {
        service.saveObservation(jwt, queueEntryId, fieldSetId, req.version(), req.values(), req.amendmentReason(), RequestMeta.clientIp(http));
        return new Saved(true);
    }

    @PhiRead("specialty_observations")
    @GetMapping("/visits/{queueEntryId}/observations")
    @PreAuthorize("isAuthenticated()")
    public SpecialtyFieldsService.ObservationList observations(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID queueEntryId) {
        return service.observations(jwt, queueEntryId);
    }

    @PutMapping("/patients/{patientId}/attributes/{key}")
    @PreAuthorize("isAuthenticated()")
    public Saved saveAttribute(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId,
                               @PathVariable @Pattern(regexp = "^[a-z][a-z0-9_]{1,40}$") String key,
                               @Valid @RequestBody AttributeRequest req, HttpServletRequest http) {
        service.saveAttribute(jwt, patientId, key, req.version(), req.value(), RequestMeta.clientIp(http));
        return new Saved(true);
    }

    @PhiRead("specialty_patient_attributes")
    @GetMapping("/patients/{patientId}/attributes")
    @PreAuthorize("isAuthenticated()")
    public SpecialtyFieldsService.AttributeList attributes(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID patientId) {
        return service.attributes(jwt, patientId);
    }
}
