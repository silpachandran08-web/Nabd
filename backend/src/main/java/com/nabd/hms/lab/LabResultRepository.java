package com.nabd.hms.lab;

import com.nabd.hms.lab.LabResultDtos.Rules;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PHL-047: lab_results (V3830) and the result limits on lab_tests. */
@Repository
class LabResultRepository {

    /** A test as result entry needs it: the unit, the decimals, the entry limits and the formula. */
    record TestRule(UUID id, String code, String name, String loinc, String unit, Integer decimals, BigDecimal deltaAbs, BigDecimal deltaPct,
                    Integer deltaDays, BigDecimal measurableLow, BigDecimal measurableHigh, String calculation) {
    }

    record ResultRow(UUID id, UUID orderItemId, UUID sampleId, UUID testId, UUID patientId, BigDecimal value, String valueText, String unit,
                     String comment, String flag, boolean deltaFlag, int rangeVersion, boolean calculated, String status, int version) {
    }

    /** at: when the result was last released, validated or entered. */
    record HistoryRow(UUID testId, BigDecimal value, String valueText, String flag, Instant at) {
    }

    private static final String TEST_COLS = "id, code, name, loinc, unit, decimals, delta_limit_abs, delta_limit_pct, delta_window_days, "
            + "measurable_low, measurable_high, calculation";
    private static final RowMapper<TestRule> TEST = (rs, i) -> new TestRule(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"),
            rs.getString("loinc"), rs.getString("unit"), rs.getObject("decimals", Integer.class), rs.getBigDecimal("delta_limit_abs"),
            rs.getBigDecimal("delta_limit_pct"), rs.getObject("delta_window_days", Integer.class), rs.getBigDecimal("measurable_low"),
            rs.getBigDecimal("measurable_high"), rs.getString("calculation"));

    private static final String RESULT_COLS = "id, order_item_id, sample_id, test_id, patient_id, value_numeric, value_text, unit, comment, flag, "
            + "delta_flag, range_version, calculated, status, version";
    private static final RowMapper<ResultRow> RESULT = (rs, i) -> new ResultRow(rs.getObject("id", UUID.class), rs.getObject("order_item_id", UUID.class),
            rs.getObject("sample_id", UUID.class), rs.getObject("test_id", UUID.class), rs.getObject("patient_id", UUID.class),
            rs.getBigDecimal("value_numeric"), rs.getString("value_text"), rs.getString("unit"), rs.getString("comment"), rs.getString("flag"),
            rs.getBoolean("delta_flag"), rs.getInt("range_version"), rs.getBoolean("calculated"), rs.getString("status"), rs.getInt("version"));

    private static final String AT = "coalesce(released_at, validated_at, entered_at)";
    /** PHL-048: an amended result keeps its id and stays the live result of its item. */
    private static final String LIVE = "status IN ('entered', 'validated', 'released', 'amended')";

    private final JdbcTemplate jdbc;

    LabResultRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<TestRule> tests(UUID tenantId, Collection<UUID> ids) {
        return jdbc.query("SELECT " + TEST_COLS + " FROM lab_tests WHERE tenant_id = ? AND id = ANY (?)", TEST, tenantId, ids.toArray(new UUID[0]));
    }

    /** The order items a sample holds, in the order's display order. */
    List<UUID> sampleItemIds(UUID tenantId, UUID sampleId) {
        return jdbc.queryForList("SELECT si.order_item_id FROM lab_sample_items si JOIN lab_order_items i ON i.id = si.order_item_id "
                + "WHERE si.tenant_id = ? AND si.sample_id = ? ORDER BY i.display_order", UUID.class, tenantId, sampleId);
    }

    /** The live (not cancelled) result of every item of an order. */
    List<ResultRow> liveOfOrder(UUID tenantId, UUID orderId) {
        return jdbc.query("SELECT r.id, r.order_item_id, r.sample_id, r.test_id, r.patient_id, r.value_numeric, r.value_text, r.unit, r.comment, r.flag, "
                + "r.delta_flag, r.range_version, r.calculated, r.status, r.version FROM lab_results r JOIN lab_order_items i ON i.id = r.order_item_id "
                + "WHERE r.tenant_id = ? AND i.order_id = ? AND r." + LIVE, RESULT, tenantId, orderId);
    }

