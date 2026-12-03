package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.EstimateDtos.CheckoutItem;
import com.nabd.hms.billing.dto.EstimateDtos.Item;
import com.nabd.hms.billing.dto.EstimateDtos.Tax;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-030: SQL for estimates and their items. Every call runs inside a tenant transaction; RLS does the tenant filtering. */
@Repository
class EstimateRepository {

    record Row(UUID id, String number, int version, UUID patientId, UUID visitId, String status, String currency, long subtotalMinor,
               long taxMinor, long totalMinor, LocalDate validUntil, UUID fileId, Instant sentAt, Instant approvedAt) {
    }

    private static final String COLS = "id, number, version, patient_id, visit_id, status, currency, subtotal_minor, tax_minor, total_minor, "
            + "valid_until, file_id, sent_at, approved_at";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    EstimateRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private static Row row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("number"), rs.getInt("version"), rs.getObject("patient_id", UUID.class),
                rs.getObject("visit_id", UUID.class), rs.getString("status"), rs.getString("currency"), rs.getLong("subtotal_minor"),
                rs.getLong("tax_minor"), rs.getLong("total_minor"), rs.getObject("valid_until", LocalDate.class), rs.getObject("file_id", UUID.class),
                rs.getObject("sent_at", java.time.OffsetDateTime.class) == null ? null : rs.getObject("sent_at", java.time.OffsetDateTime.class).toInstant(),
                rs.getObject("approved_at", java.time.OffsetDateTime.class) == null ? null : rs.getObject("approved_at", java.time.OffsetDateTime.class).toInstant());
    }

    /** Serialises number allocation per clinic; EST-0001 and up, one more than the highest in use. */
    String nextNumber(UUID tenantId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('estimate-number:' || ?::text, 0))", rs -> {
        }, tenantId.toString());
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(substring(number from 5)::int), 0) FROM estimates WHERE tenant_id = ?", Integer.class, tenantId);
        return "EST-%04d".formatted((max == null ? 0 : max) + 1);
    }

    UUID insert(UUID tenantId, String number, int version, UUID patientId, UUID visitId, String currency, long subtotal, long tax, long total,
                LocalDate validUntil, UUID createdBy) {
        return jdbc.queryForObject("INSERT INTO estimates (tenant_id, number, version, patient_id, visit_id, currency, subtotal_minor, tax_minor, "
                        + "total_minor, valid_until, created_by) VALUES (?,?,?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class,
                tenantId, number, version, patientId, visitId, currency, subtotal, tax, total, validUntil, createdBy);
    }

    void insertItem(UUID tenantId, UUID estimateId, int position, String chargeCode, String description, int quantity, long net,
                    List<Tax> taxes, long tax, long total) {
        jdbc.update("INSERT INTO estimate_items (tenant_id, estimate_id, position, charge_code, description, quantity, net_minor, tax, tax_minor, "
                        + "total_minor) VALUES (?,?,?,?,?,?,?,?::jsonb,?,?)", tenantId, estimateId, position, chargeCode, description, quantity, net,
                json.writeValueAsString(taxes), tax, total);
    }

    Optional<Row> find(UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM estimates WHERE id = ?", EstimateRepository::row, id).stream().findFirst();
    }

    /** Row lock, so two approvals or two edits of the same estimate queue up. */
    Optional<Row> lock(UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM estimates WHERE id = ? FOR UPDATE", EstimateRepository::row, id).stream().findFirst();
    }

    /** The newest version of the number. */
    Optional<Row> latestByNumber(String number) {
        return jdbc.query("SELECT " + COLS + " FROM estimates WHERE number = ? ORDER BY version DESC LIMIT 1", EstimateRepository::row, number)
                .stream().findFirst();
    }

    List<Row> forPatient(UUID patientId) {
        return jdbc.query("SELECT " + COLS + " FROM estimates WHERE patient_id = ? ORDER BY created_at DESC, version DESC LIMIT 100",
                EstimateRepository::row, patientId);
    }

    List<Item> items(UUID estimateId) {
        return jdbc.query("SELECT id, position, charge_code, description, quantity, net_minor, tax::text AS tax, tax_minor, total_minor, approved, "
                        + "booking_request_id, invoice_line_id FROM estimate_items WHERE estimate_id = ? ORDER BY position",
                (rs, i) -> new Item(rs.getObject("id", UUID.class), rs.getInt("position"), rs.getString("charge_code"), rs.getString("description"),
                        rs.getInt("quantity"), rs.getLong("net_minor"), Arrays.asList(json.readValue(rs.getString("tax"), Tax[].class)),
                        rs.getLong("tax_minor"), rs.getLong("total_minor"), rs.getBoolean("approved"), rs.getObject("booking_request_id", UUID.class),
                        rs.getObject("invoice_line_id", UUID.class)), estimateId);
    }

    void markSent(UUID id, UUID fileId, UUID linkId) {
        jdbc.update("UPDATE estimates SET status = 'sent', file_id = ?, secure_link_id = ?, sent_at = now(), updated_at = now() WHERE id = ?", fileId, linkId, id);
    }

    void setStatus(UUID id, String status) {
        jdbc.update("UPDATE estimates SET status = ?, updated_at = now() WHERE id = ?", status, id);
    }

    void approveItem(UUID itemId, UUID bookingRequestId) {
        jdbc.update("UPDATE estimate_items SET approved = true, booking_request_id = ? WHERE id = ?", bookingRequestId, itemId);
    }

    void markApproved(UUID id, String status) {
        jdbc.update("UPDATE estimates SET status = ?, approved_at = now(), updated_at = now() WHERE id = ?", status, id);
    }

    /** An item is one logical charge across versions of a number (matched by charge code, shortcut: no explicit item lineage): a copy is not open when a newer
     *  version approved the same code, or when another version's copy is already invoiced. */
    private static final String ONCE_ACROSS_VERSIONS = " AND NOT EXISTS (SELECT 1 FROM estimate_items x JOIN estimates f ON f.id = x.estimate_id "
            + "WHERE f.number = e.number AND f.id <> e.id AND x.charge_code = i.charge_code AND x.approved "
            + "AND (f.version > e.version OR x.invoice_line_id IS NOT NULL)) ";

    /** Approved, not yet invoiced items of this patient's estimates (an edited estimate keeps its approved items usable). */
    List<CheckoutItem> openApprovedItems(UUID patientId) {
        return jdbc.query("SELECT i.id, e.number, i.charge_code, i.description, i.quantity, i.net_minor, e.currency FROM estimate_items i "
                        + "JOIN estimates e ON e.id = i.estimate_id WHERE e.patient_id = ? AND i.approved AND i.invoice_line_id IS NULL "
                        + "AND e.status IN ('approved','partially_approved','superseded')"
                        + ONCE_ACROSS_VERSIONS + " ORDER BY e.number, i.position",
                (rs, n) -> new CheckoutItem(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                        rs.getLong(6) / rs.getInt(5), rs.getString(7)), patientId);
    }

    /** One approved, un-invoiced item with its patient and currency, for the checkout checks. */
    Optional<CheckoutItem> openApprovedItem(UUID itemId, UUID patientId) {
        return jdbc.query("SELECT i.id, e.number, i.charge_code, i.description, i.quantity, i.net_minor, e.currency FROM estimate_items i "
                        + "JOIN estimates e ON e.id = i.estimate_id WHERE i.id = ? AND e.patient_id = ? AND i.approved AND i.invoice_line_id IS NULL "
                        + "AND e.status IN ('approved','partially_approved','superseded')"
                        + ONCE_ACROSS_VERSIONS,
                (rs, n) -> new CheckoutItem(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                        rs.getLong(6) / rs.getInt(5), rs.getString(7)), itemId, patientId).stream().findFirst();
    }

    void linkInvoiceLine(UUID itemId, UUID invoiceLineId) {
        jdbc.update("UPDATE estimate_items SET invoice_line_id = ? WHERE id = ? AND invoice_line_id IS NULL", invoiceLineId, itemId);
    }

    /** Marks the estimate converted once every approved item is on an invoice. */
    void convertIfBilled(UUID itemId) {
        jdbc.update("UPDATE estimates SET status = 'converted', updated_at = now() WHERE status IN ('approved','partially_approved') "
                + "AND id = (SELECT estimate_id FROM estimate_items WHERE id = ?) "
                + "AND NOT EXISTS (SELECT 1 FROM estimate_items x WHERE x.estimate_id = estimates.id AND x.approved AND x.invoice_line_id IS NULL)", itemId);
    }
}
