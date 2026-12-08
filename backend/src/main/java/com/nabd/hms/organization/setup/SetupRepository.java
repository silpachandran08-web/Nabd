package com.nabd.hms.organization.setup;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.organization.setup.dto.ChargeHeadWriteRequest;
import com.nabd.hms.organization.setup.dto.ClinicHolidayWriteRequest;
import com.nabd.hms.organization.setup.dto.ClinicProfileWriteRequest;
import com.nabd.hms.organization.setup.dto.ConsentContactWriteRequest;
import com.nabd.hms.organization.setup.dto.LicenceWriteRequest;
import com.nabd.hms.organization.setup.dto.StaffShiftWriteRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.organization.setup.SetupModels.AttendanceRow;
import static com.nabd.hms.organization.setup.SetupModels.ChargeHeadRow;
import static com.nabd.hms.organization.setup.SetupModels.ConsentContactRow;
import static com.nabd.hms.organization.setup.SetupModels.ExportJobRow;
import static com.nabd.hms.organization.setup.SetupModels.HolidayRow;
import static com.nabd.hms.organization.setup.SetupModels.ImportJobRow;
import static com.nabd.hms.organization.setup.SetupModels.LicenceRow;
import static com.nabd.hms.organization.setup.SetupModels.PolicyRow;
import static com.nabd.hms.organization.setup.SetupModels.SetupProgressRow;
import static com.nabd.hms.organization.setup.SetupModels.StaffShiftRow;
import static com.nabd.hms.organization.setup.SetupModels.StaffSummaryRow;
import static com.nabd.hms.organization.setup.SetupModels.TenantProfileRow;

@Repository
class SetupRepository {

    private final JdbcTemplate jdbc;

    private final ClinicClock clock;

    private final com.nabd.hms.common.TenantSettingsPort tenantSettings; // PLT-036: tenants is written by platform only

    private final com.nabd.hms.organization.api.ChargeHeadWriter chargeHeads; // PLT-036: charge_catalogue is written by billing only

