package com.nabd.hms.lab;

import com.nabd.hms.lab.api.LabTrendSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Service
class LabTrendSourceImpl implements LabTrendSource {

    private final JdbcTemplate jdbc;

    LabTrendSourceImpl(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Point> released(UUID tenantId, UUID patientId, Collection<String> loincCodes, Instant from, int limit) {
        if (loincCodes.isEmpty()) {
            return List.of();
        }
        List<Object> args = new ArrayList<>(List.of(tenantId, patientId));
        args.addAll(loincCodes);
        args.add(from == null ? Timestamp.from(Instant.EPOCH) : Timestamp.from(from));
        args.add(limit);
        List<Point> newestFirst = jdbc.query("SELECT r.released_at, r.value_numeric, r.unit FROM lab_results r JOIN lab_tests t ON t.tenant_id = r.tenant_id AND t.id = r.test_id "
                        + "WHERE r.tenant_id = ? AND r.patient_id = ? AND t.loinc IN (" + String.join(",", Collections.nCopies(loincCodes.size(), "?")) + ") "
                        + "AND r.status = 'released' AND r.released_at IS NOT NULL AND r.value_numeric IS NOT NULL AND r.released_at >= ? "
                        + "ORDER BY r.released_at DESC LIMIT ?",
                (rs, i) -> new Point(rs.getTimestamp(1).toInstant(), rs.getBigDecimal(2), rs.getString(3)), args.toArray());
        Collections.reverse(newestFirst);
        return newestFirst;
    }
}
