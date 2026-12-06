package com.nabd.hms.engagement;

import com.nabd.hms.engagement.dto.ReferralProgramSettingsRequest;
import com.nabd.hms.engagement.dto.ReferralProgramSettingsResponse;
import com.nabd.hms.engagement.dto.ReferralRewardsPage;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** COM-059: the clinic's referral programme settings and the referrer table (owner.growth, Referral rewards tab). */
@RestController
@RequestMapping("/v1/setup/referral-program")
public class ReferralProgramController {

    private final ReferralProgramService service;

    ReferralProgramController(ReferralProgramService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('setup:view')")
    public ReferralProgramSettingsResponse get() {
        return service.get();
    }

    @PutMapping
    @PreAuthorize("hasAuthority('setup:edit')")
    public ReferralProgramSettingsResponse put(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ReferralProgramSettingsRequest req) {
        return service.put(UUID.fromString(jwt.getSubject()), req);
    }

    @GetMapping("/rewards")
    @PreAuthorize("hasAuthority('setup:view')")
    public ReferralRewardsPage rewards(@RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset) {
        return service.rows(limit, offset);
    }
}
