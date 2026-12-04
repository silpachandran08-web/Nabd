package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * PHL-049: the QR on a lab report is a link any phone can open (patient-web /lab/verify/&lt;code&gt;), so the check is public: no sign-in,
 * per-IP rate limit from the public chain. The code is 128 random bits; an unknown, malformed or not-ours code gets the same 404. The
 * answer says the report is genuine, its version and whether a newer one replaced it; never the patient, the tests or the values.
 */
@RestController
@RequestMapping("/v1/public/lab")
class PublicLabVerifyController {

    private static final Pattern CODE = Pattern.compile("^[0-9a-f]{32}$");

    private final LabReportService service;
    private final TenantScope tenantScope;

    PublicLabVerifyController(LabReportService service, TenantScope tenantScope) {
        this.service = service;
        this.tenantScope = tenantScope;
    }

    @GetMapping("/verify/{code}")
    ResponseEntity<LabReportService.Verification> verify(@PathVariable String code, jakarta.servlet.http.HttpServletResponse res) {
        res.setHeader("Cache-Control", CacheControl.noStore().getHeaderValue()); // the 404 must not be cached either
        UUID tenant = CODE.matcher(code).matches() ? service.verifyTenant(code) : null;
        Optional<LabReportService.Verification> v = tenant == null ? Optional.empty() : tenantScope.run(tenant, () -> service.verify(code));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(v.orElseThrow(PublicLabVerifyController::unknown));
    }

    private static ApiException unknown() {
        return new ApiException(HttpStatus.NOT_FOUND, "UNKNOWN_CODE", "Unknown report", "This report could not be verified.");
    }
}
