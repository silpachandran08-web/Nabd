package com.nabd.hms.platform.maintenance;

import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * PLT-060: the operator schedules and lists maintenance windows (platform_health:edit / :view); every signed-in clinic user reads
 * its own clinic's notices (GET /v1/maintenance-notices), which the staff-web shell turns into a banner.
 */
@RestController
public class MaintenanceController {

    public record ScheduleRequest(@NotEmpty List<@Pattern(regexp = "IN|SA|AE|QA") String> regions, List<UUID> tenantIds,
                                  @NotNull Instant startsAt, @NotNull Instant endsAt, @NotBlank @Size(max = 500) String reason) {
    }

    public record NoticeList(List<MaintenanceService.Notice> notices) {
    }

    private final MaintenanceService service;

    MaintenanceController(MaintenanceService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/v1/platform/maintenance-windows")
    @PreAuthorize("hasAuthority('platform_health:edit')")
    @ResponseStatus(HttpStatus.CREATED)
    public MaintenanceService.ScheduleResult schedule(@Valid @RequestBody ScheduleRequest req, @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        return service.schedule(req.regions(), req.tenantIds(), req.startsAt(), req.endsAt(), req.reason(),
                UUID.fromString(jwt.getSubject()), RequestMeta.clientIp(http));
    }

    @GetMapping("/v1/platform/maintenance-windows")
    @PreAuthorize("hasAuthority('platform_health:view')")
    public List<MaintenanceService.WindowRow> list() {
        return service.list(50);
    }

    @GetMapping("/v1/maintenance-notices")
    @PreAuthorize("isAuthenticated()")
    public NoticeList notices(@AuthenticationPrincipal Jwt jwt) {
        return new NoticeList(service.noticesFor(Boolean.TRUE.equals(jwt.getClaimAsBoolean("owner"))));
    }
}
