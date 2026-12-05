package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabQcRepository.Violation;
import com.nabd.hms.lab.LabQcService.Chart;
import com.nabd.hms.lab.LabQcService.LotBody;
import com.nabd.hms.lab.LabQcService.LotView;
import com.nabd.hms.lab.LabQcService.RunBody;
import com.nabd.hms.lab.LabQcService.RunRecorded;
import com.nabd.hms.lab.LabQcService.SummaryLine;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

/** PHL-054: QC lots, runs with the Westgard check, corrective actions, the Levey-Jennings data and the monthly summary. All need lab:qc; behind the `lab` entitlement. */
@RestController
public class LabQcController {

    public record CorrectiveBody(@NotBlank @Size(max = 120) String action, @Size(max = 1000) String note) {
    }

    public record Created(UUID id) {
    }

    private final LabQcService service;

    LabQcController(LabQcService service) {
        this.service = service;
    }

    @Idempotent
    @PostMapping("/v1/lab/qc/lots")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('lab:qc')")
    public Created createLot(@CurrentStaff UUID staffId, @RequestBody @jakarta.validation.Valid LotRequest req, HttpServletRequest http) {
        return new Created(service.createLot(staffId, RequestMeta.clientIp(http), new LotBody(req.material(), req.lotNo(), req.expiry(), req.targets())));
    }

    public record LotRequest(@NotBlank @Size(max = 120) String material, @NotBlank @Size(max = 60) String lotNo, LocalDate expiry,
                             @jakarta.validation.constraints.NotEmpty @Size(max = 100) List<LabQcService.TargetBody> targets) {
    }

    public record RunRequest(UUID analyserId, @jakarta.validation.constraints.NotNull UUID lotId,
                             @jakarta.validation.constraints.NotEmpty @Size(max = 60) List<LabQcService.ResultBody> results) {
    }

    @GetMapping("/v1/lab/qc/lots")
    @PreAuthorize("hasAuthority('lab:qc')")
    public List<LotView> lots() {
        return service.lots();
    }

    /** 201 with the evaluation per analyte. 404 unknown lot, 409 qc-lot-expired, 400 a value without a target. */
    @Idempotent
    @PostMapping("/v1/lab/qc/runs")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('lab:qc')")
    public RunRecorded record(@CurrentStaff UUID staffId, @RequestBody @jakarta.validation.Valid RunRequest req, HttpServletRequest http) {
        return service.recordRun(staffId, RequestMeta.clientIp(http), new RunBody(req.analyserId(), req.lotId(), req.results()));
    }

    @Idempotent
    @PostMapping("/v1/lab/qc/runs/{id}/corrective-actions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('lab:qc')")
    public void correct(@CurrentStaff UUID staffId, @PathVariable UUID id, @RequestBody @jakarta.validation.Valid CorrectiveBody req, HttpServletRequest http) {
        service.correct(staffId, RequestMeta.clientIp(http), id, req.action(), req.note());
    }

    @GetMapping("/v1/lab/qc/charts")
    @PreAuthorize("hasAuthority('lab:qc')")
    public Chart chart(@RequestParam UUID testId, @RequestParam UUID lotId, @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return service.chart(testId, lotId, from, to);
    }

    /** Rejections and warnings still open (open=true) or all of the last 500. */
    @GetMapping("/v1/lab/qc/violations")
    @PreAuthorize("hasAuthority('lab:qc')")
    public List<Violation> violations(@RequestParam(defaultValue = "true") boolean open) {
        return service.violations(open);
    }

    private static YearMonth parseMonth(String month) {
        try {
            return YearMonth.parse(month);
        } catch (java.time.format.DateTimeParseException e) {
            throw new com.nabd.hms.common.ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "month must be yyyy-MM.");
        }
    }

    @GetMapping("/v1/lab/qc/summary")
    @PreAuthorize("hasAuthority('lab:qc')")
    public List<SummaryLine> summary(@RequestParam String month) {
        return service.summary(parseMonth(month));
    }

    @GetMapping("/v1/lab/qc/summary/pdf")
    @PreAuthorize("hasAuthority('lab:qc')")
    public ResponseEntity<byte[]> summaryPdf(@RequestParam String month) {
        LabQcService.Pdf pdf = service.summaryPdf(parseMonth(month));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"qc-summary-" + pdf.month() + ".pdf\"").body(pdf.bytes());
    }
}
