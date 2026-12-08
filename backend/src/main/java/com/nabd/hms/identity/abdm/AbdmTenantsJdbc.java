package com.nabd.hms.identity.abdm;

import com.nabd.hms.identity.api.AbdmTenants;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** IDC-058: see {@link AbdmTenants}; the same definer function the Scan &amp; Share callback uses (IDC-018). */
@Component
class AbdmTenantsJdbc implements AbdmTenants {

    private final JdbcTemplate jdbc;

    AbdmTenantsJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<UUID> tenantForHip(String hipId) {
        if (hipId == null || hipId.isBlank() || hipId.length() > 100) return Optional.empty();
        return Optional.ofNullable(jdbc.queryForObject("SELECT abdm_tenant_for_hfr(?)", UUID.class, hipId.strip()));
    }
}
