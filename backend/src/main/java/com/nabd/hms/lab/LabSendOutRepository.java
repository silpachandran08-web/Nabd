package com.nabd.hms.lab;

import com.nabd.hms.lab.LabSendOutDtos.Line;
import com.nabd.hms.lab.LabSendOutDtos.Partner;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** PHL-055: lab_partner_labs, lab_send_outs, lab_send_out_lines. Every call names the tenant (RLS is the second lock). */
@Repository
class LabSendOutRepository {

    record Head(UUID id, UUID partnerLabId, String partnerName, String status, Instant dispatchedAt, Instant dueAt, Instant completedAt) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;

    LabSendOutRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Partner partner(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Map<String, BigDecimal> costs;
        try {
            costs = JSON.readValue(rs.getString("cost_list"), new TypeReference<Map<String, BigDecimal>>() { });
        } catch (Exception e) {
            costs = Map.of();
        }
        return new Partner(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("accreditation"), rs.getString("contact"),
                rs.getString("linked_tenant_ref"), rs.getInt("tat_minutes"), costs);
    }

    private static final String PARTNER_COLS = "id, name, accreditation, contact, linked_tenant_ref, tat_minutes, cost_list::text AS cost_list";

    /** @throws DuplicateKeyException the clinic already has a partner of this name */
    Partner insertPartner(UUID tenantId, LabSendOutDtos.PartnerRequest r) {
        String costs;
        try {
            costs = JSON.writeValueAsString(r.costList() == null ? Map.of() : r.costList());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return jdbc.queryForObject("INSERT INTO lab_partner_labs (tenant_id, name, accreditation, contact, linked_tenant_ref, tat_minutes, cost_list) "
                        + "VALUES (?,?,?,?,?,?,?::jsonb) RETURNING " + PARTNER_COLS, LabSendOutRepository::partner, tenantId, r.name().trim(),
                r.accreditation(), r.contact(), r.linkedTenantRef(), r.tatMinutes(), costs);
    }

    List<Partner> partners(UUID tenantId) {
        return jdbc.query("SELECT " + PARTNER_COLS + " FROM lab_partner_labs WHERE tenant_id = ? AND active ORDER BY name", LabSendOutRepository::partner, tenantId);
    }

    Optional<Partner> partner(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + PARTNER_COLS + " FROM lab_partner_labs WHERE tenant_id = ? AND id = ? AND active", LabSendOutRepository::partner, tenantId, id)
                .stream().findFirst();
    }

    UUID insertSendOut(UUID tenantId, UUID partnerId, UUID staffId, Instant dispatchedAt, Instant dueAt) {
        return jdbc.queryForObject("INSERT INTO lab_send_outs (tenant_id, partner_lab_id, dispatched_at, dispatched_by, due_at) VALUES (?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, partnerId, Timestamp.from(dispatchedAt), staffId, Timestamp.from(dueAt));
    }

    /** @throws DuplicateKeyException the test is already on a send-out */
    void insertLine(UUID tenantId, UUID sendOutId, UUID sampleId, UUID itemId, BigDecimal cost) {
        jdbc.update("INSERT INTO lab_send_out_lines (tenant_id, send_out_id, sample_id, order_item_id, cost) VALUES (?,?,?,?,?)", tenantId, sendOutId, sampleId, itemId, cost);
    }

    /** The order items of the samples with their test code, for dispatch (status 'ordered' items are not collected, so only collected ones). */
    List<Object[]> itemsOfSamples(UUID tenantId, List<UUID> sampleIds) {
        String marks = String.join(",", java.util.Collections.nCopies(sampleIds.size(), "?"));
        List<Object> args = new java.util.ArrayList<>();
        args.add(tenantId);
        args.addAll(sampleIds);
        return jdbc.query("SELECT si.sample_id, si.order_item_id, t.code FROM lab_sample_items si JOIN lab_order_items i ON i.tenant_id = si.tenant_id AND i.id = si.order_item_id "
                + "JOIN lab_tests t ON t.tenant_id = i.tenant_id AND t.id = i.test_id WHERE si.tenant_id = ? AND si.sample_id IN (" + marks + ") ORDER BY t.code",
                (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)}, args.toArray());
    }

