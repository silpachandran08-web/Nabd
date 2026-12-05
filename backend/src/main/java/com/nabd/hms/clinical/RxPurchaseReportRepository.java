package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.RxPurchaseDtos.Aggregate;
import com.nabd.hms.clinical.dto.RxPurchaseDtos.Report;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/** CLN-027: rx_purchase_reports (one row per prescription). */
@Repository
class RxPurchaseReportRepository {

    record Rx(UUID id, UUID patientId, String status, Instant signedAt) {
    }

    private final JdbcTemplate jdbc;

    RxPurchaseReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Report report(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Report(rs.getObject("prescription_id", UUID.class), rs.getString("bought"), rs.getString("where_kind"), rs.getString("source"),
                rs.getTimestamp("recorded_at").toInstant());
    }

    Optional<Rx> findRx(UUID tenantId, UUID prescriptionId) {
        return jdbc.query("SELECT id, patient_id, status, signed_at FROM prescriptions WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Rx(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("status"),
                        rs.getTimestamp("signed_at") == null ? null : rs.getTimestamp("signed_at").toInstant()), tenantId, prescriptionId).stream().findFirst();
    }

    /** The patient's newest signed prescription, leaving out the visit that is open now (null = leave out nothing). */
    Optional<Rx> lastSignedRx(UUID tenantId, UUID patientId, UUID exceptQueueEntryId) {
        return jdbc.query("SELECT id, patient_id, status, signed_at FROM prescriptions WHERE tenant_id = ? AND patient_id = ? AND status = 'signed' "
                        + "AND (?::uuid IS NULL OR queue_entry_id <> ?::uuid) ORDER BY signed_at DESC LIMIT 1",
                (rs, i) -> new Rx(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("status"),
                        rs.getTimestamp("signed_at").toInstant()), tenantId, patientId, exceptQueueEntryId, exceptQueueEntryId).stream().findFirst();
    }

    Optional<Report> find(UUID tenantId, UUID prescriptionId) {
        return jdbc.query("SELECT prescription_id, bought, where_kind, source, recorded_at FROM rx_purchase_reports WHERE tenant_id = ? AND prescription_id = ?",
                (rs, i) -> report(rs), tenantId, prescriptionId).stream().findFirst();
    }

    Instant upsert(UUID tenantId, UUID prescriptionId, UUID patientId, String bought, String where, String source, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO rx_purchase_reports (tenant_id, prescription_id, patient_id, bought, where_kind, source, recorded_by) VALUES (?,?,?,?,?,?,?) "
                        + "ON CONFLICT (tenant_id, prescription_id) DO UPDATE SET bought = EXCLUDED.bought, where_kind = EXCLUDED.where_kind, source = EXCLUDED.source, "
                        + "recorded_by = EXCLUDED.recorded_by, recorded_at = now() RETURNING recorded_at",
                (rs, i) -> rs.getTimestamp(1).toInstant(), tenantId, prescriptionId, patientId, bought, where, source, staffId);
    }

    /** Counts only: the SQL never selects a patient, a prescription or a staff id into the result. */
    Aggregate aggregate(UUID tenantId, LocalDate from, LocalDate to) {
        Timestamp lo = Timestamp.from(from.atStartOfDay().toInstant(ZoneOffset.UTC));
        Timestamp hi = Timestamp.from(to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC));
        return jdbc.queryForObject("SELECT count(*), count(*) FILTER (WHERE bought = 'all'), count(*) FILTER (WHERE bought = 'some'), count(*) FILTER (WHERE bought = 'none'), "
                        + "count(*) FILTER (WHERE where_kind = 'this_clinic'), count(*) FILTER (WHERE where_kind = 'other_pharmacy'), "
                        + "count(*) FILTER (WHERE where_kind = 'online'), count(*) FILTER (WHERE where_kind = 'unknown') "
                        + "FROM rx_purchase_reports WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ?",
                (rs, i) -> {
                    int n = rs.getInt(1);
                    return new Aggregate(n, pct(rs.getInt(2), n), pct(rs.getInt(3), n), pct(rs.getInt(4), n), pct(rs.getInt(5), n), pct(rs.getInt(6), n),
                            pct(rs.getInt(7), n), pct(rs.getInt(8), n));
                }, tenantId, lo, hi);
    }

    private static double pct(int part, int total) {
        return total == 0 ? 0 : Math.round(part * 1000.0 / total) / 10.0;
    }
}
