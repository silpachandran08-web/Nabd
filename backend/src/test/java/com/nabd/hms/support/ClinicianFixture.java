package com.nabd.hms.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/** CLN-005: marks a seeded staff member as a registered clinician (is_clinician + a registration number when none is on
 * file) so tests written before the licence rule keep exercising what they were written for. Superuser connection:
 * staff is RLS-forced. */
public final class ClinicianFixture {

    private ClinicianFixture() {
    }

    public static ApiTestBase.SeededStaff licensed(ApiTestBase.SeededStaff s) {
        license(s.tenantId(), s.id());
        return s;
    }

    public static void license(UUID tenantId, UUID staffId) {
        // the reg no suffix has its digits mapped to letters, so a random uuid can never spell a year a test forbids (e.g. 1970)
        new JdbcTemplate(ApiTestBase.superuserDataSource()).update(
                "UPDATE staff SET is_clinician = true, professional_registration_no = coalesce(professional_registration_no, "
                        + "'TEST REG ' || translate(left(id::text, 8), '0123456789', 'ghijklmnop')) WHERE tenant_id = ? AND id = ?", tenantId, staffId);
    }
}
