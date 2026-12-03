package com.nabd.hms.clinical.dental;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** CLN-051: dental_plans, dental_plan_stages. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class DentalPlanRepository {

    record PlanRow(UUID id, UUID patientId, String kind, String status, UUID estimateId, UUID packageInstanceId) {
    }

    record StageRow(UUID id, UUID planId, int seq, String name, List<Integer> teeth, LocalDate plannedOn, LocalDate actualOn, String status,
                    String labPartner, String labStatus, LocalDate dueBackOn, String wireChange, UUID itemId, boolean redeemed) {
    }

    record LabRow(UUID planId, UUID stageId, UUID patientId, String stageName, List<Integer> teeth, String labPartner, String labStatus,
                  LocalDate dueBackOn) {
    }

    private static final String STAGE_COLS = "id, plan_id, seq, name, teeth, planned_on, actual_on, status, lab_partner, lab_status, "
            + "due_back_on, wire_change, package_instance_item_id, redeemed";

    private static final RowMapper<PlanRow> PLAN = (rs, i) -> new PlanRow(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class),
            rs.getString("kind"), rs.getString("status"), rs.getObject("estimate_id", UUID.class), rs.getObject("package_instance_id", UUID.class));

    private static final RowMapper<StageRow> STAGE = (rs, i) -> new StageRow(rs.getObject("id", UUID.class), rs.getObject("plan_id", UUID.class),
            rs.getInt("seq"), rs.getString("name"), teeth(rs.getArray("teeth")), date(rs.getDate("planned_on")), date(rs.getDate("actual_on")),
            rs.getString("status"), rs.getString("lab_partner"), rs.getString("lab_status"), date(rs.getDate("due_back_on")),
            rs.getString("wire_change"), rs.getObject("package_instance_item_id", UUID.class), rs.getBoolean("redeemed"));

    private final JdbcTemplate jdbc;

    DentalPlanRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty when the estimate already has a plan (the unique index): the caller returns that one. */
    Optional<UUID> insertPlan(UUID tenantId, UUID patientId, String kind, UUID estimateId, UUID packageInstanceId, UUID by) {
        return jdbc.query("INSERT INTO dental_plans (tenant_id, patient_id, kind, estimate_id, package_instance_id, created_by) "
                        + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, kind, estimateId, packageInstanceId, by).stream().findFirst();
    }

    /** Only this patient's plan: another patient's estimate must not hand back (or reveal) that plan. */
    Optional<UUID> planIdByEstimate(UUID tenantId, UUID patientId, UUID estimateId) {
        return jdbc.query("SELECT id FROM dental_plans WHERE tenant_id = ? AND patient_id = ? AND estimate_id = ?", (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, estimateId)
                .stream().findFirst();
    }

    void setPackage(UUID tenantId, UUID planId, UUID instanceId) {
        jdbc.update("UPDATE dental_plans SET package_instance_id = ? WHERE tenant_id = ? AND id = ?", instanceId, tenantId, planId);
    }

    void setPlanStatus(UUID tenantId, UUID planId, String status) {
        jdbc.update("UPDATE dental_plans SET status = ? WHERE tenant_id = ? AND id = ?", status, tenantId, planId);
    }

    void insertStage(UUID tenantId, UUID planId, int seq, String name, List<Integer> teeth, LocalDate plannedOn, String labPartner, UUID itemId) {
        jdbc.update("INSERT INTO dental_plan_stages (tenant_id, plan_id, seq, name, teeth, planned_on, lab_partner, package_instance_item_id) "
                + "VALUES (?, ?, ?, ?, ?::int[], ?, ?, ?)", tenantId, planId, seq, name, pgArray(teeth), plannedOn == null ? null : Date.valueOf(plannedOn),
                labPartner, itemId);
    }

    Optional<PlanRow> plan(UUID tenantId, UUID planId) {
        return jdbc.query("SELECT id, patient_id, kind, status, estimate_id, package_instance_id FROM dental_plans WHERE tenant_id = ? AND id = ?",
                PLAN, tenantId, planId).stream().findFirst();
    }

    /** patientId null = the whole clinic (the caller filters it by read scope); status null = any. Newest first. */
    List<PlanRow> plans(UUID tenantId, UUID patientId, String status) {
        return jdbc.query("SELECT id, patient_id, kind, status, estimate_id, package_instance_id FROM dental_plans WHERE tenant_id = ?"
                        + (patientId != null ? " AND patient_id = ?" : "") + (status != null ? " AND status = ?" : "") + " ORDER BY created_at DESC, id",
                PLAN, java.util.stream.Stream.of(tenantId, patientId, status).filter(java.util.Objects::nonNull).toArray());
    }

    List<StageRow> stages(UUID tenantId, List<UUID> planIds) {
        if (planIds.isEmpty()) return List.of();
        return jdbc.query("SELECT " + STAGE_COLS + " FROM dental_plan_stages WHERE tenant_id = ? AND plan_id = ANY(?::uuid[]) ORDER BY plan_id, seq",
                STAGE, tenantId, pgArray(planIds));
    }

    /** Locks the stage row so two PATCHes on one stage run one after the other (a stage is redeemed once). */
    Optional<StageRow> lockStage(UUID tenantId, UUID planId, UUID stageId) {
        return jdbc.query("SELECT " + STAGE_COLS + " FROM dental_plan_stages WHERE tenant_id = ? AND plan_id = ? AND id = ? FOR UPDATE",
                STAGE, tenantId, planId, stageId).stream().findFirst();
    }

    int openBefore(UUID tenantId, UUID planId, int seq) {
        return jdbc.queryForObject("SELECT count(*) FROM dental_plan_stages WHERE tenant_id = ? AND plan_id = ? AND seq < ? "
                + "AND status NOT IN ('done', 'skipped')", Integer.class, tenantId, planId, seq);
    }

    int openCount(UUID tenantId, UUID planId) {
        return jdbc.queryForObject("SELECT count(*) FROM dental_plan_stages WHERE tenant_id = ? AND plan_id = ? AND status NOT IN ('done', 'skipped')",
                Integer.class, tenantId, planId);
    }

    void updateStage(UUID tenantId, StageRow s) {
        jdbc.update("UPDATE dental_plan_stages SET status = ?, actual_on = ?, lab_status = ?, due_back_on = ?, wire_change = ?, redeemed = ? "
                        + "WHERE tenant_id = ? AND id = ?", s.status(), s.actualOn() == null ? null : Date.valueOf(s.actualOn()), s.labStatus(),
                s.dueBackOn() == null ? null : Date.valueOf(s.dueBackOn()), s.wireChange(), s.redeemed(), tenantId, s.id());
    }

    /** Lab work not yet received, of active plans. due = due back today or later; overdue = before today; null = both. Soonest first. */
    List<LabRow> labWork(UUID tenantId, LocalDate today, String which) {
        String when = "due".equals(which) ? " AND s.due_back_on >= ?" : "overdue".equals(which) ? " AND s.due_back_on < ?" : " AND ?::date IS NOT NULL";
        return jdbc.query("SELECT s.plan_id, s.id, p.patient_id, s.name, s.teeth, s.lab_partner, s.lab_status, s.due_back_on "
                        + "FROM dental_plan_stages s JOIN dental_plans p ON p.tenant_id = s.tenant_id AND p.id = s.plan_id "
                        + "WHERE s.tenant_id = ? AND p.status = 'active' AND s.lab_status IN ('sent', 'due_back', 'remake') AND s.due_back_on IS NOT NULL" + when
                        + " ORDER BY s.due_back_on, s.id",
                (rs, i) -> new LabRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4),
                        teeth(rs.getArray(5)), rs.getString(6), rs.getString(7), date(rs.getDate(8))), tenantId, Date.valueOf(today));
    }

    private static LocalDate date(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static List<Integer> teeth(Array a) throws SQLException {
        return a == null ? List.of() : Arrays.stream((Integer[]) a.getArray()).toList();
    }

    private static String pgArray(List<?> xs) {
        return xs.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }
}
