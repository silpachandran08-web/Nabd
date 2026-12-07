package com.nabd.hms.exchange.policy;

import com.nabd.hms.exchange.api.AccessPolicies;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-029: reports the department and care-team facts (care team = explicit members plus the doctor of a visit in scope) of a read, from the facility policy as it is now. Reads only (the writer is
 * {@link AccessPolicyService}); the PDP decides. Default with no policy row: SAME_DEPT_PLUS_REFERRED.
 */
@Component
class AccessPolicyViews implements AccessPolicies {

    static final String DEFAULT_MODE = "SAME_DEPT_PLUS_REFERRED";

    private final JdbcTemplate jdbc;

    AccessPolicyViews(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, ViewFacts> viewFacts(UUID tenantId, UUID staffId, Collection<UUID> patientIds, UUID encounterId) {
        String mode = jdbc.queryForList("SELECT visibility_mode FROM facility_access_policies WHERE tenant_id = ?", String.class, tenantId)
                .stream().findFirst().orElse(DEFAULT_MODE);
        // the legs of the patient in scope: one encounter (every leg shares queue_entries.encounter_id) or all of them
        String legs = "FROM queue_entries q WHERE q.tenant_id = ? AND q.patient_id = p.id AND (?::uuid IS NULL OR COALESCE(q.encounter_id, q.id) = ?)";
        String sql = "SELECT p.id, (SELECT s.department_id IS NOT NULL FROM staff s WHERE s.tenant_id = ? AND s.id = ?) AS has_dept, "
                + "EXISTS (SELECT 1 " + legs + ") AS has_enc, "
                + "EXISTS (SELECT 1 " + legs + " AND q.department_id = (SELECT s.department_id FROM staff s WHERE s.tenant_id = ? AND s.id = ?)) AS seen, "
                + "(EXISTS (SELECT 1 FROM care_team_members c JOIN queue_entries cq ON cq.id = c.encounter_id WHERE c.tenant_id = ? AND c.staff_id = ? "
                + "AND cq.patient_id = p.id AND (?::uuid IS NULL OR c.encounter_id = ?)) "
                + "OR EXISTS (SELECT 1 " + legs + " AND q.doctor_id = ?) "
                + "OR (?::uuid IS NULL AND EXISTS (SELECT 1 FROM appointments a WHERE a.tenant_id = ? AND a.patient_id = p.id AND a.doctor_id = ?))) AS care, "
                + "(SELECT string_agg(DISTINCT o.effect, ',') FROM department_visibility_overrides o WHERE o.tenant_id = ? "
                + "AND o.viewer_department_id = (SELECT s.department_id FROM staff s WHERE s.tenant_id = ? AND s.id = ?) "
                + "AND o.source_department_id IN (SELECT q.department_id " + legs + ")) AS ov "
                + "FROM unnest(?::uuid[]) AS p(id)";
        Map<UUID, ViewFacts> out = new HashMap<>();
        jdbc.query(con -> {
            var ps = con.prepareStatement(sql);
            int i = 1;
            for (Object a : new Object[]{tenantId, staffId,
                    tenantId, encounterId, encounterId,
                    tenantId, encounterId, encounterId, tenantId, staffId,
                    tenantId, staffId, encounterId, encounterId,
                    tenantId, encounterId, encounterId, staffId, encounterId, tenantId, staffId,
                    tenantId, tenantId, staffId, tenantId, encounterId, encounterId}) {
                ps.setObject(i++, a);
            }
            ps.setArray(i, con.createArrayOf("uuid", patientIds.toArray()));
            return ps;
        }, rs -> {
            String ov = rs.getString("ov") == null ? "" : rs.getString("ov");
            String override = ov.contains("allow") ? "allow" : ov.contains("deny") ? "deny" : "none";
            out.put(rs.getObject("id", UUID.class), new ViewFacts(mode, rs.getBoolean("has_dept"), rs.getBoolean("has_enc"),
                    rs.getBoolean("seen"), rs.getBoolean("care"), override));
        });
        return out;
    }

    static List<String> modes() {
        return List.of("ALL_DEPARTMENTS", DEFAULT_MODE, "CARE_TEAM_ONLY");
    }
}
