package com.nabd.hms.reports;

import com.nabd.hms.reports.dto.MoneyResponse;
import com.nabd.hms.reports.dto.RevenueResponse;
import com.nabd.hms.reports.dto.OverviewResponse;
import com.nabd.hms.reports.dto.PackagesReportResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.reports.ReportsModels.DoctorPunctualityRow;
import static com.nabd.hms.reports.ReportsModels.LeakageRow;
import static com.nabd.hms.reports.ReportsModels.NoShowRiskRow;
import static com.nabd.hms.reports.ReportsModels.SourceCount;
import static com.nabd.hms.reports.ReportsModels.StaffCollectionRow;

@Repository
class ReportsRepository {

    private final JdbcTemplate jdbc;

    ReportsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // NB-229: scoped to a live query, not NB-228's separate read model (doesn't exist).
    // Explicit UTC instant range rather than "created_at::date = ?" — that cast resolves against
    // Postgres's SESSION timezone, not necessarily UTC, and silently drifted "today" by a day.
    BigDecimal billedOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        return nz(jdbc.queryForObject("SELECT COALESCE(SUM(total), 0) FROM invoices " +
                        "WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ?",
                BigDecimal.class, tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd)));
    }

    BigDecimal collectedOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        return nz(jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM invoice_payments " +
                        "WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ?",
                BigDecimal.class, tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd)));
    }

    // ── owner Overview (all day bounds are the clinic's day, computed by the caller) ──

    OverviewResponse.Visits visitsOn(UUID tenantId, LocalDate day) {
        return jdbc.queryForObject("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE status = 'completed') AS completed,
                       count(*) FILTER (WHERE status NOT IN ('completed', 'no_show')) AS in_flow
                FROM queue_entries WHERE tenant_id = ? AND queue_date = ?
                """, (rs, i) -> new OverviewResponse.Visits(rs.getInt("total"), rs.getInt("completed"), rs.getInt("in_flow")),
                tenantId, java.sql.Date.valueOf(day));
    }

    int checkoutPendingOn(UUID tenantId, LocalDate day) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND queue_date = ? " +
                        "AND status IN ('checkout_pending', 'billing_pending')", // same worklist as DayCloseRepository.pendingCheckouts
                Integer.class, tenantId, java.sql.Date.valueOf(day));
        return n == null ? 0 : n;
    }

    /** Same rule as DayCloseRepository.unbilled: sent to checkout, no bill yet. */
    int unbilledConsultationsOn(UUID tenantId, LocalDate day) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM queue_entries q WHERE q.tenant_id = ? AND q.queue_date = ? " +
                "AND q.status = 'checkout_pending' AND NOT EXISTS (SELECT 1 FROM invoices i WHERE i.queue_entry_id = q.id)",
                Integer.class, tenantId, java.sql.Date.valueOf(day));
        return n == null ? 0 : n;
    }

    boolean dayClosed(UUID tenantId, LocalDate day) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM day_closes WHERE tenant_id = ? AND close_date = ? AND status = 'closed')",
                Boolean.class, tenantId, java.sql.Date.valueOf(day)));
    }

    int unpaidInvoiceCountOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ? AND status IN ('unpaid', 'partial') " +
                "AND created_at >= ? AND created_at < ?", Integer.class, tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd));
        return n == null ? 0 : n;
    }

    List<OverviewResponse.PaymentSplit> paymentSplitOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        return jdbc.query("SELECT method, SUM(amount) AS amount FROM invoice_payments WHERE tenant_id = ? " +
                        "AND recorded_at >= ? AND recorded_at < ? GROUP BY method ORDER BY SUM(amount) DESC",
                (rs, i) -> new OverviewResponse.PaymentSplit(rs.getString("method"), rs.getBigDecimal("amount")),
                tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd));
    }

    int packagesSoldOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM package_instances WHERE tenant_id = ? AND created_at >= ? AND created_at < ?",
                Integer.class, tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd));
        return n == null ? 0 : n;
    }

    /** Same "sessions owed" figure as the package liability report (PackageRepository.computeLiability). */
    long sessionsOwed(UUID tenantId) {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(ii.quantity_total - ii.quantity_consumed), 0) FROM package_instances i " +
                "JOIN package_instance_items ii ON ii.instance_id = i.id WHERE i.tenant_id = ? AND i.status = 'active'", Long.class, tenantId);
        return n == null ? 0 : n;
    }

    /** A live (unrevoked, unexpired) session opened since dayStart — i.e. signed in today and not signed out.
     * Token refresh opens a new session row, so the newest one is the latest sign-in or refresh. */
    List<OverviewResponse.ActiveStaff> activeStaffSince(UUID tenantId, Instant dayStart, LocalDate day) {
        return jdbc.query("""
                SELECT s.id, s.name, r.name AS role_name, d.name AS department_name, max(se.created_at) AS signed_in_at,
                       EXISTS (SELECT 1 FROM queue_entries q WHERE q.tenant_id = s.tenant_id AND q.doctor_id = s.id
                               AND q.queue_date = ? AND q.status = 'in_consult') AS in_consult
                FROM staff s
                JOIN roles r ON r.id = s.role_id
                LEFT JOIN departments d ON d.id = s.department_id
                JOIN sessions se ON se.staff_id = s.id AND se.revoked_at IS NULL AND se.expires_at > now() AND se.created_at >= ?
                WHERE s.tenant_id = ? AND s.status = 'active'
                GROUP BY s.id, s.name, r.name, d.name
                ORDER BY max(se.created_at) DESC
                """, (rs, i) -> new OverviewResponse.ActiveStaff(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getString("role_name"), rs.getString("department_name"), rs.getTimestamp("signed_in_at").toInstant(),
                        rs.getBoolean("in_consult")),
                java.sql.Date.valueOf(day), Timestamp.from(dayStart), tenantId);
    }

    OverviewResponse.StaffSummary staffSummary(UUID tenantId) {
        return jdbc.queryForObject("""
                SELECT count(*) FILTER (WHERE status = 'active') AS active,
                       count(*) FILTER (WHERE status = 'suspended') AS suspended,
                       count(*) FILTER (WHERE status = 'invited') AS invited,
                       (SELECT count(*) FROM roles WHERE tenant_id = ?) AS roles
                FROM staff WHERE tenant_id = ?
                """, (rs, i) -> new OverviewResponse.StaffSummary(rs.getInt("active"), rs.getInt("suspended"),
                        rs.getInt("invited"), rs.getInt("roles")), tenantId, tenantId);
    }

    BigDecimal outstandingTotal(UUID tenantId) {
        return nz(jdbc.queryForObject("SELECT COALESCE(SUM(total - payer_share - paid), 0) FROM invoices " +
                "WHERE tenant_id = ? AND status IN ('unpaid', 'partial')", BigDecimal.class, tenantId));
    }

    int invoiceCountOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM invoices WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ?",
                Integer.class, tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd));
        return n == null ? 0 : n;
    }

    int paymentCountOn(UUID tenantId, Instant dayStart, Instant dayEnd) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM invoice_payments WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ?",
                Integer.class, tenantId, Timestamp.from(dayStart), Timestamp.from(dayEnd));
        return n == null ? 0 : n;
    }

    // NB-230/NB-079: single-axis source, straight off queue_entries.source. OWN-024: revenue = invoice totals.
    /** ADM-053: one row per source, and per tag for 'campaign' visits (source_tag is null for every other source). Visits = attendance. */
    List<SourceCount> sourceBreakdown(UUID tenantId, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT q.source, q.source_tag, COUNT(*) AS visit_count, COALESCE(SUM(CASE WHEN i.status <> 'void' THEN i.total END), 0) AS revenue " +
                        "FROM queue_entries q LEFT JOIN invoices i ON i.queue_entry_id = q.id " +
                        "WHERE q.tenant_id = ? AND q.queue_date BETWEEN ? AND ? GROUP BY q.source, q.source_tag ORDER BY visit_count DESC, q.source, q.source_tag",
                (rs, i) -> new SourceCount(rs.getString("source"), rs.getString("source_tag"), rs.getLong("visit_count"), rs.getBigDecimal("revenue")),
                tenantId, Date.valueOf(from), Date.valueOf(to));
    }

    /** ADM-053: bookings (appointments that are not cancelled) per campaign tag whose slot falls on a clinic day of the period. */
    java.util.Map<String, Long> campaignBookings(UUID tenantId, java.time.Instant since, java.time.Instant until) {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT source_tag, COUNT(*) AS n FROM appointments WHERE tenant_id = ? AND source_tag IS NOT NULL AND status <> 'cancelled' " +
                        "AND start_time >= ? AND start_time < ? GROUP BY source_tag",
                rs -> { out.put(rs.getString("source_tag"), rs.getLong("n")); }, tenantId, Timestamp.from(since), Timestamp.from(until));
        return out;
    }

    // OWN-024: queue_entries.source is NOT NULL DEFAULT 'walk_in' (V24), so this is 0 until a nullable/unknown tag exists.
    long untaggedVisits(UUID tenantId, LocalDate from, LocalDate to) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM queue_entries WHERE tenant_id = ? AND queue_date BETWEEN ? AND ? " +
                "AND (source IS NULL OR btrim(source) = '')", Long.class, tenantId, Date.valueOf(from), Date.valueOf(to));
        return n == null ? 0 : n;
    }

    // NB-231: scopedToStaffId null = every staff member (Owner/manager view); non-null = that
    // staff member's own row only (NB-051's exact row-scoping convention, reused here).
    // OWN-025: a row exists for any staff member with payments, discounted invoices, overrides or handled visits.
    List<StaffCollectionRow> staffCollection(UUID tenantId, LocalDate fromDay, LocalDate toDay, Instant since, Instant until,
                                             UUID scopedToStaffId) {
        Timestamp s = Timestamp.from(since), u = Timestamp.from(until);
        return jdbc.query("""
                WITH pay AS (
                  SELECT recorded_by AS sid, SUM(amount) AS collected, COUNT(*) AS pc FROM invoice_payments
                  WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ? GROUP BY recorded_by),
                disc AS (
                  SELECT created_by AS sid, COUNT(*) AS dc FROM invoices
                  WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ? AND discount > 0 GROUP BY created_by),
                ovr AS (
                  SELECT actor_id AS sid, COUNT(*) AS oc FROM audit_log
                  WHERE tenant_id = ? AND actor_type = 'staff' AND created_at >= ? AND created_at < ?
                    AND (action LIKE 'prescription.%override' OR action = 'prescription.controlled_acknowledged')
                  GROUP BY actor_id),
                hnd AS (
                  SELECT sid, COUNT(DISTINCT qid) AS hc FROM (
                    SELECT doctor_id AS sid, id AS qid FROM queue_entries
                      WHERE tenant_id = ? AND queue_date BETWEEN ? AND ? AND status = 'completed'
                    UNION ALL
                    SELECT created_by, queue_entry_id FROM invoices
                      WHERE tenant_id = ? AND created_at >= ? AND created_at < ?) x GROUP BY sid)
                SELECT st.id, st.name, COALESCE(pay.collected, 0) AS collected, COALESCE(pay.pc, 0) AS pc,
                       COALESCE(hnd.hc, 0) AS hc, COALESCE(disc.dc, 0) AS dc, COALESCE(ovr.oc, 0) AS oc
                FROM staff st LEFT JOIN pay ON pay.sid = st.id LEFT JOIN disc ON disc.sid = st.id
                LEFT JOIN ovr ON ovr.sid = st.id LEFT JOIN hnd ON hnd.sid = st.id
                WHERE st.tenant_id = ? AND (?::uuid IS NULL OR st.id = ?::uuid)
                  AND (pay.sid IS NOT NULL OR disc.sid IS NOT NULL OR ovr.sid IS NOT NULL OR hnd.sid IS NOT NULL)
                ORDER BY collected DESC, st.name
                """,
                (rs, i) -> new StaffCollectionRow(UUID.fromString(rs.getString("id")), rs.getString("name"),
                        rs.getBigDecimal("collected"), rs.getLong("pc"), rs.getLong("hc"), rs.getLong("dc"), rs.getLong("oc")),
                tenantId, s, u, tenantId, s, u, tenantId, s, u,
                tenantId, Date.valueOf(fromDay), Date.valueOf(toDay), tenantId, s, u,
                tenantId, scopedToStaffId, scopedToStaffId);
    }

    // ── Reports → Today's money, over [start, end) on the clinic's clock ──

    BigDecimal taxBilledBetween(UUID tenantId, Instant start, Instant end) {
        return nz(jdbc.queryForObject("SELECT COALESCE(SUM(tax), 0) FROM invoices WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ?",
                BigDecimal.class, tenantId, Timestamp.from(start), Timestamp.from(end)));
    }

    /** [bookings, no-shows]: non-cancelled appointments in range whose time has passed, and those never checked in. */
    int[] bookingsAndNoShows(UUID tenantId, Instant start, Instant end, Instant now) {
        return jdbc.queryForObject("""
                SELECT count(*) AS bookings,
                       count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM queue_entries q WHERE q.appointment_id = a.id)) AS no_shows
                FROM appointments a
                WHERE a.tenant_id = ? AND a.status <> 'cancelled' AND a.start_time >= ? AND a.start_time < ? AND a.start_time < ?
                """, (rs, i) -> new int[]{rs.getInt("bookings"), rs.getInt("no_shows")},
                tenantId, Timestamp.from(start), Timestamp.from(end), Timestamp.from(now));
    }

    /** Patients in today's queue who haven't reached the doctor yet. */
    int waitingNow(UUID tenantId, LocalDate today) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND queue_date = ? " +
                "AND status IN ('checked_in', 'waiting', 'billing_pending', 'vitals_pending', 'vitals_done')",
                Integer.class, tenantId, Date.valueOf(today));
        return n == null ? 0 : n;
    }

    List<MoneyResponse.Tender> tenderBetween(UUID tenantId, Instant start, Instant end) {
        return jdbc.query("SELECT method, SUM(amount) AS amount, COUNT(*) AS payment_count FROM invoice_payments WHERE tenant_id = ? " +
                        "AND recorded_at >= ? AND recorded_at < ? GROUP BY method ORDER BY SUM(amount) DESC",
                (rs, i) -> new MoneyResponse.Tender(rs.getString("method"), rs.getBigDecimal("amount"), rs.getInt("payment_count")),
                tenantId, Timestamp.from(start), Timestamp.from(end));
    }

    List<MoneyResponse.Service> topServicesBetween(UUID tenantId, Instant start, Instant end, int limit) {
        return jdbc.query("""
                SELECT li.charge_name, SUM(li.line_total) AS revenue
                FROM invoice_line_items li JOIN invoices i ON i.id = li.invoice_id
                WHERE i.tenant_id = ? AND i.status <> 'void' AND i.created_at >= ? AND i.created_at < ?
                GROUP BY li.charge_name ORDER BY SUM(li.line_total) DESC, li.charge_name LIMIT ?
                """, (rs, i) -> new MoneyResponse.Service(rs.getString("charge_name"), rs.getBigDecimal("revenue")),
                tenantId, Timestamp.from(start), Timestamp.from(end), limit);
    }

    // ── ADM-048 revenue by dimension, over [start, end) on the clinic's clock; void invoices excluded ──

    private static final String INV_MINOR = "COALESCE(i.total_minor, ROUND(i.total * 100))::bigint";
    private static final String PAYER_TYPE = "CASE WHEN i.payer_id IS NOT NULL AND i.payer_share > 0 THEN 'insurer' "
            + "WHEN EXISTS (SELECT 1 FROM package_instances pi WHERE pi.tenant_id = i.tenant_id AND pi.invoice_id = i.id) THEN 'package' ELSE 'self_pay' END";

    List<RevenueResponse.Row> revenueByDoctor(UUID tenantId, Instant start, Instant end) {
        return jdbc.query("SELECT COALESCE(i.doctor_id::text, '') AS k, COALESCE(s.name, 'Unknown') AS label, SUM(" + INV_MINOR + ") AS amt, COUNT(*) AS n "
                        + "FROM invoices i LEFT JOIN staff s ON s.id = i.doctor_id WHERE i.tenant_id = ? AND i.status <> 'void' AND i.created_at >= ? AND i.created_at < ? "
                        + "GROUP BY i.doctor_id, s.name ORDER BY amt DESC, label",
                (rs, n) -> new RevenueResponse.Row(rs.getString("k"), rs.getString("label"), rs.getLong("amt"), rs.getInt("n")),
                tenantId, Timestamp.from(start), Timestamp.from(end));
    }

    List<RevenueResponse.Row> revenueByPayerType(UUID tenantId, Instant start, Instant end) {
        return jdbc.query("SELECT " + PAYER_TYPE + " AS k, SUM(" + INV_MINOR + ") AS amt, COUNT(*) AS n "
                        + "FROM invoices i WHERE i.tenant_id = ? AND i.status <> 'void' AND i.created_at >= ? AND i.created_at < ? GROUP BY 1 ORDER BY amt DESC, k",
                (rs, n) -> new RevenueResponse.Row(rs.getString("k"), rs.getString("k"), rs.getLong("amt"), rs.getInt("n")),
                tenantId, Timestamp.from(start), Timestamp.from(end));
    }

    /** Line totals per charge name, plus one adjustments row = invoice totals - line totals, so the rows sum to the ledger. */
    List<RevenueResponse.Row> revenueByService(UUID tenantId, Instant start, Instant end) {
        List<RevenueResponse.Row> rows = new java.util.ArrayList<>(jdbc.query(
                "SELECT li.charge_name AS k, SUM(ROUND(li.line_total * 100))::bigint AS amt, COUNT(*) AS n FROM invoice_line_items li JOIN invoices i ON i.id = li.invoice_id "
                        + "WHERE i.tenant_id = ? AND i.status <> 'void' AND i.created_at >= ? AND i.created_at < ? GROUP BY li.charge_name ORDER BY amt DESC, k",
                (rs, n) -> new RevenueResponse.Row(rs.getString("k"), rs.getString("k"), rs.getLong("amt"), rs.getInt("n")),
                tenantId, Timestamp.from(start), Timestamp.from(end)));
        long ledger = revenueTotalMinor(tenantId, start, end);
        long adj = ledger - rows.stream().mapToLong(RevenueResponse.Row::amountMinor).sum();
        if (adj != 0) rows.add(new RevenueResponse.Row(RevenueResponse.ADJUSTMENTS_KEY, "Tax, discount and rounding", adj, 0));
        return rows;
    }

    long revenueTotalMinor(UUID tenantId, Instant start, Instant end) {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(" + INV_MINOR + "), 0) FROM invoices i WHERE i.tenant_id = ? AND i.status <> 'void' AND i.created_at >= ? AND i.created_at < ?",
                Long.class, tenantId, Timestamp.from(start), Timestamp.from(end));
        return n == null ? 0 : n;
    }

    Optional<String> region(UUID tenantId) {
        return jdbc.query("SELECT region_code FROM tenants WHERE id = ?", (rs, i) -> rs.getString(1), tenantId).stream().findFirst();
    }

    // NB-234: aggregate-only retention numbers — no per-patient row is ever returned from here.
    int totalActivePatients(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM patients WHERE tenant_id = ? AND status = 'active'",
                Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    int repeatPatientCount(UUID tenantId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM (SELECT patient_id FROM queue_entries " +
                        "WHERE tenant_id = ? AND status = 'completed' GROUP BY patient_id HAVING COUNT(*) > 1) x",
                Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    int completedVisitCount(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM queue_entries WHERE tenant_id = ? AND status = 'completed'",
                Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    int patientsWithAtLeastOneVisit(UUID tenantId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT patient_id) FROM queue_entries WHERE tenant_id = ? AND status = 'completed'",
                Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    /** NB-235: the rule itself lives here, in one place, so ReportsService can echo its exact
     * wording back on the response — "stated on the surface" per the ticket's acceptance bar. */
    List<NoShowRiskRow> noShowRiskToday(UUID tenantId, LocalDate today, LocalDate since, int minPriorNoShows) {
        return jdbc.query("""
                SELECT q.patient_id, p.name, cnt.no_show_count
                FROM queue_entries q
                JOIN patients p ON p.id = q.patient_id
                JOIN (
                  SELECT patient_id, COUNT(*) AS no_show_count FROM queue_entries
                  WHERE tenant_id = ? AND status = 'no_show' AND queue_date >= ?
                  GROUP BY patient_id HAVING COUNT(*) >= ?
                ) cnt ON cnt.patient_id = q.patient_id
                WHERE q.tenant_id = ? AND q.queue_date = ? AND q.status NOT IN ('completed', 'no_show')
                ORDER BY cnt.no_show_count DESC
                """,
                (rs, i) -> new NoShowRiskRow(UUID.fromString(rs.getString("patient_id")), rs.getString("name"),
                        rs.getLong("no_show_count")),
                tenantId, Date.valueOf(since), minPriorNoShows, tenantId, Date.valueOf(today));
    }

    /** NB-233: checkout's markProceduresBilled() flips billed=true for the whole visit unconditionally —
     * this finds the gap where that trust was misplaced and the charge never made it onto an invoice. */
    List<LeakageRow> billingLeakage(UUID tenantId, Instant since, BigDecimal minAmount) {
        return jdbc.query("""
                SELECT po.id, po.queue_entry_id, p.name AS patient_name, po.charge_code, po.charge_name,
                       po.base_amount, po.completed_at
                FROM procedure_orders po
                JOIN patients p ON p.id = po.patient_id
                WHERE po.tenant_id = ? AND po.status = 'completed' AND po.billed = true
                  AND po.completed_at >= ? AND po.base_amount >= ?
                  AND NOT EXISTS (
                    SELECT 1 FROM invoice_line_items ili JOIN invoices inv ON inv.id = ili.invoice_id
                    WHERE inv.tenant_id = po.tenant_id AND inv.queue_entry_id = po.queue_entry_id
                      AND ili.charge_code = po.charge_code
                  )
                ORDER BY po.completed_at DESC
                """,
                (rs, i) -> new LeakageRow(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("queue_entry_id")),
                        rs.getString("patient_name"), rs.getString("charge_code"), rs.getString("charge_name"),
                        rs.getBigDecimal("base_amount"), rs.getTimestamp("completed_at").toInstant()),
                tenantId, Timestamp.from(since), minAmount);
    }

    /** NB-236: sameDayRepeatDays counts distinct announcement-days with 2+ delays for that doctor. */
    List<DoctorPunctualityRow> doctorPunctuality(UUID tenantId, Instant since, java.time.ZoneId zone) {
        return jdbc.query("""
                SELECT doctor_id, s.name AS doctor_name, count(*) AS delay_count, avg(delay_minutes) AS avg_minutes,
                       count(DISTINCT day) FILTER (WHERE day_count > 1) AS same_day_repeat_days
                FROM (
                  SELECT dd.doctor_id, dd.delay_minutes, date_trunc('day', dd.announced_at AT TIME ZONE ?) AS day,
                         count(*) OVER (PARTITION BY dd.doctor_id, date_trunc('day', dd.announced_at AT TIME ZONE ?)) AS day_count
                  FROM doctor_delays dd WHERE dd.tenant_id = ? AND dd.announced_at >= ?
                ) x
                JOIN staff s ON s.id = x.doctor_id
                GROUP BY doctor_id, s.name
                ORDER BY delay_count DESC
                """,
                (rs, i) -> new DoctorPunctualityRow(UUID.fromString(rs.getString("doctor_id")), rs.getString("doctor_name"),
                        rs.getLong("delay_count"), rs.getDouble("avg_minutes"), rs.getLong("same_day_repeat_days")),
                zone.getId(), zone.getId(), tenantId, Timestamp.from(since));
    }

    // ── OWN-026 packages report ──

    /** Instances created per clinic day in [from, to], zero-filled; amount is the sale invoice's total. */
    List<PackagesReportResponse.SalesDay> packageSalesByDay(UUID tenantId, LocalDate from, LocalDate to, ZoneId zone) {
        return jdbc.query("""
                SELECT d::date AS day, count(pi.id) AS n, COALESCE(SUM(inv.total), 0) AS amount
                FROM generate_series(?::date, ?::date, interval '1 day') d
                LEFT JOIN package_instances pi ON pi.tenant_id = ? AND (pi.created_at AT TIME ZONE ?)::date = d::date
                LEFT JOIN invoices inv ON inv.id = pi.invoice_id
                GROUP BY d ORDER BY d
                """, (rs, i) -> new PackagesReportResponse.SalesDay(rs.getDate("day").toLocalDate(), rs.getInt("n"),
                        rs.getBigDecimal("amount")), Date.valueOf(from), Date.valueOf(to), tenantId, zone.getId());
    }

    PackagesReportResponse.Redemption packageRedemption(UUID tenantId, Instant start, Instant end) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(ii.quantity_consumed), 0) AS redeemed, COALESCE(SUM(ii.quantity_total), 0) AS sold
                FROM package_instances pi JOIN package_instance_items ii ON ii.instance_id = pi.id
                WHERE pi.tenant_id = ? AND pi.created_at >= ? AND pi.created_at < ?
                """, (rs, i) -> new PackagesReportResponse.Redemption(rs.getLong("redeemed"), rs.getLong("sold")),
                tenantId, Timestamp.from(start), Timestamp.from(end));
    }

    /** Same "expired" rule as PackageInstanceService.effectiveStatus: still 'active' but today > validity_end + grace. */
    List<PackagesReportResponse.ExpiredWithValue> expiredPackagesWithValue(UUID tenantId, LocalDate from, LocalDate to, LocalDate today) {
        return jdbc.query("""
                SELECT pi.id, p.name AS patient_name, pi.package_name, pi.validity_end,
                       ROUND(SUM((ii.quantity_total - ii.quantity_consumed) * ii.allocated_price / ii.quantity_total), 2) AS remaining
                FROM package_instances pi
                JOIN patients p ON p.id = pi.patient_id
                JOIN package_instance_items ii ON ii.instance_id = pi.id
                WHERE pi.tenant_id = ? AND pi.status = 'active' AND pi.validity_end BETWEEN ? AND ?
                  AND ?::date > pi.validity_end + pi.grace_days
                GROUP BY pi.id, p.name, pi.package_name, pi.validity_end
                HAVING SUM(ii.quantity_total - ii.quantity_consumed) > 0
                ORDER BY pi.validity_end DESC, p.name
                """, (rs, i) -> new PackagesReportResponse.ExpiredWithValue(rs.getObject("id", UUID.class),
                        rs.getString("patient_name"), rs.getString("package_name"), rs.getDate("validity_end").toLocalDate(),
                        rs.getBigDecimal("remaining")),
                tenantId, Date.valueOf(from), Date.valueOf(to), Date.valueOf(today));
    }

    private BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    // ── OPS-010 rollups. Writes only tenant_daily_metrics / doctor_daily_metrics (owned by reports); the sources are the
    // same tables and definitions as the live queries above, so a rollup row equals the live figures for its day.

    /** Recomputes one clinic day of one tenant from source and upserts it, idempotent. [start, end) is the day in the clinic zone. */
    void recomputeTenantDay(UUID tenantId, LocalDate day, Instant start, Instant end, Instant now, String currency, String eventId) {
        Timestamp s = Timestamp.from(start);
        Timestamp e = Timestamp.from(end);
        Date d = Date.valueOf(day);
        jdbc.update("""
                INSERT INTO tenant_daily_metrics (tenant_id, day, visits, completed, no_shows, billed, collected, tax, currency, by_method, packages_sold, last_event_id)
                SELECT ?, ?,
                  (SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND queue_date = ?),
                  (SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND queue_date = ? AND status = 'completed'),
                  (SELECT count(*) FROM appointments a WHERE a.tenant_id = ? AND a.status <> 'cancelled' AND a.start_time >= ? AND a.start_time < ? AND a.start_time < ?
                     AND NOT EXISTS (SELECT 1 FROM queue_entries q WHERE q.appointment_id = a.id)),
                  (SELECT COALESCE(SUM(total), 0) FROM invoices WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ?),
                  (SELECT COALESCE(SUM(amount), 0) FROM invoice_payments WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ?),
                  (SELECT COALESCE(SUM(tax), 0) FROM invoices WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ?),
                  ?,
                  (SELECT COALESCE(jsonb_object_agg(method, amt), '{}'::jsonb) FROM
                     (SELECT method, SUM(amount) AS amt FROM invoice_payments WHERE tenant_id = ? AND recorded_at >= ? AND recorded_at < ? GROUP BY method) m),
                  (SELECT count(*) FROM package_instances WHERE tenant_id = ? AND created_at >= ? AND created_at < ?),
                  ?
                ON CONFLICT (tenant_id, day) DO UPDATE SET visits = EXCLUDED.visits, completed = EXCLUDED.completed, no_shows = EXCLUDED.no_shows,
                  billed = EXCLUDED.billed, collected = EXCLUDED.collected, tax = EXCLUDED.tax, currency = EXCLUDED.currency,
                  by_method = EXCLUDED.by_method, packages_sold = EXCLUDED.packages_sold, last_event_id = EXCLUDED.last_event_id, updated_at = now()
                """, tenantId, d, tenantId, d, tenantId, d, tenantId, s, e, Timestamp.from(now), tenantId, s, e, tenantId, s, e, tenantId, s, e,
                currency, tenantId, s, e, tenantId, s, e, eventId);
        jdbc.update("""
                INSERT INTO doctor_daily_metrics (tenant_id, doctor_id, day, visits, completed, no_shows, billed, collected, last_event_id)
                SELECT ?, x.doctor_id, ?, COALESCE(q.visits, 0), COALESCE(q.completed, 0), COALESCE(n.no_shows, 0), COALESCE(b.billed, 0), COALESCE(c.collected, 0), ?
                FROM (SELECT doctor_id FROM queue_entries WHERE tenant_id = ? AND queue_date = ?
                      UNION SELECT doctor_id FROM invoices WHERE tenant_id = ? AND created_at >= ? AND created_at < ?
                      UNION SELECT i.doctor_id FROM invoice_payments p JOIN invoices i ON i.id = p.invoice_id
                            WHERE p.tenant_id = ? AND i.tenant_id = ? AND p.recorded_at >= ? AND p.recorded_at < ?
                      UNION SELECT doctor_id FROM appointments WHERE tenant_id = ? AND start_time >= ? AND start_time < ?) x
                LEFT JOIN (SELECT doctor_id, count(*) AS visits, count(*) FILTER (WHERE status = 'completed') AS completed
                           FROM queue_entries WHERE tenant_id = ? AND queue_date = ? GROUP BY doctor_id) q ON q.doctor_id = x.doctor_id
                LEFT JOIN (SELECT a.doctor_id, count(*) AS no_shows FROM appointments a
                           WHERE a.tenant_id = ? AND a.status <> 'cancelled' AND a.start_time >= ? AND a.start_time < ? AND a.start_time < ?
                             AND NOT EXISTS (SELECT 1 FROM queue_entries q2 WHERE q2.appointment_id = a.id) GROUP BY a.doctor_id) n ON n.doctor_id = x.doctor_id
                LEFT JOIN (SELECT doctor_id, SUM(total) AS billed FROM invoices WHERE tenant_id = ? AND status <> 'void' AND created_at >= ? AND created_at < ?
                           GROUP BY doctor_id) b ON b.doctor_id = x.doctor_id
                LEFT JOIN (SELECT i.doctor_id, SUM(p.amount) AS collected FROM invoice_payments p JOIN invoices i ON i.id = p.invoice_id
                           WHERE p.tenant_id = ? AND i.tenant_id = ? AND p.recorded_at >= ? AND p.recorded_at < ? GROUP BY i.doctor_id) c ON c.doctor_id = x.doctor_id
                ON CONFLICT (tenant_id, doctor_id, day) DO UPDATE SET visits = EXCLUDED.visits, completed = EXCLUDED.completed,
                  no_shows = EXCLUDED.no_shows, billed = EXCLUDED.billed, collected = EXCLUDED.collected, last_event_id = EXCLUDED.last_event_id, updated_at = now()
                """, tenantId, d, eventId, tenantId, d, tenantId, s, e, tenantId, tenantId, s, e, tenantId, s, e,
                tenantId, d, tenantId, s, e, Timestamp.from(now), tenantId, s, e, tenantId, tenantId, s, e);
    }

    /** Recorded time of a payment, for the event-to-day mapping (null if the payment is gone). */
    Optional<Instant> paymentRecordedAt(UUID tenantId, UUID paymentId) {
        return jdbc.query("SELECT recorded_at FROM invoice_payments WHERE tenant_id = ? AND id = ?",
                (rs, i) -> rs.getTimestamp(1).toInstant(), tenantId, paymentId).stream().findFirst();
    }

    /** Sums of the rollup rows for [from, to] (inclusive); a day without a row counts as zero. */
    OverviewResponse.RangeTotals rollupTotals(UUID tenantId, LocalDate from, LocalDate to) {
        var t = jdbc.queryForObject("""
                SELECT COALESCE(SUM(visits), 0) AS visits, COALESCE(SUM(completed), 0) AS completed, COALESCE(SUM(no_shows), 0) AS no_shows,
                       COALESCE(SUM(billed), 0) AS billed, COALESCE(SUM(collected), 0) AS collected, COALESCE(SUM(packages_sold), 0) AS packages,
                       max(updated_at) AS as_of
                FROM tenant_daily_metrics WHERE tenant_id = ? AND day >= ? AND day <= ?
                """, (rs, i) -> new Object[]{rs.getInt("visits"), rs.getInt("completed"), rs.getInt("no_shows"), rs.getBigDecimal("billed"),
                        rs.getBigDecimal("collected"), rs.getInt("packages"), rs.getTimestamp("as_of")},
                tenantId, Date.valueOf(from), Date.valueOf(to));
        var methods = new java.util.TreeMap<String, BigDecimal>();
        jdbc.query("""
                SELECT m.key, SUM(m.value::numeric) AS amt FROM tenant_daily_metrics t, jsonb_each_text(t.by_method) m
                WHERE t.tenant_id = ? AND t.day >= ? AND t.day <= ? GROUP BY m.key
                """, rs -> {
            methods.put(rs.getString("key"), rs.getBigDecimal("amt"));
        }, tenantId, Date.valueOf(from), Date.valueOf(to));
        return new OverviewResponse.RangeTotals(from, to, (Integer) t[0], (Integer) t[1], (Integer) t[2], (BigDecimal) t[3], (BigDecimal) t[4], methods,
                (Integer) t[5], t[6] == null ? null : ((Timestamp) t[6]).toInstant());
    }
}
