package com.nabd.hms.lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-046: sample events, manifests and recollection tasks. */
@Repository
class LabBenchRepository {

    record Event(String fromStatus, String toStatus, UUID actorId, Instant at, String note) {
    }

    record Manifest(UUID id, String fromLocation, String toLocation, Instant sentAt, Instant receivedAt) {
    }

    record Task(UUID id, UUID orderId, UUID sampleId, String accession, String reason, String note, String status, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;

    LabBenchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void addEvent(UUID tenantId, UUID sampleId, String from, String to, UUID actor, String note) {
        jdbc.update("INSERT INTO lab_sample_events (tenant_id, sample_id, from_status, to_status, actor_id, note) VALUES (?,?,?,?,?,?)",
                tenantId, sampleId, from, to, actor, note);
    }

    List<Event> events(UUID tenantId, UUID sampleId) {
        return jdbc.query("SELECT from_status, to_status, actor_id, at, note FROM lab_sample_events WHERE tenant_id = ? AND sample_id = ? ORDER BY at, id",
                (rs, i) -> new Event(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getTimestamp(4).toInstant(), rs.getString(5)),
                tenantId, sampleId);
    }

    private static final String LOCK_COLS = "SELECT id, order_id, accession, container, sample_type, collected_by, collected_at, fasting_hours, non_fasting, status, updated_at FROM lab_samples WHERE tenant_id = ? AND ";
    private static final RowMapper<LabCollectionRepository.SampleRow> SAMPLE = (rs, i) -> new LabCollectionRepository.SampleRow(rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class), rs.getString("accession"), rs.getString("container"), rs.getString("sample_type"), rs.getObject("collected_by", UUID.class),
            rs.getTimestamp("collected_at").toInstant(), rs.getObject("fasting_hours", Integer.class), rs.getBoolean("non_fasting"), rs.getString("status"),
            rs.getTimestamp("updated_at").toInstant());

    private static String marks(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }

    /** The samples with these accessions (callers cap the list at 200), each row locked so a parallel scan or reject waits and then sees the new status. */
    List<LabCollectionRepository.SampleRow> lockByAccessions(UUID tenantId, List<String> accessions) {
        List<Object> args = new java.util.ArrayList<>();
        args.add(tenantId);
        args.addAll(accessions);
        return jdbc.query(LOCK_COLS + "accession IN (" + marks(accessions.size()) + ") ORDER BY accession FOR UPDATE", SAMPLE, args.toArray());
    }

    Optional<LabCollectionRepository.SampleRow> lockById(UUID tenantId, UUID id) {
        return jdbc.query(LOCK_COLS + "id = ? FOR UPDATE", SAMPLE, tenantId, id).stream().findFirst();
    }

    void markStatus(UUID tenantId, UUID sampleId, String status) {
        jdbc.update("UPDATE lab_samples SET status = ? WHERE tenant_id = ? AND id = ?", status, tenantId, sampleId);
    }

    void markReceived(UUID tenantId, UUID sampleId, UUID staffId, Instant at) {
        jdbc.update("UPDATE lab_samples SET status = 'received', received_by = ?, received_at = ? WHERE tenant_id = ? AND id = ?",
                staffId, Timestamp.from(at), tenantId, sampleId);
    }

    void markRejected(UUID tenantId, UUID sampleId, String reason) {
        jdbc.update("UPDATE lab_samples SET status = 'rejected', rejection_reason = ? WHERE tenant_id = ? AND id = ?", reason, tenantId, sampleId);
    }

