package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * PHL-058: the report link a referring doctor gets: {@code <clinic id>.<256-bit token>}. Only the token's hash is stored; the clinic id in
 * front picks the tenant (RLS) for the lookup. Unknown, expired, ended (a newer version replaced it) or malformed links all get the same 404.
 * shortcut: no per-IP rate limit (the token is unguessable) and no OTP on top of it, see DECISIONS_PENDING; add one if the doctor's
 * identity must be proven.
 */
@RestController
@RequestMapping("/v1/public/lab/referrer-reports")
class PublicLabReferrerReportController {

    private final LabReferralService service;
    private final TenantScope tenantScope;

    PublicLabReferrerReportController(LabReferralService service, TenantScope tenantScope) {
        this.service = service;
        this.tenantScope = tenantScope;
    }

    @GetMapping("/{link}/pdf")
    ResponseEntity<byte[]> pdf(@PathVariable String link) {
        UUID tenantId = clinicOf(link);
        String token = link.substring(37);
        byte[] pdf = tenantScope.run(tenantId, () -> service.publicPdf(token)).orElseThrow(PublicLabReferrerReportController::unknown);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                .header("Content-Disposition", "inline; filename=\"lab-report.pdf\"").body(pdf);
    }

    private static UUID clinicOf(String link) {
        try {
            if (link.length() > 37 && link.length() < 100 && link.charAt(36) == '.') return UUID.fromString(link.substring(0, 36));
        } catch (IllegalArgumentException ignored) {
            // falls through to the uniform 404
        }
        throw unknown();
    }

    private static ApiException unknown() {
        return new ApiException(HttpStatus.NOT_FOUND, "UNKNOWN_LINK", "Unknown link", "This report link is not valid.");
    }
}
