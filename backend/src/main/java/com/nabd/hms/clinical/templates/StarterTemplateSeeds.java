package com.nabd.hms.clinical.templates;

import com.nabd.hms.common.ProvisioningSeeds;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/**
 * CLN-044 (PLT-036 seam): a new clinic gets one clinic-scope starter template per specialty profile, so the template picker is
 * never empty. They carry NO clinical text (every section is empty): the clinic's doctors fill them in. Provisioning does not
 * know the plan, so all profiles are seeded; a clinic that later adds a specialty can still create its own template.
 */
@Repository
class StarterTemplateSeeds implements ProvisioningSeeds.Templates {

    private static final String TAGS = "[\"starter\"]";

    private final JdbcTemplate jdbc;

    StarterTemplateSeeds(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void seedStarters(UUID tenantId) {
        record P(String code, String name) {
        }
        List<P> profiles = jdbc.query("SELECT code, name->>'en' FROM specialty_profiles ORDER BY code", (rs, i) -> new P(rs.getString(1), rs.getString(2)));
        for (P p : profiles) {
            jdbc.update("INSERT INTO note_templates (id, tenant_id, doctor_id, scope, specialty_code, name, tags) "
                    + "SELECT gen_random_uuid(), ?, NULL, 'clinic', ?, ?, ?::jsonb "
                    + "WHERE NOT EXISTS (SELECT 1 FROM note_templates WHERE tenant_id = ? AND scope = 'clinic' AND specialty_code = ? AND tags @> ?::jsonb)",
                    tenantId, p.code(), p.name() + " starter", TAGS, tenantId, p.code(), TAGS);
        }
    }

    @Override
    public void deleteAll(UUID tenantId) {
        jdbc.update("DELETE FROM note_templates WHERE tenant_id = ?", tenantId);
    }
}