    boolean hasResults(UUID tenantId, UUID sampleId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM lab_results WHERE tenant_id = ? AND sample_id = ?)", Boolean.class, tenantId, sampleId));
    }

    /** The order items a sample covers, to put back on the worklist when it is rejected. */
    void reopenItems(UUID tenantId, UUID sampleId) {
        jdbc.update("UPDATE lab_order_items SET status = 'ordered' WHERE tenant_id = ? AND status = 'collected' "
                + "AND id IN (SELECT order_item_id FROM lab_sample_items WHERE tenant_id = ? AND sample_id = ?)", tenantId, tenantId, sampleId);
    }

    /** After a rejection or a recollection: where the order stands, from its non-cancelled items and live samples. */
    void settleOrder(UUID tenantId, UUID orderId) {
        jdbc.update("UPDATE lab_orders o SET status = CASE "
                        + "WHEN NOT EXISTS (SELECT 1 FROM lab_order_items i WHERE i.tenant_id = o.tenant_id AND i.order_id = o.id AND i.status = 'collected') THEN 'ordered' "
                        + "WHEN EXISTS (SELECT 1 FROM lab_order_items i WHERE i.tenant_id = o.tenant_id AND i.order_id = o.id AND i.status = 'ordered') THEN 'partially_collected' "
                        + "ELSE 'collected' END "
                        + "WHERE o.tenant_id = ? AND o.id = ? AND o.status IN ('ordered', 'partially_collected', 'collected')",
                tenantId, orderId);
    }

    /** Insert, or return the existing task for this sample (a repeated reject). */
    UUID insertTask(UUID tenantId, UUID sampleId, UUID orderId, String reason, String note, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO lab_recollection_tasks (tenant_id, sample_id, order_id, reason, note, created_by) VALUES (?,?,?,?,?,?) "
                + "ON CONFLICT (tenant_id, sample_id) DO UPDATE SET reason = lab_recollection_tasks.reason RETURNING id",
                UUID.class, tenantId, sampleId, orderId, reason, note, staffId);
    }

    /** A new collection closes the tasks of the order whose items it all covers. */
    int closeTasksCovered(UUID tenantId, UUID orderId, List<UUID> collectedItemIds) {
        List<Object> args = new java.util.ArrayList<>(List.of(tenantId, orderId));
        args.addAll(collectedItemIds);
        return jdbc.update("UPDATE lab_recollection_tasks t SET status = 'done', resolved_at = now() WHERE t.tenant_id = ? AND t.order_id = ? AND t.status = 'open' "
                        + "AND NOT EXISTS (SELECT 1 FROM lab_sample_items si WHERE si.tenant_id = t.tenant_id AND si.sample_id = t.sample_id "
                        + "AND si.order_item_id NOT IN (" + marks(collectedItemIds.size()) + "))", args.toArray());
    }

    List<Task> tasks(UUID tenantId, String status) {
        return jdbc.query("SELECT t.id, t.order_id, t.sample_id, s.accession, t.reason, t.note, t.status, t.created_at FROM lab_recollection_tasks t "
                        + "JOIN lab_samples s ON s.tenant_id = t.tenant_id AND s.id = t.sample_id WHERE t.tenant_id = ? AND t.status = ? ORDER BY t.created_at DESC LIMIT 200",
                (rs, i) -> new Task(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getTimestamp(8).toInstant()), tenantId, status);
    }

    UUID insertManifest(UUID tenantId, String from, String to, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO lab_transfer_manifests (tenant_id, from_location, to_location, sent_by) VALUES (?,?,?,?) RETURNING id",
                UUID.class, tenantId, from, to, staffId);
    }

    void addManifestLine(UUID tenantId, UUID manifestId, UUID sampleId) {
        jdbc.update("INSERT INTO lab_transfer_manifest_lines (tenant_id, manifest_id, sample_id) VALUES (?,?,?)", tenantId, manifestId, sampleId);
    }

    Optional<Manifest> manifest(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, from_location, to_location, sent_at, received_at FROM lab_transfer_manifests WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Manifest(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), tenantId, id).stream().findFirst();
    }

    /** accession and status of each line of the manifest. */
    List<String[]> manifestLines(UUID tenantId, UUID manifestId) {
        return jdbc.query("SELECT s.accession, s.status FROM lab_transfer_manifest_lines l JOIN lab_samples s ON s.tenant_id = l.tenant_id AND s.id = l.sample_id "
                + "WHERE l.tenant_id = ? AND l.manifest_id = ? ORDER BY s.accession", (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, tenantId, manifestId);
    }

    /** Manifests not yet fully received, newest first. */
    List<Manifest> openManifests(UUID tenantId) {
        return jdbc.query("SELECT id, from_location, to_location, sent_at, received_at FROM lab_transfer_manifests WHERE tenant_id = ? AND received_at IS NULL ORDER BY sent_at DESC LIMIT 20",
                (rs, i) -> new Manifest(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), null), tenantId);
    }

    void markManifestReceived(UUID tenantId, UUID manifestId) {
        jdbc.update("UPDATE lab_transfer_manifests SET received_at = now() WHERE tenant_id = ? AND id = ? AND received_at IS NULL", tenantId, manifestId);
    }
}
