package com.nabd.hms.platform.ops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Counts only: tenants carries no RLS (same precedent as TerritoryRepository) and outbox_stats() returns per-region counts, never payloads. */
@Repository
class OpsSummaryRepository {

    private final JdbcTemplate jdbc;

    OpsSummaryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Clinics(long tenants, long live) {
    }

    record Queue(long pending, long dead, long oldestPendingSeconds) {
    }

    Clinics clinics() {
        return jdbc.queryForObject("SELECT count(*) FILTER (WHERE status <> 'offboarded'), "
                + "count(*) FILTER (WHERE status IN ('active','trialing','overdue')) FROM tenants",
                (rs, i) -> new Clinics(rs.getLong(1), rs.getLong(2)));
    }

    Queue queue() {
        return jdbc.queryForObject("SELECT COALESCE(sum(pending), 0), COALESCE(sum(dead), 0), COALESCE(max(oldest_pending_age_seconds), 0) FROM outbox_stats()",
                (rs, i) -> new Queue(rs.getLong(1), rs.getLong(2), (long) rs.getDouble(3)));
    }
}
