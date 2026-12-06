package com.nabd.hms.platform;

import com.nabd.hms.platform.api.ComplianceFlags;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class JdbcComplianceFlags implements ComplianceFlags {

    private final JdbcTemplate jdbc;

    JdbcComplianceFlags(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean enabled(String regionCode, String flag) {
        if (regionCode == null) return false;
        return jdbc.queryForList("SELECT enabled FROM master.market_compliance_flags WHERE region_code = ? AND flag_code = ?", Boolean.class, regionCode, flag)
                .stream().anyMatch(Boolean.TRUE::equals);
    }
}
