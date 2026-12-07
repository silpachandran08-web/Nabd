package com.nabd.hms.staff;

import com.nabd.hms.common.RegistrationLanding;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.UUID;

/** PLG-LIVE: an NMC / State Council number lands in the staff row's existing professional_registration_no (V55). */
@Component
class StaffRegistrationLanding implements RegistrationLanding {

    private final JdbcTemplate jdbc;

    StaffRegistrationLanding(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean supports(String kind) {
        return Set.of("nmc_reg", "state_council_reg").contains(kind);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void land(String kind, UUID staffId, String slot, String number) {
        jdbc.update("UPDATE staff SET professional_registration_no = ? WHERE tenant_id = app_tenant_id() AND id = ?", number, staffId);
    }
}
