package com.nabd.hms.pharmacy;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** PHL-036: offline_bill_receipts, one row per client bill id; the insert is the claim that makes a sync exactly-once. */
@Repository
class OfflineBillRepository {

    record Receipt(UUID invoiceId, String invoiceNumber, String provisionalNo) {
    }

    private final JdbcTemplate jdbc;

    OfflineBillRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Receipt> find(UUID t, UUID clientId) {
        return jdbc.query("SELECT r.invoice_id, i.invoice_number, r.provisional_no FROM offline_bill_receipts r JOIN invoices i ON i.id = r.invoice_id " +
                "WHERE r.tenant_id = ? AND r.client_id = ?", (rs, n) -> new Receipt(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)), t, clientId)
                .stream().findFirst();
    }

    /** Another bill of the same device already holds this provisional number. */
    boolean provisionalTaken(UUID t, String deviceId, String provisionalNo) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM offline_bill_receipts WHERE tenant_id = ? AND device_id = ? AND provisional_no = ?)",
                Boolean.class, t, deviceId, provisionalNo));
    }

    void insert(UUID t, UUID clientId, String deviceId, String provisionalNo, UUID invoiceId, Instant createdAt, UUID staffId) {
        jdbc.update("INSERT INTO offline_bill_receipts (tenant_id, client_id, device_id, provisional_no, invoice_id, created_offline_at, received_by) VALUES (?,?,?,?,?,?,?)",
                t, clientId, deviceId, provisionalNo, invoiceId, Timestamp.from(createdAt), staffId);
    }
}