    SetupRepository(JdbcTemplate jdbc, ClinicClock clock, com.nabd.hms.common.TenantSettingsPort tenantSettings,
                    com.nabd.hms.organization.api.ChargeHeadWriter chargeHeads) {
        this.chargeHeads = chargeHeads;
        this.tenantSettings = tenantSettings;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    // ── Wizard progress ──

    List<SetupProgressRow> listProgress(UUID tenantId) {
        ensureProgressSeeded(tenantId);
        return jdbc.query(
                "SELECT id, step, status, skipped_at, done_at, draft::text AS draft, version, updated_at FROM clinic_setup_progress " +
                        "WHERE tenant_id = ? ORDER BY array_position(?::text[], step)",
                progressMapper(), tenantId, SetupSteps.ALL.toArray(new String[0]));
    }

    void updateProgress(UUID tenantId, String step, String status) {
        ensureProgressSeeded(tenantId);
        jdbc.update("""
                UPDATE clinic_setup_progress
                SET status = ?,
                    skipped_at = CASE WHEN ? = 'skipped' THEN now() ELSE NULL END,
                    done_at = CASE WHEN ? = 'done' THEN now() ELSE NULL END,
                    updated_at = now()
                WHERE tenant_id = ? AND step = ?
                """,
                status, status, status, tenantId, step);
    }

    /** ADM-007: compare-and-set on the version; the new version, or empty when someone saved first. */
    java.util.OptionalInt saveDraft(UUID tenantId, String step, String draftJson, int expectedVersion) {
        ensureProgressSeeded(tenantId);
        List<Integer> v = jdbc.queryForList("UPDATE clinic_setup_progress SET draft = ?::jsonb, version = version + 1, updated_at = now() " +
                "WHERE tenant_id = ? AND step = ? AND version = ? RETURNING version", Integer.class, draftJson, tenantId, step, expectedVersion);
        return v.isEmpty() ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(v.get(0));
    }

    boolean hasDpaAcceptance() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM dpa_acceptances)", Boolean.class));
    }

    /** Per-step upsert (not a single "seed if empty" guard) so a step added after a tenant already
     * had its checklist seeded — e.g. "departments" — still appears for it, without a one-off
     * migration-time backfill. UNIQUE(tenant_id, step) makes this a no-op for steps already there. */
    private boolean ensureProgressSeeded(UUID tenantId) {
        boolean first = false;
        for (String step : SetupSteps.ALL) {
            int n = jdbc.update("INSERT INTO clinic_setup_progress (tenant_id, step, status) VALUES (?, ?, 'pending') " +
                    "ON CONFLICT (tenant_id, step) DO NOTHING", tenantId, step);
            first |= n == 1 && step.equals(SetupSteps.ALL.get(0));
        }
        return first;
    }

    /** ADM-005: seeds the checklist; true only the first time (the first step's row was new), i.e. the clinic just reached it. */
    boolean seedProgress(UUID tenantId) {
        return ensureProgressSeeded(tenantId);
    }

    // ── Clinic profile ──

    Optional<TenantProfileRow> findProfile(UUID tenantId) {
        return jdbc.query(
                "SELECT id, name, region_code AS region, timezone, tax_id, tax_id_type, whatsapp_number, specialties, status, setup_completed_at " +
                        "FROM tenants WHERE id = ?", profileMapper(), tenantId).stream().findFirst();
    }

    void updateProfile(UUID tenantId, ClinicProfileWriteRequest req) {
        tenantSettings.updateProfile(tenantId, req.name(), req.timezone(), req.taxId(), req.taxIdType(), req.whatsappNumber(),
                req.specialties() == null ? new String[0] : req.specialties().toArray(new String[0]));
    }

    void markSetupCompleted(UUID tenantId) {
        tenantSettings.markSetupCompleted(tenantId);
    }

    // ── Charge catalogue ──

    List<ChargeHeadRow> listCharges(UUID tenantId) {
        return jdbc.query(
                "SELECT id, code, name, category, base_amount, follow_up_amount, emergency_amount, tax_code, " +
                        "tax_rate_percent, doctor_override, active, effective_from, effective_to, display_order " +
                        "FROM charge_catalogue WHERE tenant_id = ? ORDER BY display_order, name",
                chargeMapper(), tenantId);
    }

    Optional<ChargeHeadRow> findCharge(UUID tenantId, UUID id) {
        return jdbc.query(
                "SELECT id, code, name, category, base_amount, follow_up_amount, emergency_amount, tax_code, " +
                        "tax_rate_percent, doctor_override, active, effective_from, effective_to, display_order " +
                        "FROM charge_catalogue WHERE tenant_id = ? AND id = ?",
                chargeMapper(), tenantId, id).stream().findFirst();
    }

    /** PHL-041: several heads by id (the lab catalogue shows each test's price from here). */
    List<ChargeHeadRow> findCharges(UUID tenantId, java.util.Collection<UUID> ids) {
        return jdbc.query(
                "SELECT id, code, name, category, base_amount, follow_up_amount, emergency_amount, tax_code, " +
                        "tax_rate_percent, doctor_override, active, effective_from, effective_to, display_order " +
                        "FROM charge_catalogue WHERE tenant_id = ? AND id = ANY (?)",
                chargeMapper(), tenantId, ids.toArray(new UUID[0]));
    }

    /** CLN-058: the active head with this code (a doctor's teleconsult fee is a charge code). */
    Optional<ChargeHeadRow> findActiveChargeByCode(UUID tenantId, String code) {
        return jdbc.query(
                "SELECT id, code, name, category, base_amount, follow_up_amount, emergency_amount, tax_code, " +
                        "tax_rate_percent, doctor_override, active, effective_from, effective_to, display_order " +
                        "FROM charge_catalogue WHERE tenant_id = ? AND code = ? AND active",
                chargeMapper(), tenantId, code).stream().findFirst();
    }

    /** PHL-041: those of the given codes the price master already has. */
    java.util.Set<String> chargeCodesIn(UUID tenantId, java.util.Collection<String> codes) {
        return new java.util.HashSet<>(jdbc.queryForList("SELECT code FROM charge_catalogue WHERE tenant_id = ? AND code = ANY (?)",
                String.class, tenantId, codes.toArray(new String[0])));
    }

    UUID insertCharge(UUID tenantId, ChargeHeadWriteRequest req) {
        return insertCharge(tenantId, req, null, null);
    }

    /** FIN-017: a head from a starter list also carries its tax class and SAC/HSN (FIN-009 columns). */
    UUID insertCharge(UUID tenantId, ChargeHeadWriteRequest req, String taxCategory, String sacHsn) {
        return chargeHeads.insertHead(tenantId, head(req), taxCategory, sacHsn);
    }

    private static com.nabd.hms.organization.api.ChargeHeadWriter.ChargeHead head(ChargeHeadWriteRequest req) {
        return new com.nabd.hms.organization.api.ChargeHeadWriter.ChargeHead(req.code(), req.name(), req.category(), req.baseAmount(),
                req.followUpAmount(), req.emergencyAmount(), req.taxCode(), req.taxRatePercentOrZero(), req.doctorOverride(), req.active(),
                req.effectiveFrom(), req.effectiveTo(), req.displayOrder());
    }

    void updateCharge(UUID tenantId, UUID id, ChargeHeadWriteRequest req) {
        chargeHeads.updateHead(tenantId, id, head(req));
    }

    // ── Policies ──

    List<PolicyRow> listPolicies(UUID tenantId) {
        ensurePoliciesSeeded(tenantId);
        return jdbc.query("SELECT id, policy_key, value, version FROM clinic_policies WHERE tenant_id = ? ORDER BY policy_key",
                policyMapper(), tenantId);
    }

    void updatePolicy(UUID tenantId, String policyKey, String value) {
        ensurePoliciesSeeded(tenantId);
        int n = jdbc.update("UPDATE clinic_policies SET value = ?, version = version + 1, updated_at = now() WHERE tenant_id = ? AND policy_key = ?",
                value, tenantId, policyKey);
        if (n == 0 && ("session.idle_lock_minutes".equals(policyKey) || "cash_variance_tolerance".equals(policyKey) || policyKey.startsWith("print.default_paper.")
                || "discount_threshold_amount".equals(policyKey) || "discount_threshold_percent".equals(policyKey)
                || policyKey.startsWith("booking_deposit_"))) { // FEF-005/FIN-005/FEF-046/FIN-018/FIN-021: not seeded, first write creates it
            jdbc.update("INSERT INTO clinic_policies (tenant_id, policy_key, value) VALUES (?, ?, ?)", tenantId, policyKey, value);
        }
    }

    Optional<String> findPolicyValue(UUID tenantId, String policyKey) {
        return jdbc.query("SELECT value FROM clinic_policies WHERE tenant_id = ? AND policy_key = ?", (rs, i) -> rs.getString(1),
                tenantId, policyKey).stream().findFirst();
    }

    private void ensurePoliciesSeeded(UUID tenantId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM clinic_policies WHERE tenant_id = ?", Long.class, tenantId);
        if (count != null && count > 0) {
            return;
        }
        String[][] defaults = {
                {"cancellation_window_hours", "2"},
                {"no_show_fee_amount", "0"},
                {"reminder_hours_before", "24,2"},
                {"refund_rule", "Full refund on unused sessions"},
                {"appointment_buffer_minutes", "15"},
                {"follow_up_window_days", "7"} // FIN-015
        };
        for (String[] d : defaults) {
            jdbc.update("INSERT INTO clinic_policies (tenant_id, policy_key, value) VALUES (?, ?, ?)",
                    tenantId, d[0], d[1]);
        }
    }

    // ── Consent contact ──

    Optional<ConsentContactRow> findConsentContact(UUID tenantId) {
        return jdbc.query(
                "SELECT consent_contact_name, consent_contact_email, consent_contact_phone FROM tenants WHERE id = ?",
                (rs, i) -> new ConsentContactRow(rs.getString(1), rs.getString(2), rs.getString(3)),
                tenantId).stream().findFirst();
    }

    void updateConsentContact(UUID tenantId, ConsentContactWriteRequest req) {
        tenantSettings.updateConsentContact(tenantId, req.name(), req.email(), req.phone());
    }

    // ── Holidays ──

    List<HolidayRow> listHolidays(UUID tenantId) {
        return jdbc.query("SELECT id, holiday_date, name, recurring, effect, source_template, " +
                        "(SELECT string_agg((e->>'from') || '-' || (e->>'to'), ',' ORDER BY o) FROM jsonb_array_elements(short_hours) WITH ORDINALITY AS t(e, o)) AS hours " +
                        "FROM clinic_holidays WHERE tenant_id = ? ORDER BY holiday_date",
                holidayMapper(), tenantId);
    }

    UUID insertHoliday(UUID tenantId, ClinicHolidayWriteRequest req) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO clinic_holidays (id, tenant_id, holiday_date, name, recurring) VALUES (?, ?, ?, ?, ?)",
                id, tenantId, Date.valueOf(req.holidayDate()), req.name(), req.recurring());
        return id;
    }

    int deleteHoliday(UUID tenantId, UUID id) {
        return jdbc.update("DELETE FROM clinic_holidays WHERE tenant_id = ? AND id = ?", tenantId, id);
    }

    // ── Shifts ──

    List<StaffShiftRow> listShifts(UUID tenantId) {
        return jdbc.query(
                "SELECT ss.id, ss.staff_id, s.name, ss.pattern_json, ss.effective_from, ss.effective_to " +
                        "FROM staff_shifts ss JOIN staff s ON s.id = ss.staff_id " +
                        "WHERE ss.tenant_id = ? ORDER BY s.name, ss.effective_from",
                shiftMapper(), tenantId);
    }

    UUID insertShift(UUID tenantId, StaffShiftWriteRequest req) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO staff_shifts (id, tenant_id, staff_id, pattern_json, effective_from, effective_to) " +
                        "VALUES (?, ?, ?, ?::jsonb, ?, ?)",
                id, tenantId, req.staffId(), req.patternJson(), Date.valueOf(req.effectiveFrom()),
                req.effectiveTo() == null ? null : Date.valueOf(req.effectiveTo()));
        return id;
    }

    // ── Payroll export ──

    List<AttendanceRow> payrollExport(UUID tenantId, YearMonth month) {
        LocalDate start = month.atDay(1);
        LocalDate end = month.atEndOfMonth();
        return jdbc.query(
                "SELECT s.id, s.name, r.name AS role_name, " +
                        "count(ar.id) FILTER (WHERE ar.check_in IS NOT NULL) AS days, " +
                        "coalesce(sum(extract(epoch from (ar.check_out - ar.check_in)) / 3600.0), 0) AS hours, " +
                        "0::numeric AS salary, '' AS notes " +
                        "FROM staff s JOIN roles r ON r.id = s.role_id " +
                        "LEFT JOIN attendance_records ar ON ar.staff_id = s.id AND ar.tenant_id = s.tenant_id " +
                        "AND ar.record_date BETWEEN ? AND ? " +
                        "WHERE s.tenant_id = ? GROUP BY s.id, s.name, r.name ORDER BY s.name",
                attendanceMapper(), Date.valueOf(start), Date.valueOf(end), tenantId);
    }

    // ── Subscription ──

    // LIVE-07: 'plan' is the platform plan record's name (master.plans via master.subscriptions) — the
    // same source the platform console shows; null when the platform hasn't started a subscription yet
    // (never a made-up label). Limits below are still fixed placeholders. branches_used
    // is correlated on tenants.brand_id directly: a brand-less tenant is its own one branch
    // (brand_id = NULL never equals anything in a subquery, so the naive join undercounts to 0).
    SubscriptionSummary getSubscription(UUID tenantId) {
        return jdbc.query(
                "SELECT status, " +
                        "(SELECT p.name FROM master.subscriptions sub JOIN master.plans p ON p.id = sub.plan_id " +
                        " WHERE sub.tenant_id = tenants.id) AS plan_name, " +
                        "(SELECT count(*) FROM patients WHERE tenant_id = tenants.id AND status = 'active') AS patients_used, " +
                        "500 AS patients_limit, " +
                        "0 AS messages_used, " +
                        "3000 AS messages_limit, " +
                        "CASE WHEN brand_id IS NULL THEN 1 " +
                        "     ELSE (SELECT count(*) FROM tenants t2 WHERE t2.brand_id = tenants.brand_id) END AS branches_used, " +
                        "1 AS branches_limit " +
                        "FROM tenants WHERE id = ?",
                (rs, i) -> new SubscriptionSummary(
                        rs.getString("plan_name"),
                        rs.getString("status"),
                        rs.getLong("patients_used"),
                        rs.getLong("patients_limit"),
                        rs.getLong("messages_used"),
                        rs.getLong("messages_limit"),
                        rs.getLong("branches_used"),
                        rs.getLong("branches_limit")
                ), tenantId).stream().findFirst().orElse(null);
    }

    /** ADM-037: WhatsApp messages Meta accepted this calendar month (clinic zone). Core sends only utility templates (reminders,
     * receipts, tokens); marketing goes through the comms gateway, so this is the utility count the plan's allowance uses. */
    long whatsappUtilityMessagesThisMonth(UUID tenantId) {
        java.time.ZoneId zone = clock.zone(tenantId);
        java.time.Instant monthStart = ClinicClock.startOf(clock.today(zone).withDayOfMonth(1), zone);
        Long n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_messages WHERE tenant_id = ? AND status IN ('sent','delivered','read') " +
                "AND created_at >= ?", Long.class, tenantId, java.sql.Timestamp.from(monthStart));
        return n == null ? 0 : n;
    }

    record SubscriptionSummary(String plan, String status, long patientsUsed, long patientsLimit,
                               long messagesUsed, long messagesLimit, long branchesUsed, long branchesLimit) {
    }

    // ── Import / Export jobs ──

    List<ImportJobRow> listImportJobs(UUID tenantId) {
        return jdbc.query(
                "SELECT id, import_type, file_name, status, result_url, error_message, created_at " +
                        "FROM data_import_jobs WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 50",
                importJobMapper(), tenantId);
    }

    UUID insertImportJob(UUID tenantId, UUID staffId, String importType, String fileName) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO data_import_jobs (id, tenant_id, import_type, file_name, requested_by) VALUES (?, ?, ?, ?, ?)",
                id, tenantId, importType, fileName, staffId);
        return id;
    }

    List<ExportJobRow> listExportJobs(UUID tenantId) {
        return jdbc.query(
                "SELECT id, export_type, status, result_url, error_message, created_at " +
                        "FROM data_export_jobs WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 50",
                exportJobMapper(), tenantId);
    }

    // ── Licence registry ──

    List<LicenceRow> listLicences(UUID tenantId) {
        return jdbc.query(
                "SELECT id, licence_type, holder_id, holder_name, number, issuing_body, expiry_date, region, status, COALESCE((SELECT array_agg(k::int) FROM jsonb_object_keys(reminders_sent) k), '{}'::int[]) AS reminders, " +
                        "override_until, override_reason, certificate_upload_id " +
                        "FROM licence_registry WHERE tenant_id = ? ORDER BY expiry_date, licence_type, holder_name",
                licenceMapper(), tenantId);
    }

    UUID insertLicence(UUID tenantId, LicenceWriteRequest req) {
        UUID id = UUID.randomUUID();
        String status = "valid"; // ADM-032: the lifecycle pass right after the save sets the real status, so a lapse is seen as a change and announced once
        jdbc.update("INSERT INTO licence_registry (id, tenant_id, licence_type, holder_id, holder_name, number, issuing_body, expiry_date, region, status, certificate_upload_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, tenantId, req.licenceType(), req.holderId(), req.holderName(), req.number(),
                req.issuingBody(), Date.valueOf(req.expiryDate()), req.region(), status, req.certificateUploadId());
        return id;
    }

    void updateLicence(UUID tenantId, UUID id, LicenceWriteRequest req) {
        jdbc.update("UPDATE licence_registry SET licence_type = ?, holder_id = ?, holder_name = ?, number = ?, " +
                        "issuing_body = ?, expiry_date = ?, region = ?, certificate_upload_id = COALESCE(?, certificate_upload_id), updated_at = now() WHERE tenant_id = ? AND id = ?",
                req.licenceType(), req.holderId(), req.holderName(), req.number(), req.issuingBody(),
                Date.valueOf(req.expiryDate()), req.region(), req.certificateUploadId(), tenantId, id);
    }

    /** {total, expiringSoon (expiry within 30 days, inclusive), expired}, judged from expiry_date today (the stored status can be stale). */
    int[] licenceCounts(UUID tenantId) {
        LocalDate today = clock.today(tenantId);
        return jdbc.queryForObject(
                "SELECT count(*), count(*) FILTER (WHERE expiry_date >= ? AND expiry_date <= ?), count(*) FILTER (WHERE expiry_date < ?) " +
                        "FROM licence_registry WHERE tenant_id = ?",
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)},
                Date.valueOf(today), Date.valueOf(today.plusDays(30)), Date.valueOf(today), tenantId);
    }

    /** ADM-033: {total, expired, expiring within 7 days (inclusive), expiring within 30 days (inclusive, includes the 7)}, judged from expiry_date today. */
    int[] licenceExpiry(UUID tenantId) {
        LocalDate today = clock.today(tenantId);
        return jdbc.queryForObject(
                "SELECT count(*), count(*) FILTER (WHERE expiry_date < ?), count(*) FILTER (WHERE expiry_date >= ? AND expiry_date <= ?), "
                        + "count(*) FILTER (WHERE expiry_date >= ? AND expiry_date <= ?) FROM licence_registry WHERE tenant_id = ?",
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)},
                Date.valueOf(today), Date.valueOf(today), Date.valueOf(today.plusDays(7)), Date.valueOf(today), Date.valueOf(today.plusDays(30)), tenantId);
    }

    // ── Staff lookup helper ──

    List<StaffSummaryRow> listStaff(UUID tenantId) {
        return jdbc.query(
                "SELECT s.id, s.name, r.name AS role_name FROM staff s JOIN roles r ON r.id = s.role_id " +
                        "WHERE s.tenant_id = ? AND s.status = 'active' ORDER BY s.name",
                (rs, i) -> new StaffSummaryRow(UUID.fromString(rs.getString("id")), rs.getString("name"), rs.getString("role_name")),
                tenantId);
    }

    // ── Row mappers ──

    private RowMapper<SetupProgressRow> progressMapper() {
        return (rs, i) -> new SetupProgressRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("step"),
                rs.getString("status"),
                rs.getTimestamp("skipped_at") == null ? null : rs.getTimestamp("skipped_at").toInstant(),
                rs.getTimestamp("done_at") == null ? null : rs.getTimestamp("done_at").toInstant(),
                rs.getString("draft"), rs.getInt("version"), rs.getTimestamp("updated_at").toInstant());
    }

    private RowMapper<TenantProfileRow> profileMapper() {
        return (rs, i) -> {
            Array specArray = rs.getArray("specialties");
            String[] specialties = specArray == null ? new String[0] : (String[]) specArray.getArray();
            return new TenantProfileRow(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("name"),
                    rs.getString("region"),
                    rs.getString("timezone"),
                    rs.getString("tax_id"),
                    rs.getString("tax_id_type"),
                    rs.getString("whatsapp_number"),
                    specialties,
                    rs.getString("status"),
                    rs.getTimestamp("setup_completed_at") == null ? null : rs.getTimestamp("setup_completed_at").toInstant());
        };
    }

    private RowMapper<ChargeHeadRow> chargeMapper() {
        return (rs, i) -> new ChargeHeadRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("code"),
                rs.getString("name"),
                rs.getString("category"),
                rs.getBigDecimal("base_amount"),
                rs.getBigDecimal("follow_up_amount"),
                rs.getBigDecimal("emergency_amount"),
                rs.getString("tax_code"),
                rs.getBigDecimal("tax_rate_percent"),
                rs.getBoolean("doctor_override"),
                rs.getBoolean("active"),
                rs.getDate("effective_from").toLocalDate(),
                rs.getDate("effective_to") == null ? null : rs.getDate("effective_to").toLocalDate(),
                rs.getInt("display_order"));
    }

    private RowMapper<PolicyRow> policyMapper() {
        return (rs, i) -> new PolicyRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("policy_key"),
                rs.getString("value"),
                rs.getInt("version"));
    }

    private RowMapper<HolidayRow> holidayMapper() {
        return (rs, i) -> new HolidayRow(
                UUID.fromString(rs.getString("id")),
                rs.getDate("holiday_date").toLocalDate(),
                rs.getString("name"),
                rs.getBoolean("recurring"),
                rs.getString("effect"), rs.getString("hours"), rs.getString("source_template"));
    }

    private RowMapper<StaffShiftRow> shiftMapper() {
        return (rs, i) -> new StaffShiftRow(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("staff_id")),
                rs.getString("name"),
                rs.getString("pattern_json"),
                rs.getDate("effective_from").toLocalDate(),
                rs.getDate("effective_to") == null ? null : rs.getDate("effective_to").toLocalDate());
    }

    private RowMapper<AttendanceRow> attendanceMapper() {
        return (rs, i) -> new AttendanceRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("name"),
                rs.getString("role_name"),
                rs.getLong("days"),
                rs.getBigDecimal("hours"),
                rs.getBigDecimal("salary"),
                rs.getString("notes"));
    }

    private RowMapper<ImportJobRow> importJobMapper() {
        return (rs, i) -> new ImportJobRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("import_type"),
                rs.getString("file_name"),
                rs.getString("status"),
                rs.getString("result_url"),
                rs.getString("error_message"),
                rs.getTimestamp("created_at").toInstant());
    }

    private RowMapper<ExportJobRow> exportJobMapper() {
        return (rs, i) -> new ExportJobRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("export_type"),
                rs.getString("status"),
                rs.getString("result_url"),
                rs.getString("error_message"),
                rs.getTimestamp("created_at").toInstant());
    }

    private RowMapper<LicenceRow> licenceMapper() {
        return (rs, i) -> new LicenceRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("licence_type"),
                rs.getString("holder_id") == null ? null : UUID.fromString(rs.getString("holder_id")),
                rs.getString("holder_name"),
                rs.getString("number"),
                rs.getString("issuing_body"),
                rs.getDate("expiry_date").toLocalDate(),
                rs.getString("region"),
                rs.getString("status"),
                java.util.Set.copyOf(java.util.Arrays.asList((Integer[]) rs.getArray("reminders").getArray())),
                rs.getDate("override_until") == null ? null : rs.getDate("override_until").toLocalDate(),
                rs.getString("override_reason"),
                rs.getString("certificate_upload_id") == null ? null : UUID.fromString(rs.getString("certificate_upload_id")));
    }
}
