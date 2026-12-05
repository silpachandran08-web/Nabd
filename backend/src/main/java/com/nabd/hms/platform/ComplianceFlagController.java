package com.nabd.hms.platform;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.RequestMeta;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FIN-034: per-market compliance flags (today only referral_fees_allowed). Platform operators only, on the compliance-gated authority
 * compliance_flags:edit; clinics cannot read or write them. A market with no row is OFF. Every change is audited with the reason (which must
 * carry the counsel sign-off reference when enabling).
 */
@RestController
public class ComplianceFlagController {

    public record FlagRequest(boolean enabled, @NotBlank @Size(max = 500) String reason) {
    }

    private static final Set<String> REGIONS = Set.of("IN", "AE", "SA", "QA");
    private static final Set<String> FLAGS = Set.of("referral_fees_allowed");

    private final JdbcTemplate jdbc;
    private final PlatformAudit audit;

    ComplianceFlagController(JdbcTemplate jdbc, PlatformAudit audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @GetMapping("/v1/platform/compliance-flags")
    @PreAuthorize("hasAuthority('compliance_flags:edit')")
    public List<Map<String, Object>> list() {
        return jdbc.queryForList("SELECT region_code AS \"regionCode\", flag_code AS \"flagCode\", enabled, reason, set_at AS \"setAt\" "
                + "FROM master.market_compliance_flags ORDER BY region_code, flag_code");
    }

    @PutMapping("/v1/platform/compliance-flags/{regionCode}/{flagCode}")
    @PreAuthorize("hasAuthority('compliance_flags:edit')")
    @Transactional
    public Map<String, Object> set(@PathVariable String regionCode, @PathVariable String flagCode, @Valid @RequestBody FlagRequest req,
                                   @AuthenticationPrincipal Jwt jwt, HttpServletRequest http) {
        if (!REGIONS.contains(regionCode) || !FLAGS.contains(flagCode)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "unknown-flag", "UNKNOWN_FLAG", "Unknown market or flag.");
        }
        UUID operator = UUID.fromString(jwt.getSubject());
        jdbc.update("INSERT INTO master.market_compliance_flags (region_code, flag_code, enabled, reason, set_by, set_at) VALUES (?,?,?,?,?,now()) "
                + "ON CONFLICT (region_code, flag_code) DO UPDATE SET enabled = EXCLUDED.enabled, reason = EXCLUDED.reason, set_by = EXCLUDED.set_by, set_at = now()",
                regionCode, flagCode, req.enabled(), req.reason(), operator);
        audit.record(null, operator, RequestMeta.clientIp(http), "platform_compliance_flag.set", "compliance_flag", null,
                Map.of("regionCode", regionCode, "flagCode", flagCode, "enabled", req.enabled(), "reason", req.reason()));
        return Map.of("regionCode", regionCode, "flagCode", flagCode, "enabled", req.enabled());
    }
}