    Optional<ResultRow> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + RESULT_COLS + " FROM lab_results WHERE tenant_id = ? AND id = ?", RESULT, tenantId, id).stream().findFirst();
    }

    UUID insert(UUID tenantId, UUID itemId, UUID sampleId, UUID testId, UUID patientId, BigDecimal value, String valueText, String unit, String comment,
                String flag, boolean deltaFlag, int rangeVersion, boolean calculated, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO lab_results (tenant_id, order_item_id, sample_id, test_id, patient_id, value_numeric, value_text, unit, "
                + "comment, flag, delta_flag, range_version, calculated, entered_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class,
                tenantId, itemId, sampleId, testId, patientId, value, valueText, unit, comment, flag, deltaFlag, rangeVersion, calculated, staffId);
    }

    /** Rewrites an entered result: the version rises and the entry time is the time of this change. */
    void update(UUID tenantId, UUID id, BigDecimal value, String valueText, String comment, String flag, boolean deltaFlag, int rangeVersion, UUID staffId) {
        jdbc.update("UPDATE lab_results SET value_numeric = ?, value_text = ?, comment = ?, flag = ?, delta_flag = ?, range_version = ?, "
                + "version = version + 1, entered_by = ?, entered_at = now() WHERE tenant_id = ? AND id = ? AND status = 'entered'",
                value, valueText, comment, flag, deltaFlag, rangeVersion, staffId, tenantId, id);
    }

    void cancel(UUID tenantId, UUID id) {
        jdbc.update("UPDATE lab_results SET status = 'cancelled', version = version + 1 WHERE tenant_id = ? AND id = ? AND status = 'entered'", tenantId, id);
    }

    /**
     * The newest results of a patient for the given tests (up to perTest each, newest first), leaving out the given order items.
     * visibleOnly: only released and amended ones (what a doctor may see).
     */
    List<HistoryRow> history(UUID tenantId, UUID patientId, Collection<UUID> testIds, Collection<UUID> excludeItemIds, int perTest, boolean visibleOnly) {
        return jdbc.query("SELECT test_id, value_numeric, value_text, flag, at FROM (SELECT test_id, value_numeric, value_text, flag, " + AT + " AS at, "
                + "row_number() OVER (PARTITION BY test_id ORDER BY " + AT + " DESC, id DESC) AS rn FROM lab_results WHERE tenant_id = ? AND patient_id = ? "
                + "AND test_id = ANY (?) AND order_item_id <> ALL (?) AND " + (visibleOnly ? "status IN ('released', 'amended')" : LIVE) + ") x "
                + "WHERE rn <= ? ORDER BY test_id, at DESC",
                (rs, i) -> new HistoryRow(rs.getObject("test_id", UUID.class), rs.getBigDecimal("value_numeric"), rs.getString("value_text"),
                        rs.getString("flag"), rs.getTimestamp("at").toInstant()),
                tenantId, patientId, testIds.toArray(new UUID[0]), excludeItemIds.toArray(new UUID[0]), perTest);
    }

    void setItemStatus(UUID tenantId, UUID itemId, String status) {
        jdbc.update("UPDATE lab_order_items SET status = ? WHERE tenant_id = ? AND id = ? AND status IN ('ordered', 'collected', 'in_progress', 'resulted')",
                status, tenantId, itemId);
    }

    /** Moves an order that has not been validated yet; a validated, released or cancelled order keeps its status. */
    void setOrderStatus(UUID tenantId, UUID orderId, String status) {
        jdbc.update("UPDATE lab_orders SET status = ? WHERE tenant_id = ? AND id = ? AND status IN ('ordered', 'partially_collected', 'collected', "
                + "'in_progress', 'partially_resulted', 'resulted')", status, tenantId, orderId);
    }

    void saveRules(UUID tenantId, UUID testId, Rules r) {
        jdbc.update("UPDATE lab_tests SET delta_limit_abs = ?, delta_limit_pct = ?, delta_window_days = ?, measurable_low = ?, measurable_high = ?, "
                + "calculation = ? WHERE tenant_id = ? AND id = ?", r.deltaLimitAbs(), r.deltaLimitPct(), r.deltaWindowDays(), r.measurableLow(),
                r.measurableHigh(), r.calculation(), tenantId, testId);
    }
}
