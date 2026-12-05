package com.nabd.hms.patient.internal;

import com.nabd.hms.common.TenantContext;
import com.nabd.hms.patient.api.FamilyLinks;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** FIN-029: {@link FamilyLinks} over patients.guardian_id and patient_proxies (active only). Read live, never cached. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class JdbcFamilyLinks implements FamilyLinks {

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;

    JdbcFamilyLinks(JdbcTemplate jdbc, TenantContext tenantContext) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
    }

    @Override
    public boolean linked(UUID a, UUID b) {
        UUID tenant = tenantContext.current();
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM patients x JOIN patients y ON y.tenant_id = x.tenant_id
                                WHERE x.tenant_id = ? AND x.id = ? AND y.id = ? AND x.status = 'active' AND y.status = 'active'
                                  AND (x.guardian_id = y.id OR y.guardian_id = x.id
                                       OR EXISTS (SELECT 1 FROM patient_proxies p WHERE p.tenant_id = x.tenant_id AND p.status = 'active'
                                                   AND ((p.subject_patient_id = x.id AND p.proxy_patient_id = y.id)
                                                     OR (p.subject_patient_id = y.id AND p.proxy_patient_id = x.id)))))
                """, Boolean.class, tenant, a, b));
    }

    @Override
    public List<Member> members(UUID patientId) {
        UUID tenant = tenantContext.current();
        Map<UUID, Member> out = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT y.id, y.name, 'guardian' AS relation FROM patients x JOIN patients y ON y.id = x.guardian_id AND y.tenant_id = x.tenant_id
                 WHERE x.tenant_id = ? AND x.id = ? AND y.status = 'active'
                UNION ALL
                SELECT x.id, x.name, 'dependant' FROM patients x WHERE x.tenant_id = ? AND x.guardian_id = ? AND x.status = 'active'
                UNION ALL
                SELECT y.id, y.name, p.relation FROM patient_proxies p JOIN patients y ON y.tenant_id = p.tenant_id
                   AND y.id = CASE WHEN p.subject_patient_id = ? THEN p.proxy_patient_id ELSE p.subject_patient_id END
                 WHERE p.tenant_id = ? AND p.status = 'active' AND ? IN (p.subject_patient_id, p.proxy_patient_id) AND y.status = 'active'
                """, tenant, patientId, tenant, patientId, patientId, tenant, patientId)) {
            out.putIfAbsent((UUID) r.get("id"), new Member((UUID) r.get("id"), (String) r.get("name"), (String) r.get("relation")));
        }
        out.remove(patientId);
        return new ArrayList<>(out.values());
    }

    @Override
    public Optional<String> contactPhone(UUID patientId) {
        return jdbc.queryForList("SELECT phone FROM patients WHERE tenant_id = ? AND id = ? AND status = 'active' AND phone IS NOT NULL AND phone <> ''",
                String.class, tenantContext.current(), patientId).stream().findFirst();
    }
}
