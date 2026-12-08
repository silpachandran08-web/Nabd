package com.nabd.hms.lab;

import com.nabd.hms.lab.api.LabReleasedResults;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-015: the lab's side of {@link LabReleasedResults}. Reads its own tables; the acknowledgement goes through {@link LabCriticalService}. */
@Service
class LabReleasedResultsImpl implements LabReleasedResults {

    private final JdbcTemplate jdbc;
    private final LabCriticalService critical;

    LabReleasedResultsImpl(JdbcTemplate jdbc, LabCriticalService critical) {
        this.jdbc = jdbc;
        this.critical = critical;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Released> released(UUID tenantId, Collection<UUID> resultIds) {
        if (resultIds.isEmpty()) return List.of();
        List<Object> args = new java.util.ArrayList<>();
        args.add(tenantId);
        args.addAll(resultIds);
        return jdbc.query("SELECT r.id, r.patient_id, i.order_id, o.ordering_doctor_id, r.flag, t.name, coalesce(r.value_numeric::text, r.value_text), r.unit, r.released_at "
                        + "FROM lab_results r JOIN lab_tests t ON t.tenant_id = r.tenant_id AND t.id = r.test_id "
                        + "JOIN lab_order_items i ON i.tenant_id = r.tenant_id AND i.id = r.order_item_id "
                        + "JOIN lab_orders o ON o.tenant_id = i.tenant_id AND o.id = i.order_id "
                        + "WHERE r.tenant_id = ? AND r.status = 'released' AND r.released_at IS NOT NULL AND r.id IN (" + String.join(",", Collections.nCopies(resultIds.size(), "?")) + ")",
                (rs, n) -> new Released(rs.getObject(1, UUID.class), rs.getObject(3, UUID.class), rs.getObject(2, UUID.class), rs.getObject(4, UUID.class),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getTimestamp(9).toInstant()), args.toArray());
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<CriticalClock> criticalClock(UUID tenantId, UUID resultId) {
        return jdbc.query("SELECT id, status, created_at FROM lab_critical_alerts WHERE tenant_id = ? AND result_id = ? ORDER BY created_at DESC LIMIT 1",
                (rs, n) -> new CriticalClock(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant().plus(Duration.ofMinutes(LabCriticalService.ACK_LIMIT_MINUTES))), tenantId, resultId).stream().findFirst();
    }

    @Override
    @Transactional
    public boolean acknowledgeCritical(UUID tenantId, UUID staffId, String ip, UUID resultId, String readBack) {
        Optional<UUID> open = jdbc.queryForList("SELECT id FROM lab_critical_alerts WHERE tenant_id = ? AND result_id = ? AND status = 'open'", UUID.class, tenantId, resultId)
                .stream().findFirst();
        if (open.isEmpty()) return false;
        critical.acknowledge(staffId, ip, open.get(), new LabCriticalService.AckRequest("Read back and acknowledged in the doctor's results inbox", readBack));
        return true;
    }
}
