package com.nabd.hms.staff;

import com.nabd.hms.iam.api.StaffPractitionerRefs;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** IDC-037: {@link StaffPractitionerRefs} over the staff table. Every method needs the caller's tenant transaction. */
@Component
class StaffPractitionerRefsJdbc implements StaffPractitionerRefs {

    private final JdbcTemplate jdbc;

    StaffPractitionerRefsJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Holder> find(UUID staffId) {
        return jdbc.query("SELECT id, name, practitioner_ref FROM staff WHERE tenant_id = app_tenant_id() AND id = ?",
                (rs, i) -> new Holder(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)), staffId).stream().findFirst();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean link(UUID staffId, String ref) {
        return jdbc.update("UPDATE staff SET practitioner_ref = ? WHERE tenant_id = app_tenant_id() AND id = ?", ref, staffId) == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Holder> linked() {
        return jdbc.query("SELECT id, name, practitioner_ref FROM staff WHERE tenant_id = app_tenant_id() AND practitioner_ref IS NOT NULL ORDER BY name, id",
                (rs, i) -> new Holder(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Unlinked> unlinkedWithNumbers() {
        return jdbc.query("SELECT id, name, professional_registration_no, CASE WHEN hpr_verified_at IS NOT NULL THEN hpr_id END FROM staff "
                        + "WHERE tenant_id = app_tenant_id() AND practitioner_ref IS NULL AND (professional_registration_no IS NOT NULL OR hpr_verified_at IS NOT NULL) ORDER BY id",
                (rs, i) -> new Unlinked(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)));
    }
}
