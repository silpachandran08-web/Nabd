package com.nabd.hms.patient.internal;

import com.nabd.hms.common.TenantContext;
import com.nabd.hms.patient.api.PersonLinkSubjects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** IDC-033: patients.person_ref and the demographics a link needs. Joins the caller's tenant transaction (RLS binds the tenant). */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class JdbcPersonLinkSubjects implements PersonLinkSubjects {

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;

    JdbcPersonLinkSubjects(JdbcTemplate jdbc, TenantContext tenantContext) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
    }

    @Override
    public Optional<Subject> find(UUID patientId) {
        return jdbc.query("SELECT id, name, phone, dob, person_ref FROM patients WHERE tenant_id = ? AND id = ? AND status = 'active'",
                (rs, i) -> new Subject(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, java.time.LocalDate.class), rs.getString(5)),
                tenantContext.current(), patientId).stream().findFirst();
    }

    @Override
    public Optional<UUID> findByPersonRef(String personRef) {
        return jdbc.queryForList("SELECT id FROM patients WHERE tenant_id = ? AND person_ref = ? AND status = 'active' LIMIT 1", UUID.class, tenantContext.current(), personRef)
                .stream().findFirst();
    }

    @Override
    public void setPersonRef(UUID patientId, String personRef) {
        jdbc.update("UPDATE patients SET person_ref = ? WHERE tenant_id = ? AND id = ?", personRef, tenantContext.current(), patientId);
    }

    @Override
    public String facilityName() {
        return jdbc.queryForObject("SELECT name::text FROM tenants WHERE id = ?", String.class, tenantContext.current());
    }
}
