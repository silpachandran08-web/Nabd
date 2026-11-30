package com.nabd.hms.lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** PHL-048: validation queue, release of validated results and lab_result_versions (V3920). */
@Repository
class LabValidationRepository {

    /** An entered result with what the queue and the validation checks need. */
    record Pending(UUID id, UUID sampleId, String accession, UUID orderId, UUID patientId, String priority, Instant collectedAt, UUID testId,
                   String testCode, String testName, BigDecimal value, String valueText, String unit, String flag, boolean deltaFlag,
                   boolean calculated, String comment, UUID enteredBy, UUID orderItemId, String status) {
    }

    private final JdbcTemplate jdbc;

    LabValidationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Entered results, of one sample or (sampleId null) of the whole lab: stat first, then urgent, then by collection time. */
    // shortcut: the queue is capped at 500 results with no paging, page it when a lab keeps more than that unvalidated
    List<Pending> entered(UUID tenantId, UUID sampleId) {
        return rows(tenantId, sampleId, "r.status = 'entered'",
                "CASE o.priority WHEN 'stat' THEN 0 WHEN 'urgent' THEN 1 ELSE 2 END, s.collected_at, s.id, i.display_order");
    }

    /** Results released in the last 7 days, newest first: what the amend dialog offers. */
    // shortcut: a fixed 7-day window of at most 500 results, no search; add an accession filter when labs amend older results
    List<Pending> released(UUID tenantId) {
        return rows(tenantId, null, "r.status IN ('released', 'amended') AND r.released_at > now() - interval '7 days'",
                "r.released_at DESC, s.id, i.display_order");
    }

    private List<Pending> rows(UUID tenantId, UUID sampleId, String where, String order) {
        return jdbc.query("SELECT r.id, r.sample_id, s.accession, o.id AS order_id, o.patient_id, o.priority, s.collected_at, r.test_id, t.code, t.name, "
                        + "r.value_numeric, r.value_text, r.unit, r.flag, r.delta_flag, r.calculated, r.comment, r.entered_by, r.order_item_id, r.status "
                        + "FROM lab_results r JOIN lab_samples s ON s.id = r.sample_id JOIN lab_order_items i ON i.id = r.order_item_id "
                        + "JOIN lab_orders o ON o.id = i.order_id JOIN lab_tests t ON t.id = r.test_id "
                        + "WHERE r.tenant_id = ? AND " + where + " AND (?::uuid IS NULL OR r.sample_id = ?) ORDER BY " + order + " LIMIT 500",
                (rs, n) -> new Pending(rs.getObject("id", UUID.class), rs.getObject("sample_id", UUID.class), rs.getString("accession"),
                        rs.getObject("order_id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("priority"),
                        rs.getTimestamp("collected_at") == null ? null : rs.getTimestamp("collected_at").toInstant(), rs.getObject("test_id", UUID.class),
                        rs.getString("code"), rs.getString("name"), rs.getBigDecimal("value_numeric"), rs.getString("value_text"), rs.getString("unit"),
                        rs.getString("flag"), rs.getBoolean("delta_flag"), rs.getBoolean("calculated"), rs.getString("comment"),
                        rs.getObject("entered_by", UUID.class), rs.getObject("order_item_id", UUID.class), rs.getString("status")),
                tenantId, sampleId, sampleId);
    }

    boolean singlePerson(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT single_person_validation FROM lab_settings WHERE tenant_id = ?",
                (rs, n) -> rs.getBoolean(1), tenantId).stream().findFirst().orElse(false));
    }

    /** Validates and releases an entered result, and keeps its released value as a version. */
    void release(UUID tenantId, UUID id, UUID staffId) {
        jdbc.update("UPDATE lab_results SET status = 'released', validated_by = ?, validated_at = now(), released_at = now() "
                + "WHERE tenant_id = ? AND id = ? AND status = 'entered'", staffId, tenantId, id);
        snapshot(tenantId, id, null, staffId);
    }

    /** Released order items; the order is released once none of its items is still open. */
    void releaseItems(UUID tenantId, UUID orderId, Collection<UUID> itemIds) {
        jdbc.update("UPDATE lab_order_items SET status = 'released' WHERE tenant_id = ? AND id = ANY (?) AND status IN ('resulted', 'validated')",
                tenantId, itemIds.toArray(new UUID[0]));
        jdbc.update("UPDATE lab_orders o SET status = 'released' WHERE o.tenant_id = ? AND o.id = ? AND o.status <> 'cancelled' AND NOT EXISTS "
                + "(SELECT 1 FROM lab_order_items i WHERE i.tenant_id = o.tenant_id AND i.order_id = o.id AND i.status NOT IN ('released', 'cancelled'))",
                tenantId, orderId);
    }

    /**
     * Writes the new value as released version n+1 and marks the result amended. A result released before versions were kept gets
     * its current value stored as version 1 first, so no released value is ever lost. Released versions are numbered from
     * lab_result_versions, not from lab_results.version (that one also counts corrections made before validation).
     */
    int amend(UUID tenantId, UUID id, BigDecimal value, String valueText, String flag, int rangeVersion, String reason, UUID staffId) {
        jdbc.update("INSERT INTO lab_result_versions (tenant_id, result_id, version, value_numeric, value_text, flag, changed_by, changed_at) "
                + "SELECT tenant_id, id, 1, value_numeric, value_text, flag, coalesce(validated_by, entered_by), coalesce(released_at, now()) "
                + "FROM lab_results r WHERE tenant_id = ? AND id = ? AND NOT EXISTS (SELECT 1 FROM lab_result_versions v "
                + "WHERE v.tenant_id = r.tenant_id AND v.result_id = r.id)", tenantId, id);
        jdbc.queryForObject("UPDATE lab_results SET value_numeric = ?, value_text = ?, flag = ?, range_version = ?, status = 'amended', "
                + "version = version + 1 WHERE tenant_id = ? AND id = ? AND status IN ('released', 'amended') RETURNING version", Integer.class,
                value, valueText, flag, rangeVersion, tenantId, id);
        return snapshot(tenantId, id, reason, staffId);
    }

    /** Appends the result's current value as the next released version (1 at release) and returns that version. */
    private int snapshot(UUID tenantId, UUID id, String reason, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO lab_result_versions (tenant_id, result_id, version, value_numeric, value_text, flag, reason, changed_by) "
                + "SELECT r.tenant_id, r.id, (SELECT coalesce(max(v.version), 0) + 1 FROM lab_result_versions v WHERE v.tenant_id = r.tenant_id "
                + "AND v.result_id = r.id), r.value_numeric, r.value_text, r.flag, ?, ? FROM lab_results r WHERE r.tenant_id = ? AND r.id = ? "
                + "RETURNING version", Integer.class, reason, staffId, tenantId, id);
    }
}