    Optional<Head> lockHead(UUID tenantId, UUID id) {
        return jdbc.query(HEAD + "WHERE s.tenant_id = ? AND s.id = ? FOR UPDATE OF s", HEAD_ROW, tenantId, id).stream().findFirst();
    }

    /** Send-outs newest first; only the open ones when openOnly. */
    List<Head> heads(UUID tenantId, boolean openOnly) {
        return jdbc.query(HEAD + "WHERE s.tenant_id = ? " + (openOnly ? "AND s.status <> 'completed' " : "") + "ORDER BY s.dispatched_at DESC LIMIT 100", HEAD_ROW, tenantId);
    }

    /** Open send-outs past their due time, oldest due first; the filter is in SQL so the limit cannot hide the oldest. */
    List<Head> overdueHeads(UUID tenantId, java.time.Instant now) {
        return jdbc.query(HEAD + "WHERE s.tenant_id = ? AND s.status <> 'completed' AND s.due_at < ? ORDER BY s.due_at ASC LIMIT 100", HEAD_ROW, tenantId, java.sql.Timestamp.from(now));
    }

    Optional<Head> head(UUID tenantId, UUID id) {
        return jdbc.query(HEAD + "WHERE s.tenant_id = ? AND s.id = ?", HEAD_ROW, tenantId, id).stream().findFirst();
    }

    private static final String HEAD = "SELECT s.id, s.partner_lab_id, p.name, s.status, s.dispatched_at, s.due_at, s.completed_at FROM lab_send_outs s "
            + "JOIN lab_partner_labs p ON p.tenant_id = s.tenant_id AND p.id = s.partner_lab_id ";
    private static final org.springframework.jdbc.core.RowMapper<Head> HEAD_ROW = (rs, i) -> new Head(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
            rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getTimestamp(6).toInstant(), rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant());

    List<Line> lines(UUID tenantId, UUID sendOutId) {
        return jdbc.query("SELECT l.order_item_id, l.sample_id, s.accession, t.code, l.partner_ref, l.cost, l.status, l.result_document_id FROM lab_send_out_lines l "
                + "JOIN lab_samples s ON s.tenant_id = l.tenant_id AND s.id = l.sample_id JOIN lab_order_items i ON i.tenant_id = l.tenant_id AND i.id = l.order_item_id "
                + "JOIN lab_tests t ON t.tenant_id = i.tenant_id AND t.id = i.test_id WHERE l.tenant_id = ? AND l.send_out_id = ? ORDER BY s.accession, t.code",
                (rs, n) -> new Line(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getString(5), rs.getBigDecimal(6),
                        rs.getString(7), rs.getObject(8, UUID.class)), tenantId, sendOutId);
    }

    void markResulted(UUID tenantId, UUID sendOutId, UUID itemId, UUID documentId, Instant at) {
        jdbc.update("UPDATE lab_send_out_lines SET status = 'resulted', resulted_at = COALESCE(resulted_at, ?), result_document_id = COALESCE(?, result_document_id) "
                + "WHERE tenant_id = ? AND send_out_id = ? AND order_item_id = ?", Timestamp.from(at), documentId, tenantId, sendOutId, itemId);
    }

    int unresulted(UUID tenantId, UUID sendOutId) {
        return jdbc.queryForObject("SELECT count(*) FROM lab_send_out_lines WHERE tenant_id = ? AND send_out_id = ? AND status <> 'resulted'", Integer.class, tenantId, sendOutId);
    }

    void setStatus(UUID tenantId, UUID sendOutId, String status, Instant completedAt) {
        jdbc.update("UPDATE lab_send_outs SET status = ?, completed_at = ? WHERE tenant_id = ? AND id = ?", status, completedAt == null ? null : Timestamp.from(completedAt), tenantId, sendOutId);
    }
}
