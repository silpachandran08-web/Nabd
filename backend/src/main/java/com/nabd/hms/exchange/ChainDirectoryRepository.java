package com.nabd.hms.exchange;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** IDC-054: only the V5250 definer functions; they take the caller's clinic from the bound transaction and reach its own brand and region only. */
@Repository
class ChainDirectoryRepository {

    record State(boolean enabled, boolean verified, int recentAttempts) {
    }

    record Row(UUID sourceTenantId, UUID sourcePatientId, String branchLabel, String name, LocalDate dob, String sex, String phone, String mrn) {
    }

    record Pair(UUID tenantId, UUID patientId) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    ChainDirectoryRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    State state(UUID staffId) {
        return jdbc.query("SELECT enabled, verified, recent_attempts FROM exchange_chain_directory_state(?)",
                (rs, i) -> new State(rs.getBoolean(1), rs.getBoolean(2), rs.getInt(3)), staffId).stream().findFirst().orElse(new State(false, false, 0));
    }

    List<Row> read(List<Pair> pairs, UUID staffId, String ip, String requestId) {
        List<Map<String, Object>> arr = new ArrayList<>();
        for (Pair p : pairs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenantId", p.tenantId());
            m.put("patientId", p.patientId());
            arr.add(m);
        }
        return jdbc.query("""
                SELECT source_tenant_id, source_patient_id, branch_label, display_name, dob, sex, phone, mrn
                FROM exchange_chain_directory_read(?::jsonb, ?, ?::inet, ?)""",
                (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                        rs.getDate(5) == null ? null : rs.getDate(5).toLocalDate(), rs.getString(6), rs.getString(7), rs.getString(8)),
                json.writeValueAsString(arr), staffId, ip, requestId);
    }
}
