package com.nabd.hms.platform.incident;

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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * PLT-051: the DPO's incident console API. Reads need incidents:view, every write incidents:manage; closing also needs the compliance_dpo role
 * (checked in the service from the token's role claim). Clinics have no endpoint here: they only confirm facts when Nabd Compliance Ops asks.
 */
@RestController
public class IncidentController {

    @Schema(name = "Plt051OpenIncidentRequest")
    public record OpenRequest(@NotNull @Pattern(regexp = "low|medium|high|critical") String severity,
                              @NotNull @Pattern(regexp = "[a-z][a-z0-9_]{2,39}") String category,
                              @NotNull Instant detectedAt, @NotBlank @Size(max = 1000) String summary,
                              @Size(max = 500) List<UUID> affectedTenantIds, @Pattern(regexp = "IN|SA|AE|QA") String region,
                              @Min(0) @Max(2_000_000_000) Integer affectedRecordsEstimate, boolean drill) {
    }

    @Schema(name = "Plt051NotifyRequest")
    public record NotifyRequest(@NotNull @Pattern(regexp = "regulator|tenant|patient") String recipientType,
                                @NotNull @Pattern(regexp = "[a-z_]{3,30}") String channel,
                                @NotNull @Pattern(regexp = "[a-z_0-9]{3,60}") String templateId, @Size(max = 500) List<UUID> tenantIds) {
    }

    @Schema(name = "Plt051NoteRequest")
    public record NoteRequest(@NotBlank @Size(max = 1000) String text) {
    }

    @Schema(name = "Plt051CloseRequest")
    public record CloseRequest(@NotBlank @Size(max = 2000) String rootCause, @Size(max = 20) List<@NotBlank @Size(max = 300) String> actions) {
    }

    private final IncidentService service;

    IncidentController(IncidentService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/v1/platform/incidents")
    @PreAuthorize("hasAuthority('incidents:manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public IncidentService.Opened open(@Valid @RequestBody OpenRequest r, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        return service.open(r.severity(), r.category(), r.detectedAt(), r.summary(), r.affectedTenantIds(), r.region(), r.affectedRecordsEstimate(),
                r.drill(), "operator", UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    @GetMapping("/v1/platform/incidents")
    @PreAuthorize("hasAuthority('incidents:view')")
    public List<IncidentService.Summary> list() {
        return service.list();
    }

    @GetMapping("/v1/platform/incidents/drill-status")
    @PreAuthorize("hasAuthority('incidents:view')")
    public List<IncidentService.DrillStatus> drillStatus() {
        return service.drillStatus();
    }

    @GetMapping("/v1/platform/incidents/{id}")
    @PreAuthorize("hasAuthority('incidents:view')")
    public IncidentService.Detail detail(@PathVariable UUID id) {
        return service.detail(id);
    }

    @Idempotent
    @PostMapping("/v1/platform/incidents/{id}/notifications")
    @PreAuthorize("hasAuthority('incidents:manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public IncidentService.Notified notify(@PathVariable UUID id, @Valid @RequestBody NotifyRequest r, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        return service.notify(id, r.recipientType(), r.channel(), r.templateId(), r.tenantIds(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    @Idempotent
    @PostMapping("/v1/platform/incidents/{id}/contain")
    @PreAuthorize("hasAuthority('incidents:manage')")
    public void contain(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        service.contain(id, UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    @Idempotent
    @PostMapping("/v1/platform/incidents/{id}/notes")
    @PreAuthorize("hasAuthority('incidents:manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public void note(@PathVariable UUID id, @Valid @RequestBody NoteRequest r, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        service.note(id, r.text(), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    @Idempotent
    @PostMapping("/v1/platform/incidents/{id}/close")
    @PreAuthorize("hasAuthority('incidents:manage')")
    public void close(@PathVariable UUID id, @Valid @RequestBody CloseRequest r, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        service.close(id, r.rootCause(), r.actions(), jwt.getClaimAsString("role"), UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }
}
