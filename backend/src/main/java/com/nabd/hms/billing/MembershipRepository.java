package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Memberships;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** FIN-031: SQL for membership plans, enrolments, members and usage. RLS scopes every statement to the bound clinic. */
@Repository
class MembershipRepository {

    record PlanRow(UUID id, String name, String period, long priceMinor, String currency, List<Memberships.Entitlement> entitlements,
                   List<Memberships.MemberDiscount> discounts, int maxMembers, String status, String wordingReviewRef) {
    }

    record EnrolmentRow(UUID id, UUID planId, UUID holderPatientId, LocalDate periodStart, LocalDate periodEnd, String status, UUID invoiceId) {
    }

    /** An active enrolment of a patient with its plan, read under a row lock. */
    record Locked(EnrolmentRow enrolment, PlanRow plan) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    MembershipRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalArgumentException("not serializable", e);
        }
    }

    private PlanRow plan(java.sql.ResultSet rs) throws java.sql.SQLException {
        try {
            return new PlanRow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("period"), rs.getLong("price_minor"),
                    rs.getString("currency"), Arrays.asList(json.readValue(rs.getString("entitlements"), Memberships.Entitlement[].class)),
                    Arrays.asList(json.readValue(rs.getString("member_discounts"), Memberships.MemberDiscount[].class)),
                    rs.getInt("max_members"), rs.getString("status"), rs.getString("wording_review_ref"));
        } catch (java.sql.SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("membership plan JSON is unreadable", e);
        }
    }

    private static final String PLAN_COLS = "p.id, p.name, p.period, p.price_minor, p.currency, p.entitlements, p.member_discounts, p.max_members, p.status, p.wording_review_ref";

    UUID insertPlan(UUID tenantId, UUID staffId, Memberships.PlanRequest r, String currency) {
        return jdbc.queryForObject("INSERT INTO membership_plans (tenant_id, name, period, price_minor, currency, entitlements, member_discounts, max_members, created_by) " +
                        "VALUES (?,?,?,?,?,?::jsonb,?::jsonb,?,?) RETURNING id", UUID.class, tenantId, r.name().trim(), r.period(), r.priceMinor(), currency,
                write(r.entitlements() == null ? List.of() : r.entitlements()), write(r.memberDiscounts() == null ? List.of() : r.memberDiscounts()),
                r.maxMembers(), staffId);
    }

    Optional<PlanRow> findPlan(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + PLAN_COLS + " FROM membership_plans p WHERE p.tenant_id = ? AND p.id = ?", (rs, i) -> plan(rs), tenantId, id).stream().findFirst();
    }

    List<PlanRow> listPlans(UUID tenantId) {
        return jdbc.query("SELECT " + PLAN_COLS + " FROM membership_plans p WHERE p.tenant_id = ? ORDER BY p.created_at DESC, p.id", (rs, i) -> plan(rs), tenantId);
    }

    /** Only a draft or inactive plan moves to on_sale; false when the plan was already on sale. */
    boolean putOnSale(UUID tenantId, UUID id, String wordingReviewRef) {
        return jdbc.update("UPDATE membership_plans SET status = 'on_sale', wording_review_ref = ? WHERE tenant_id = ? AND id = ? AND status <> 'on_sale'",
                wordingReviewRef, tenantId, id) == 1;
    }

    UUID insertEnrolment(UUID tenantId, UUID planId, UUID holder, LocalDate start, LocalDate end) {
        return jdbc.queryForObject("INSERT INTO membership_enrolments (tenant_id, plan_id, holder_patient_id, period_start, period_end) VALUES (?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, planId, holder, start, end);
    }

    void setInvoice(UUID tenantId, UUID enrolmentId, UUID invoiceId) {
        jdbc.update("UPDATE membership_enrolments SET invoice_id = ? WHERE tenant_id = ? AND id = ?", invoiceId, tenantId, enrolmentId);
    }

    void insertMember(UUID tenantId, UUID enrolmentId, UUID patientId) {
        jdbc.update("INSERT INTO membership_members (tenant_id, enrolment_id, patient_id) VALUES (?,?,?)", tenantId, enrolmentId, patientId);
    }

    Optional<EnrolmentRow> findEnrolment(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, plan_id, holder_patient_id, period_start, period_end, status, invoice_id FROM membership_enrolments WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new EnrolmentRow(rs.getObject("id", UUID.class), rs.getObject("plan_id", UUID.class), rs.getObject("holder_patient_id", UUID.class),
                        rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class), rs.getString("status"),
                        rs.getObject("invoice_id", UUID.class)), tenantId, id).stream().findFirst();
    }

    List<UUID> memberIds(UUID tenantId, UUID enrolmentId) {
        return jdbc.query("SELECT patient_id FROM membership_members WHERE tenant_id = ? AND enrolment_id = ? ORDER BY added_at, patient_id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, enrolmentId);
    }

    /** Units used per entitlement code and member (voided ones excluded). */
    Map<String, Map<UUID, Integer>> usage(UUID tenantId, UUID enrolmentId) {
        Map<String, Map<UUID, Integer>> out = new LinkedHashMap<>();
        jdbc.query("SELECT entitlement_code, patient_id, count(*) AS n FROM membership_usage WHERE tenant_id = ? AND enrolment_id = ? AND voided_at IS NULL " +
                        "GROUP BY entitlement_code, patient_id ORDER BY entitlement_code, patient_id", rs -> {
            out.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>()).put(rs.getObject(2, UUID.class), rs.getInt(3));
        }, tenantId, enrolmentId);
        return out;
    }

    /** The patient's enrolments valid on the day, locked: concurrent checkouts of the same family queue behind this lock, so the counts below stay true until commit. */
    List<Locked> lockActiveFor(UUID tenantId, UUID patientId, LocalDate today) {
        List<UUID> ids = jdbc.queryForList("SELECT e.id FROM membership_enrolments e JOIN membership_members m ON m.tenant_id = e.tenant_id AND m.enrolment_id = e.id " +
                "WHERE e.tenant_id = ? AND m.patient_id = ? AND e.status = 'active' AND ? BETWEEN e.period_start AND e.period_end ORDER BY e.id FOR UPDATE OF e",
                UUID.class, tenantId, patientId, today);
        return ids.stream().map(id -> findEnrolment(tenantId, id).flatMap(e -> findPlan(tenantId, e.planId()).map(p -> new Locked(e, p))).orElseThrow()).toList();
    }

    int used(UUID tenantId, UUID enrolmentId, String code) {
        return jdbc.queryForObject("SELECT count(*) FROM membership_usage WHERE tenant_id = ? AND enrolment_id = ? AND entitlement_code = ? AND voided_at IS NULL",
                Integer.class, tenantId, enrolmentId, code);
    }

    void insertUsage(UUID tenantId, UUID enrolmentId, UUID patientId, String code, UUID invoiceId, UUID lineId) {
        jdbc.update("INSERT INTO membership_usage (tenant_id, enrolment_id, patient_id, entitlement_code, invoice_id, invoice_line_id) VALUES (?,?,?,?,?,?)",
                tenantId, enrolmentId, patientId, code, invoiceId, lineId);
    }

    int voidUsage(UUID tenantId, UUID invoiceId) {
        return jdbc.update("UPDATE membership_usage SET voided_at = now() WHERE tenant_id = ? AND invoice_id = ? AND voided_at IS NULL", tenantId, invoiceId);
    }

    Optional<UUID> lineId(UUID tenantId, UUID invoiceId, String chargeCode) {
        return jdbc.query("SELECT id FROM invoice_line_items WHERE tenant_id = ? AND invoice_id = ? AND charge_code = ? ORDER BY display_order DESC LIMIT 1",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, invoiceId, chargeCode).stream().findFirst();
    }
}
