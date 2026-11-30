package com.nabd.hms.reports;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.common.WhatsAppOtpSender;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * ADM-051: the public report link (the token is the credential; every download needs a fresh OTP to the recipient: the staff
 * member's mobile, or the external address by email). Same model as the ADM-015 export link. Codes are sent after the commit.
 */
@RestController
class ReportLinkController {

    private static final Logger log = LoggerFactory.getLogger(ReportLinkController.class);

    @Schema(name = "ReportLinkDownloadRequest")
    record DownloadBody(@NotBlank @Pattern(regexp = "^[0-9]{6}$") String otp) {
    }

    private final ReportScheduleService service;
    private final TenantScope tenantScope;
    private final WhatsAppOtpSender whatsApp;
    private final EmailSender email;

    ReportLinkController(ReportScheduleService service, TenantScope tenantScope, WhatsAppOtpSender whatsApp, EmailSender email) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.whatsApp = whatsApp;
        this.email = email;
    }

    @GetMapping("/v1/public/report-links/{token}")
    ResponseEntity<ReportScheduleService.LinkView> view(@PathVariable String token) {
        String hash = OpaqueTokens.sha256Hex(token);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tenantScope.run(service.linkTenant(hash), () -> service.view(hash)));
    }

    @PostMapping("/v1/public/report-links/{token}/otp")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Boolean> otp(@PathVariable String token) {
        String hash = OpaqueTokens.sha256Hex(token);
        ReportScheduleService.Otp otp = tenantScope.run(service.linkTenant(hash), () -> service.issueOtp(hash));
        try {
            if (otp.phone() != null) {
                whatsApp.send(otp.phone(), otp.code());
            } else {
                email.send(otp.email(), "Your Nabd report code", "Your code to open the clinic report is " + otp.code() + ". It works for 10 minutes.");
            }
        } catch (RuntimeException e) {
            log.warn("report link OTP delivery failed");
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "otp-send-failed", "Code not sent", "We could not send the code. Try again in a moment.");
        }
        return Map.of("sent", true);
    }

    @PostMapping("/v1/public/report-links/{token}/download")
    ResponseEntity<byte[]> download(@PathVariable String token, @Valid @RequestBody DownloadBody b, HttpServletRequest http) {
        String hash = OpaqueTokens.sha256Hex(token);
        ReportScheduleService.Download d = tenantScope.run(service.linkTenant(hash), () -> service.download(hash, b.otp(), RequestMeta.clientIp(http)));
        return switch (d.outcome()) {
            case OK -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .contentType(MediaType.parseMediaType("pdf".equals(d.format()) ? "application/pdf"
                            : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"nabd-report." + d.format() + "\"").body(d.file());
            case EXPIRED -> throw ReportScheduleService.gone();
            case OTP_INVALID -> throw new ApiException(HttpStatus.UNAUTHORIZED, "otp-invalid", "Code not accepted", "That code is wrong or has expired. Ask for a new one.",
                    Map.of("code", "otp-invalid"));
        };
    }
}
