package com.nabd.hms.iam.internal;

import com.nabd.hms.iam.api.DemoDoctors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Component
class JdbcDemoDoctors implements DemoDoctors {

    private final JdbcTemplate jdbc;

    JdbcDemoDoctors(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<UUID> insert(UUID tenantId, UUID roleId, String specialtyLabel, int count, String emailDomain) {
        List<UUID> ids = new ArrayList<>();
        for (int n = 1; n <= count; n++) {
            UUID id = com.nabd.hms.shared.UuidV7.next();
            jdbc.update("INSERT INTO staff (id, tenant_id, role_id, email, name, status, is_clinician) VALUES (?,?,?,?,?,'active',true)",
                    id, tenantId, roleId, "demo-doctor-" + n + emailDomain, "Demo Doctor " + n + " (" + specialtyLabel + ")");
            ids.add(id);
        }
        return ids;
    }

    @Override
    public void deleteDemo(UUID tenantId, String emailDomain) {
        jdbc.update("DELETE FROM staff WHERE tenant_id = ? AND email LIKE ?", tenantId, "%" + emailDomain);
    }
}
