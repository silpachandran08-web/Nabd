package com.nabd.hms.lab;

import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.lab.LabReportService.Inbox;
import com.nabd.hms.lab.LabReportService.Item;
import com.nabd.hms.lab.LabReportService.Pdf;
import com.nabd.hms.lab.LabReportService.Released;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PHL-049: the doctor's results inbox, release to the patient, the report PDF and the release policy. Behind the `lab` entitlement. */
@RestController
public class LabReportController {

    @io.swagger.v3.oas.annotations.media.Schema(name = "LabReportPolicyRequest")
    public record PolicyRequest(boolean sensitive, boolean autoRelease) {
    }

    public record SettingsRequest(@Min(1) @Max(168) Integer autoReleaseHours) {
    }

    public record Settings(Integer autoReleaseHours) {
    }

    private final LabReportService service;

    LabReportController(LabReportService service) {
        this.service = service;
    }

    /** Validated reports of the caller's own orders, newest first, with the unread count. unread=true narrows to the unseen ones. */
    @PhiRead("lab_report_inbox")
    @GetMapping("/v1/lab/reports/inbox")
    @PreAuthorize("hasAuthority('lab:view')")
    public Inbox inbox(@CurrentStaff UUID staffId, @RequestParam(defaultValue = "false") boolean unread) {
        return service.inbox(staffId, unread);
    }

    /** Reports held back from the patient (doctor-first, sensitive): what the lab can release. */
    @PhiRead("lab_report_withheld")
    @GetMapping("/v1/lab/reports/withheld")
    @PreAuthorize("hasAuthority('lab:release')")
    public List<Item> withheld() {
        return service.withheld();
    }

    @Idempotent
    @PostMapping("/v1/lab/reports/{id}/ack")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('lab:view')")
    public void ack(@CurrentStaff UUID staffId, @PathVariable UUID id, HttpServletRequest http) {
        service.acknowledge(staffId, RequestMeta.clientIp(http), id);
    }

    /** The ordering doctor (or a lab:release holder) sends the report to the patient. 409 when it is not withheld any more. */
    @Idempotent
    @PostMapping("/v1/lab/reports/{id}/release")
    @PreAuthorize("hasAnyAuthority('lab:order','lab:release')")
    public Released release(@CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, HttpServletRequest http) {
        return service.release(staffId, canRelease(jwt), RequestMeta.clientIp(http), id);
    }

    @PhiRead("lab_report_pdf")
    @GetMapping("/v1/lab/reports/{id}/pdf")
    @PreAuthorize("hasAuthority('lab:view')")
    public ResponseEntity<byte[]> pdf(@CurrentStaff UUID staffId, @AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        Pdf pdf = service.pdf(staffId, canRelease(jwt), id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"lab-report.pdf\"")
                .header("X-Content-SHA256", pdf.sha256()).body(pdf.bytes());
    }

    /** Marks a test sensitive and/or opts it in to auto-release. 400 when both are set. */
    @PutMapping("/v1/lab/tests/{id}/release-policy")
    @PreAuthorize("hasAuthority('lab:catalogue')")
    public PolicyRequest policy(@CurrentStaff UUID staffId, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody PolicyRequest req, HttpServletRequest http) {
        service.setReleasePolicy(staffId, RequestMeta.clientIp(http), id, req.sensitive(), req.autoRelease());
        return req;
    }

    @GetMapping("/v1/lab/reports/settings")
    @PreAuthorize("hasAuthority('lab:catalogue')")
    public Settings settings() {
        return new Settings(service.autoReleaseHours());
    }

    /** The hours a report waits for the doctor before it goes to the patient; null turns the timer off. */
    @PutMapping("/v1/lab/reports/settings")
    @PreAuthorize("hasAuthority('lab:catalogue')")
    public Settings settings(@CurrentStaff UUID staffId, @jakarta.validation.Valid @RequestBody SettingsRequest req, HttpServletRequest http) {
        service.setAutoReleaseHours(staffId, RequestMeta.clientIp(http), req.autoReleaseHours());
        return new Settings(req.autoReleaseHours());
    }

    private static boolean canRelease(Jwt jwt) {
        List<String> p = jwt.getClaimAsStringList("permissions");
        return p != null && p.contains("lab:release");
    }
}
