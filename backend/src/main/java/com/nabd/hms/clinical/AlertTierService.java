package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.RxReasonOption;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.platform.PlatformAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-033: how a warning is presented, per (kind, severity), from the region's active alert_tiers version (V3880, changed
 * only by a CSO activation). interruptive = modal on add or sign, required_decision = inline with a reason before sign,
 * advisory = inline, no reason.
 *
 * Safe by construction: the answer for a (kind, severity) the table does not know, or for a region with no active
 * version, or when the table cannot be read, is what the code decided before this story (a decision is needed or not).
 * The tier can make a gate STRICTER than that, and can never make a gate that exists today advisory (clamp below, and the
 * same floor in alert_tier_activate).
 */
@Service
public class AlertTierService {

    static final String INTERRUPTIVE = "interruptive";
    static final String REQUIRED = "required_decision";
    static final String ADVISORY = "advisory";
    private static final List<String> KINDS = List.of(RxSafetyChecks.KIND_ALLERGY, RxSafetyChecks.KIND_PREGNANCY,
            RxSafetyChecks.KIND_CONTROLLED, RxInteractionRules.KIND_DDI, RxInteractionRules.KIND_DUPLICATE);
    private static final Logger log = LoggerFactory.getLogger(AlertTierService.class);

    /** The active tiers of a region. version 0 = none active (every answer is the built-in rule). */
    /** The tiers V3880 seeds as version 1 (today's behaviour). Keep in step with the migration. */
    static final Map<String, String> V1_DEFAULTS = Map.ofEntries(
            Map.entry("allergy:severe", INTERRUPTIVE), Map.entry("allergy:moderate", ADVISORY), Map.entry("allergy:mild", ADVISORY),
            Map.entry("pregnancy:severe", INTERRUPTIVE), Map.entry("pregnancy:caution", REQUIRED), Map.entry("controlled:caution", REQUIRED),
            Map.entry("ddi:contraindicated", INTERRUPTIVE), Map.entry("ddi:major", INTERRUPTIVE),
            Map.entry("ddi:moderate", ADVISORY), Map.entry("ddi:minor", ADVISORY),
            Map.entry("duplicate:contraindicated", REQUIRED), Map.entry("duplicate:major", REQUIRED),
            Map.entry("duplicate:moderate", ADVISORY), Map.entry("duplicate:minor", ADVISORY));

    record Tiers(int version, Map<String, String> byKey) {
        static final Tiers BASELINE = new Tiers(0, Map.of());

        String tier(String kind, String severity, boolean builtInRequiresDecision) {
            String t = byKey.get(kind + ":" + severity);
            if (t == null && version > 0) {
                t = V1_DEFAULTS.get(kind + ":" + severity); // a version that names only some rows keeps the shipped tier for the rest
            }
            if (t == null) {
                return builtInRequiresDecision ? REQUIRED : ADVISORY;
            }
            return ADVISORY.equals(t) && builtInRequiresDecision ? REQUIRED : t; // the floor: never below today's gate
        }

        /** The finding with its tier set and requiresDecision following it. */
        RxSafetyService.Finding apply(RxSafetyService.Finding f) {
            String t = tier(f.kind(), f.severity(), f.requiresDecision());
            return new RxSafetyService.Finding(f.kind(), f.severity(), f.message(), f.matched(), !ADVISORY.equals(t), f.interaction(), t);
        }
    }

    public record TierRow(String kind, String severity, String tier) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformAudit platformAudit;
    private final ObjectMapper mapper;

    AlertTierService(JdbcTemplate jdbc, PlatformAudit platformAudit, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.platformAudit = platformAudit;
        this.mapper = mapper;
    }

    /** Read on every call (no cache) so an activation applies to the very next warning. A failed read is logged and gives
     * the built-in rules; inside a Postgres transaction a failed statement also aborts the transaction, so the caller then
     * fails closed (an error, never a silently lighter gate). */
    Tiers forRegion(String region) {
        try {
            int[] version = {0};
            Map<String, String> byKey = new HashMap<>();
            jdbc.query("SELECT v.version, a.kind, a.severity, a.tier FROM alert_tier_versions v JOIN alert_tiers a "
                    + "ON a.region = v.region AND a.version = v.version WHERE v.region = ? AND v.status = 'active'", rs -> {
                version[0] = rs.getInt("version");
                byKey.put(rs.getString("kind") + ":" + rs.getString("severity"), rs.getString("tier"));
            }, region);
            return version[0] == 0 ? Tiers.BASELINE : new Tiers(version[0], Map.copyOf(byKey));
        } catch (DataAccessException e) {
            log.warn("alert tiers unreadable for region {}; using the built-in rules", region, e);
            return Tiers.BASELINE;
        }
    }

    /** GET /v1/clinical/alert-tiers: the effective tiers and the reason lists. */
    public Map<String, Object> effective(String region) {
        Tiers t = forRegion(region);
        List<Map<String, String>> tiers = t.byKey().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(e -> {
            String[] ks = e.getKey().split(":", 2);
            return Map.of("kind", ks[0], "severity", ks[1], "tier", e.getValue());
        }).toList();
        Map<String, List<RxReasonOption>> reasons = new LinkedHashMap<>();
        KINDS.forEach(k -> reasons.put(k, RxSafetyChecks.reasonOptions(k)));
        return Map.of("version", t.version(), "tiers", tiers, "reasons", reasons);
    }

    /** CLN-034: every (kind, severity) whose tier differs from the version it replaces, as "kind:severity" -> [before, after]. */
    static List<Map<String, String>> changes(Tiers before, List<TierRow> rows) {
        return rows.stream().map(r -> Map.of("rule", r.kind() + ":" + r.severity(), "before", before.tier(r.kind(), r.severity(), false),
                "after", r.tier())).filter(m -> !m.get("before").equals(m.get("after"))).toList();
    }

    /** The CSO activation: one new version for the region, active at once, superseding the previous one. */
    public Map<String, Object> activate(String region, List<TierRow> rows, String csoAckRef, String reason, UUID operatorId, String ip) {
        if (reason == null || reason.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "A reason for the activation is required.");
        }
        Tiers before = forRegion(region);
        String json = mapper.writeValueAsString(rows);
        Map<String, Object> r = jdbc.queryForMap("SELECT * FROM alert_tier_activate(?, ?::jsonb, ?, ?)", region, json, csoAckRef,
                operatorId == null ? null : operatorId.toString());
        String outcome = (String) r.get("outcome");
        switch (outcome) {
            case "activated" -> platformAudit.record(null, operatorId, ip, "alert_tiers.version_activated", "alert_tier_version",
                    (UUID) r.get("version_id"), Map.of("region", region, "version", r.get("version"), "csoAckRef", csoAckRef.trim(), "rows", rows.size(),
                            "reason", reason.trim(), "changes", changes(before, rows)));
            case "cso_required" -> throw new ApiException(HttpStatus.CONFLICT, "CSO_ACK_REQUIRED", "CSO acknowledgement required",
                    "An alert tier version is clinical content; send csoAckRef.");
            case "below_floor" -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "TIER_BELOW_FLOOR", "Tier below the safety floor",
                    "A warning that needs a recorded decision today cannot be made advisory.");
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "TIERS_INVALID", "Tiers invalid",
                    "Send a known region and one row per kind and severity with a known tier.");
        }
        return Map.of("region", region, "version", r.get("version"), "status", "active");
    }
}
