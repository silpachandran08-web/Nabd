package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabCriticalService.AckRequest;
import com.nabd.hms.lab.LabCriticalService.AlertView;
import com.nabd.hms.lab.LabCriticalService.Metrics;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PHL-050: critical-value alerts: the open list, acknowledge, the lab manager's call log and the 15-minute metric. Behind the `lab` entitlement. */
@RestController
public class LabCriticalController {

    public record AckBody(@NotBlank @Size(max = 1000) String action, @Size(max = 500) String readBack) {
    }

    public record CallBody(@NotBlank @Size(max = 200) String calledName, @NotNull @Pattern(regexp = "reached|no_answer|voicemail") String outcome,
                           boolean readBack, @Size(max = 1000) String note) {
    }

    public record CallLogged(UUID id) {
    }

    private final LabCriticalService service;

    LabCriticalController(LabCriticalService service) {
        this.service = service;
    }

    @PhiRead("lab_critical_alerts")
    @GetMapping("/v1/lab/critical-alerts")
    @PreAuthorize("hasAuthority('lab:view')")
    public List<AlertView> list(@RequestParam(defaultValue = "open") String status) {
        if (!"open".equals(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Only status=open is supported.");
        }
        return service.open();
    }

    @GetMapping("/v1/lab/critical-alerts/metrics")
    @PreAuthorize("hasAuthority('lab:view')")
    public Metrics metrics(@RequestParam(defaultValue = "28") @Min(1) @Max(365) int days) {
        return service.metrics(days);
    }

    /** 409 already-acknowledged when someone else did; the same person repeating gets the same 200. */
    @Idempotent
    @PostMapping("/v1/lab/critical-alerts/{id}/acknowledge")
    @PreAuthorize("hasAnyAuthority('lab:order','lab:validate')")
    public AlertView acknowledge(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody AckBody body, HttpServletRequest http) {
        return service.acknowledge(staffId, RequestMeta.clientIp(http), id, new AckRequest(body.action(), body.readBack()));
    }

    @Idempotent
    @PostMapping("/v1/lab/critical-alerts/{id}/calls")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('lab:validate')")
    public CallLogged call(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody CallBody body, HttpServletRequest http) {
        return new CallLogged(service.logCall(staffId, RequestMeta.clientIp(http), id, body.calledName(), body.outcome(), body.readBack(), body.note()));
    }
}
