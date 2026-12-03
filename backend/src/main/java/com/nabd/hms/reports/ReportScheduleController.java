package com.nabd.hms.reports;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** ADM-051: scheduled report delivery. The literal /v1/reports/schedules wins over ReportLibraryController's /{reportId}. */
@RestController
public class ReportScheduleController {

    private final ReportScheduleService service;

    ReportScheduleController(ReportScheduleService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/v1/reports/schedules")
    @PreAuthorize("hasAuthority('reports:export')")
    @ResponseStatus(HttpStatus.CREATED)
    public ReportScheduleService.Created create(@CurrentStaff UUID staffId, @jakarta.validation.Valid @RequestBody ReportScheduleService.CreateRequest req, HttpServletRequest http) {
        return service.create(staffId, RequestMeta.clientIp(http), req);
    }

    @GetMapping("/v1/reports/schedules")
    @PreAuthorize("hasAuthority('reports:view')")
    public List<ReportScheduleService.Summary> list() {
        return service.list();
    }
}
