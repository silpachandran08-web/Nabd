package com.nabd.hms.lab;

import com.nabd.hms.common.RegistrationLanding;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** PLG-LIVE: the lab's registration (NABL or local) lands in lab_settings.accreditation_no (PHL-056). */
@Component
class LabRegistrationLanding implements RegistrationLanding {

    private final JdbcTemplate jdbc;

    LabRegistrationLanding(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean supports(String kind) {
        return "lab_reg".equals(kind);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void land(String kind, UUID staffId, String slot, String number) {
        jdbc.update("INSERT INTO lab_settings AS l (tenant_id, accreditation_no) VALUES (app_tenant_id(), ?) " +
                "ON CONFLICT (tenant_id) DO UPDATE SET accreditation_no = EXCLUDED.accreditation_no, updated_at = now()", number);
    }
}
