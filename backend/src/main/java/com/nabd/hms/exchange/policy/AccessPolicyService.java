package com.nabd.hms.exchange.policy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * IDC-029: the single writer of facility_access_policies, department_visibility_overrides and sensitive_category_rules. Every change
 * (checked step-up in the controller; one token, one change) bumps policy_version under a row lock, writes an audit row with the
 * whole policy before and after, and publishes organization.access_policy.changed.v1. Nothing is cached: the PEP reads the policy on
 * each request, so a change applies on the next one.
 */
@Service
@Transactional
class AccessPolicyService {

    static final String STEP_UP_TARGET = "access-policy";
    /** IDC-028 sensitivity categories. A sensitive category can only be tightened: it is never visible to the whole facility (floor rule). */
    static final Set<String> CATEGORIES = Set.of("mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence");
    private static final Set<String> VIEWERS = Set.of("care_team", "author_only");

    @io.swagger.v3.oas.annotations.media.Schema(name = "AccessPolicySettings") // simple names clash with queue/pharmacy schemas
    record Policy(String visibilityMode, boolean doctorOwnPatientsDefault, List<String> breakGlassRoles, int breakGlassMinutes,
                  String exchangeApproverFallback, int approvalSlaMinutes, long policyVersion, Instant updatedAt) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DepartmentVisibilityCell") // simple names clash with queue/pharmacy schemas
    record Cell(UUID viewerDepartmentId, UUID sourceDepartmentId, String effect) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "SensitiveCategoryRule") // simple names clash with queue/pharmacy schemas
    record Rule(String category, List<UUID> departmentIds, String viewers) {
    }

    record Snapshot(Policy policy, List<Cell> cells, List<Rule> rules) {
    }

    /** The PUT /access-policy body; every field is required so the stored policy is always complete. */
    record PolicyChange(String visibilityMode, Boolean doctorOwnPatientsDefault, List<String> breakGlassRoles, Integer breakGlassMinutes,
                        String exchangeApproverFallback, Integer approvalSlaMinutes) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;

    AccessPolicyService(JdbcTemplate jdbc, TenantContext tenantContext, AuditService audit, ActorDirectory actors, EventPublisher events) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
    }

    @Transactional(readOnly = true)
    Snapshot snapshot() {
        UUID t = tenantContext.current();
        Policy p = jdbc.query("SELECT visibility_mode, doctor_own_patients_default, break_glass_roles, break_glass_minutes, exchange_approver_fallback, "
                + "approval_sla_minutes, policy_version, updated_at FROM facility_access_policies WHERE tenant_id = ?", (rs, i) -> {
                    Array roles = rs.getArray("break_glass_roles");
                    return new Policy(rs.getString(1), rs.getBoolean(2), List.of((String[]) roles.getArray()), rs.getInt(4), rs.getString(5),
                            rs.getInt(6), rs.getLong(7), rs.getTimestamp(8).toInstant());
                }, t).stream().findFirst()
                // no row = the platform defaults, version 0 (the first change is made against If-Match "0")
                .orElse(new Policy(AccessPolicyViews.DEFAULT_MODE, true, List.of("owner"), 30, "owner", 1440, 0, null));
        List<Cell> cells = jdbc.query("SELECT viewer_department_id, source_department_id, effect FROM department_visibility_overrides WHERE tenant_id = ? "
                + "ORDER BY viewer_department_id, source_department_id", (rs, i) -> new Cell(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)), t);
        List<Rule> rules = jdbc.query("SELECT category, department_ids, viewers FROM sensitive_category_rules WHERE tenant_id = ? ORDER BY category", (rs, i) ->
                new Rule(rs.getString(1), List.of((UUID[]) rs.getArray(2).getArray()), rs.getString(3)), t);
        return new Snapshot(p, cells, rules);
    }

    void changePolicy(UUID staff, String ifMatch, UUID stepUpId, PolicyChange c) {
        List<String> roles = c.breakGlassRoles();
        if (!AccessPolicyViews.modes().contains(c.visibilityMode()) || c.doctorOwnPatientsDefault() == null || roles == null || roles.isEmpty()
                || roles.stream().anyMatch(r -> r == null || r.isBlank() || r.length() > 40) || c.breakGlassMinutes() == null
                || c.breakGlassMinutes() < 5 || c.breakGlassMinutes() > 120 || c.exchangeApproverFallback() == null || c.exchangeApproverFallback().isBlank()
                || c.exchangeApproverFallback().length() > 40 || c.approvalSlaMinutes() == null || c.approvalSlaMinutes() < 15 || c.approvalSlaMinutes() > 10080) {
            throw unprocessable("invalid-access-policy", "INVALID_POLICY", "A field of the access policy is missing or out of range.");
        }
        change(staff, ifMatch, stepUpId, t -> jdbc.update("UPDATE facility_access_policies SET visibility_mode = ?, doctor_own_patients_default = ?, "
                        + "break_glass_roles = ?::text[], break_glass_minutes = ?, exchange_approver_fallback = ?, approval_sla_minutes = ? WHERE tenant_id = ?",
                c.visibilityMode(), c.doctorOwnPatientsDefault(), pgArray(roles), c.breakGlassMinutes(), c.exchangeApproverFallback(), c.approvalSlaMinutes(), t));
    }

    void changeCells(UUID staff, String ifMatch, UUID stepUpId, List<Cell> cells) {
        Set<List<UUID>> seen = new HashSet<>();
        Set<UUID> ids = new HashSet<>();
        for (Cell c : cells == null ? List.<Cell>of() : cells) {
            if (c.viewerDepartmentId() == null || c.sourceDepartmentId() == null || c.viewerDepartmentId().equals(c.sourceDepartmentId())
                    || !("allow".equals(c.effect()) || "deny".equals(c.effect())) || !seen.add(List.of(c.viewerDepartmentId(), c.sourceDepartmentId()))) {
                throw unprocessable("invalid-department-visibility", "INVALID_CELL", "Each cell needs two different departments and an effect of allow or deny, once per pair.");
            }
            ids.add(c.viewerDepartmentId());
            ids.add(c.sourceDepartmentId());
        }
        UUID tenant = tenantContext.current();
        Integer known = ids.isEmpty() ? 0 : jdbc.queryForObject("SELECT count(*) FROM departments WHERE tenant_id = ? AND id = ANY (?::uuid[])", Integer.class, tenant, pgArray(ids));
        if (known == null || known != ids.size()) {
            throw unprocessable("invalid-department-visibility", "UNKNOWN_DEPARTMENT", "A department in the matrix does not exist.");
        }
        List<Cell> list = cells == null ? List.of() : cells;
        change(staff, ifMatch, stepUpId, t -> {
            jdbc.update("DELETE FROM department_visibility_overrides WHERE tenant_id = ?", t);
            for (Cell c : list) {
                jdbc.update("INSERT INTO department_visibility_overrides (tenant_id, viewer_department_id, source_department_id, effect) VALUES (?,?,?,?)",
                        t, c.viewerDepartmentId(), c.sourceDepartmentId(), c.effect());
            }
        });
    }

    void changeRules(UUID staff, String ifMatch, UUID stepUpId, List<Rule> rules) {
        List<Rule> list = rules == null ? List.of() : rules;
        Set<String> seen = new HashSet<>();
        Set<UUID> deptIds = new HashSet<>();
        for (Rule r : list) {
            if (r.category() == null || !CATEGORIES.contains(r.category()) || !seen.add(r.category())) {
                throw unprocessable("invalid-sensitive-category", "INVALID_CATEGORY", "Each rule names one known sensitive category, once.");
            }
            // PHI floor: a sensitive category is never visible to everyone. Only care_team and author_only are storable (a tightening).
            if (r.viewers() == null || !VIEWERS.contains(r.viewers())) {
                throw unprocessable("floor-rule", "FLOOR_RULE", "A sensitive category cannot be made visible to everyone; the widest allowed is the care team.");
            }
            if (r.departmentIds() != null) {
                deptIds.addAll(r.departmentIds());
            }
        }
        UUID tenant = tenantContext.current();
        Integer known = deptIds.isEmpty() ? 0 : jdbc.queryForObject("SELECT count(*) FROM departments WHERE tenant_id = ? AND id = ANY (?::uuid[])", Integer.class, tenant, pgArray(deptIds));
        if (known == null || known != deptIds.size()) {
            throw unprocessable("invalid-sensitive-category", "UNKNOWN_DEPARTMENT", "A department in a rule does not exist.");
        }
        change(staff, ifMatch, stepUpId, t -> {
            jdbc.update("DELETE FROM sensitive_category_rules WHERE tenant_id = ?", t);
            for (Rule r : list) {
                jdbc.update("INSERT INTO sensitive_category_rules (tenant_id, category, viewers, department_ids) VALUES (?,?,?,?::uuid[])",
                        t, r.category(), r.viewers(), pgArray(r.departmentIds() == null ? List.of() : r.departmentIds()));
            }
        });
    }

    /** The one write path: lock, If-Match, one-use step-up, apply, bump the version, audit before/after, publish. */
    void change(UUID staff, String ifMatch, UUID stepUpId, Consumer<UUID> apply) {
        if (ifMatch == null || ifMatch.isBlank()) { // no last-write-wins: the caller must say which version it read
            throw new ApiException(HttpStatus.PRECONDITION_REQUIRED, "if-match-required", "If-Match required", "Send the policy version you read in If-Match, then retry.",
                    Map.of("code", "IF_MATCH_REQUIRED"));
        }
        UUID t = tenantContext.current();
        jdbc.update("INSERT INTO facility_access_policies (tenant_id, policy_version) VALUES (?, 0) ON CONFLICT (tenant_id) DO NOTHING", t);
        Object[] row = jdbc.queryForObject("SELECT policy_version, step_up_ids::text FROM facility_access_policies WHERE tenant_id = ? FOR UPDATE",
                (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)}, t);
        long version = (Long) row[0];
        if (!String.valueOf(version).equals(ifMatch.replace("\"", "").trim())) {
            throw new ApiException(HttpStatus.PRECONDITION_FAILED, "version-mismatch", "Policy changed", "The policy was changed by someone else; reload and retry.",
                    Map.of("code", "VERSION_MISMATCH", "policyVersion", version));
        }
        if (((String) row[1]).contains(stepUpId.toString())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "step-up-required", "Step-up verification required", "This confirmation was already used; confirm again.",
                    Map.of("code", "STEP_UP_REQUIRED"));
        }
        Snapshot before = snapshot();
        apply.accept(t);
        jdbc.update("UPDATE facility_access_policies SET policy_version = policy_version + 1, updated_by = ?, updated_at = now(), "
                + "step_up_ids = (array_append(step_up_ids, ?::uuid))[greatest(1, cardinality(step_up_ids) - 48):] WHERE tenant_id = ?", staff, stepUpId, t);
        Snapshot after = snapshot();
        ActorDirectory.Actor actor = actors.findActor(t, staff).orElseThrow(ApiException::notFound);
        audit.record(t, "staff", staff, actor.name(), actor.role(), null, "organization.access_policy.changed", "facility_access_policy", t,
                view(before), view(after));
        events.publish(t, DomainEventType.ACCESS_POLICY_CHANGED, t, Map.of("policyVersion", after.policy().policyVersion(), "changedBy", staff));
    }

    private static Map<String, Object> view(Snapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("policy", s.policy());
        m.put("departmentVisibility", s.cells());
        m.put("sensitiveCategories", s.rules());
        return m;
    }

    private String pgArray(java.util.Collection<?> items) {
        List<String> parts = new ArrayList<>();
        items.forEach(i -> parts.add("\"" + i.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\""));
        return "{" + String.join(",", parts) + "}";
    }

    static ApiException unprocessable(String slug, String code, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, slug, "Invalid access policy", detail, Map.of("code", code));
    }
}
