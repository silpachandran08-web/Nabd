package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.SyncConflictDtos.Conflict;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PHL-037: sync_conflicts, plus the reads of the invoice and shelf the detection compares against. Every statement names the tenant (RLS is the backstop). */
@Repository
class SyncConflictRepository {

    record InvoiceLine(String chargeCode, int quantity, BigDecimal unitPrice) {
    }

    record Batch(String batchNo, LocalDate expiryDate) {
    }

    /** seq is the keyset cursor */
    record Row(Conflict conflict, long seq) {
    }

    private static final String COLS = "c.id, c.seq, c.invoice_id, i.invoice_number, c.type, c.severity, c.status, c.details::text AS details, c.raised_at, c.due_at, " +
            "c.resolved_by, c.resolved_at, c.resolution, c.resolution_note";

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final JdbcTemplate jdbc;

    SyncConflictRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty when this bill already has a conflict of this type (a retried sync raises nothing twice). */
    Optional<UUID> insert(UUID t, UUID invoiceId, UUID clientId, String type, String severity, Map<String, Object> details, Instant dueAt) {
        String json;
        try {
            json = JSON.writeValueAsString(details);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return jdbc.query("INSERT INTO sync_conflicts (tenant_id, invoice_id, client_id, type, severity, details, due_at) VALUES (?,?,?,?,?,?::jsonb,?) " +
                        "ON CONFLICT (tenant_id, invoice_id, type) DO NOTHING RETURNING id", (rs, n) -> rs.getObject(1, UUID.class),
                t, invoiceId, clientId, type, severity, json, dueAt == null ? null : Timestamp.from(dueAt)).stream().findFirst();
    }

    List<Row> page(UUID t, String status, Long beforeSeq, int limit, Instant now) {
        return jdbc.query("SELECT " + COLS + " FROM sync_conflicts c JOIN invoices i ON i.id = c.invoice_id AND i.tenant_id = c.tenant_id " +
                "WHERE c.tenant_id = ? AND (?::text IS NULL OR c.status = ?) AND (?::bigint IS NULL OR c.seq < ?) ORDER BY c.seq DESC LIMIT ?",
                (rs, n) -> new Row(map(rs, now), rs.getLong("seq")), t, status, status, beforeSeq, beforeSeq, limit);
    }

    int openCount(UUID t) {
        return jdbc.queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ? AND status = 'open'", Integer.class, t);
    }

    /** Locks the row so two resolvers run one after the other. */
    Optional<Conflict> lock(UUID t, UUID id, Instant now) {
        return jdbc.query("SELECT " + COLS + " FROM sync_conflicts c JOIN invoices i ON i.id = c.invoice_id AND i.tenant_id = c.tenant_id " +
                "WHERE c.tenant_id = ? AND c.id = ? FOR UPDATE OF c", (rs, n) -> map(rs, now), t, id).stream().findFirst();
    }

    void resolve(UUID t, UUID id, UUID staffId, Instant at, String resolution, String note) {
        jdbc.update("UPDATE sync_conflicts SET status = 'resolved', resolved_by = ?, resolved_at = ?, resolution = ?, resolution_note = ? WHERE tenant_id = ? AND id = ?",
                staffId, Timestamp.from(at), resolution, note, t, id);
    }

    List<InvoiceLine> invoiceLines(UUID t, UUID invoiceId) {
        return jdbc.query("SELECT charge_code, quantity, unit_price FROM invoice_line_items WHERE tenant_id = ? AND invoice_id = ? ORDER BY charge_code, id",
                (rs, n) -> new InvoiceLine(rs.getString(1), rs.getInt(2), rs.getBigDecimal(3)), t, invoiceId);
    }

    /** Units the bill sold that the shelf could not cover (stock_discrepancies written by the sale), per charge code. */
    Map<String, Integer> shortfalls(UUID t, UUID invoiceId) {
        Map<String, Integer> out = new LinkedHashMap<>();
        jdbc.query("SELECT c.code, SUM(sd.qty)::int FROM stock_discrepancies sd JOIN dispenses d ON d.id = sd.dispense_id AND d.tenant_id = sd.tenant_id " +
                "JOIN charge_catalogue c ON c.id = sd.item_id AND c.tenant_id = sd.tenant_id WHERE d.tenant_id = ? AND d.invoice_id = ? GROUP BY c.code ORDER BY c.code",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getInt(2)), t, invoiceId);
        return out;
    }

    /** The batch when it is this item's and had expired on the day of the sale. */
    Optional<Batch> expiredBatch(UUID t, UUID batchId, String chargeCode, LocalDate saleDay) {
        return jdbc.query("SELECT b.batch_no, b.expiry_date FROM stock_batches b JOIN charge_catalogue c ON c.id = b.item_id AND c.tenant_id = b.tenant_id " +
                "WHERE b.tenant_id = ? AND b.id = ? AND c.code = ? AND b.expiry_date IS NOT NULL AND b.expiry_date < ?",
                (rs, n) -> new Batch(rs.getString(1), rs.getObject(2, LocalDate.class)), t, batchId, chargeCode, java.sql.Date.valueOf(saleDay)).stream().findFirst();
    }

    @SuppressWarnings("unchecked")
    private static Conflict map(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        Map<String, Object> details;
        try {
            details = JSON.readValue(rs.getString("details"), Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        String type = rs.getString("type");
        Instant due = rs.getTimestamp("due_at") == null ? null : rs.getTimestamp("due_at").toInstant();
        String status = rs.getString("status");
        return new Conflict(rs.getObject("id", UUID.class), rs.getObject("invoice_id", UUID.class), rs.getString("invoice_number"), type, rs.getString("severity"), status,
                SyncConflictService.suggestedAction(type), details, rs.getTimestamp("raised_at").toInstant(), due, "open".equals(status) && due != null && due.isBefore(now),
                rs.getObject("resolved_by", UUID.class), rs.getTimestamp("resolved_at") == null ? null : rs.getTimestamp("resolved_at").toInstant(),
                rs.getString("resolution"), rs.getString("resolution_note"));
    }
}
