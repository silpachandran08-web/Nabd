package com.nabd.hms.clinical;

import com.nabd.hms.clinical.TeleDtos.PublicSession;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CLN-059: the patient's secure link (patient-web /tele/&lt;token&gt;). No sign-in: the random token is the key, 30 calls a minute per IP.
 * Unknown tokens are one 404; an expired link is 410 LINK_EXPIRED. The answer is the doctor's name and registration number, the start,
 * and (only when the doctor has started, the device check is done and the visit is within 10 minutes of its start) a 10-minute join link.
 * shortcut: the spec's one-time-code step (T-179) is not built; the link alone opens the page, and the doctor still verifies identity.
 */
@RestController
@RequestMapping("/v1/public/tele")
class PublicTeleController {

    static final int PER_MINUTE = 30;
    private static final int MAX_TOKEN = 200;

    private final TeleService service;
    private final TenantScope tenantScope;
    private final Clock clock;
    // shortcut: per-replica fixed one-minute window (30 x replicas in all); move to the shared limiter when it gets per-route buckets.
    private final Map<String, long[]> windows = new ConcurrentHashMap<>();

    PublicTeleController(TeleService service, TenantScope tenantScope, Clock clock) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.clock = clock;
    }

    @ClinicalReadScope.NoPatientData // the doctor's name and registration, the start time and a link: nothing about the patient
    @GetMapping("/{token}")
    ResponseEntity<PublicSession> open(@PathVariable String token, HttpServletRequest http) {
        String ip = RequestMeta.clientIp(http);
        limit(ip);
        PublicSession s = tenantScope.run(tenant(token), () -> service.open(token, ip));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(s);
    }

    @PostMapping("/{token}/device-check")
    ResponseEntity<Void> deviceCheck(@PathVariable String token, HttpServletRequest http) {
        String ip = RequestMeta.clientIp(http);
        limit(ip);
        tenantScope.run(tenant(token), () -> service.deviceChecked(token, ip));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static java.util.UUID tenant(String token) {
        if (token.length() > MAX_TOKEN) {
            throw new ApiException(HttpStatus.NOT_FOUND, "UNKNOWN_LINK", "Unknown link", "This link is not valid.");
        }
        return TeleService.tenantOf(token);
    }

    private void limit(String ip) {
        long minute = clock.millis() / 60_000;
        if (windows.size() > 10_000) windows.values().removeIf(w -> w[0] != minute);
        long[] w = windows.compute(String.valueOf(ip), (k, v) -> v == null || v[0] != minute ? new long[]{minute, 1} : new long[]{minute, v[1] + 1});
        if (w[1] > PER_MINUTE) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many requests", "Too many tries from this network. Try again in a minute.");
        }
    }

    /** Tests only: start every IP's window afresh. */
    void resetLimits() {
        windows.clear();
    }
}
