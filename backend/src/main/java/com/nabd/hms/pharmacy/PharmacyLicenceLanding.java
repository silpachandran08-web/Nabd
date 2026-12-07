package com.nabd.hms.pharmacy;

import com.nabd.hms.common.RegistrationLanding;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** PLG-LIVE: a drug licence number lands in pharmacy_settings.drug_licence_numbers (PHL-004) under the form key the owner names; other keys stay. */
@Component
class PharmacyLicenceLanding implements RegistrationLanding {

    private final JdbcTemplate jdbc;

    PharmacyLicenceLanding(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean supports(String kind) {
        return "drug_licence".equals(kind);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void land(String kind, UUID staffId, String slot, String number) {
        jdbc.update("INSERT INTO pharmacy_settings AS p (tenant_id, drug_licence_numbers) VALUES (app_tenant_id(), jsonb_build_object(?::text, ?::text)) " +
                "ON CONFLICT (tenant_id) DO UPDATE SET drug_licence_numbers = p.drug_licence_numbers || jsonb_build_object(?::text, ?::text), updated_at = now()",
                slot, number, slot, number);
    }
}
