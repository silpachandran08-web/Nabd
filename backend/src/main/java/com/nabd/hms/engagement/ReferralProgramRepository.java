package com.nabd.hms.engagement;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-059: SQL for the referral settings (columns of engagement_settings), referral_codes and referral_attributions. RLS scopes every statement to the bound clinic. */
@Repository
class ReferralProgramRepository {

    record Settings(boolean enabled, String rewardType, Long amountMinor, String addonChargeCode, int monthlyCap, int expiryDays, Instant permitAckAt) {
        static final Settings DEFAULTS = new Settings(false, null, null, null, 5, 90, null);
    }

    record Code(UUID id, UUID patientId, String code) {
    }

    record Attribution(UUID id, String status, UUID codeId, UUID referrerPatientId, UUID referredPatientId) {
    }

    record Row(UUID id, UUID referrerPatientId, String code, String status, Instant createdAt, Instant qualifiedAt) {
    }

    private final JdbcTemplate jdbc;

    ReferralProgramRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Settings settings(UUID tenantId) {
        return jdbc.query("SELECT referral_enabled, referral_reward_type, referral_amount_minor, referral_addon_charge_code, referral_monthly_cap, referral_expiry_days, referral_permit_ack_at "
                + "FROM engagement_settings WHERE tenant_id = ?", (rs, i) -> new Settings(rs.getBoolean(1), rs.getString(2), (Long) rs.getObject(3), rs.getString(4), rs.getInt(5), rs.getInt(6),
                rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant()), tenantId).stream().findFirst().orElse(Settings.DEFAULTS);
    }

    void upsert(UUID tenantId, UUID staffId, Settings s) {
        jdbc.update("""
                INSERT INTO engagement_settings (tenant_id, referral_enabled, referral_reward_type, referral_amount_minor, referral_addon_charge_code, referral_monthly_cap,
                  referral_expiry_days, referral_permit_ack_at, updated_by, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?, now())
                ON CONFLICT (tenant_id) DO UPDATE SET referral_enabled = EXCLUDED.referral_enabled, referral_reward_type = EXCLUDED.referral_reward_type,
                  referral_amount_minor = EXCLUDED.referral_amount_minor, referral_addon_charge_code = EXCLUDED.referral_addon_charge_code,
                  referral_monthly_cap = EXCLUDED.referral_monthly_cap, referral_expiry_days = EXCLUDED.referral_expiry_days,
                  referral_permit_ack_at = EXCLUDED.referral_permit_ack_at, updated_by = EXCLUDED.updated_by, updated_at = now()""",
                tenantId, s.enabled(), s.rewardType(), s.amountMinor(), s.addonChargeCode(), s.monthlyCap(), s.expiryDays(),
                s.permitAckAt() == null ? null : Timestamp.from(s.permitAckAt()), staffId);
    }

    /** The clinic's WhatsApp number, digits only; null when not set (the share link then has no wa.me part). */
    String whatsappNumber(UUID tenantId) {
        List<String> found = jdbc.queryForList("SELECT whatsapp_number FROM tenants WHERE id = ?", String.class, tenantId); // the column may be null
        String d = found.isEmpty() || found.get(0) == null ? "" : found.get(0).replaceAll("\\D", "");
        return d.length() >= 8 && d.length() <= 15 ? d : null;
    }

    Optional<String> codeOf(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT code FROM referral_codes WHERE tenant_id = ? AND patient_id = ?", (rs, i) -> rs.getString(1), tenantId, patientId).stream().findFirst();
    }

    /** False when the code or the patient already has a row (a clash: the caller draws another code or reads the existing one). */
    boolean insertCode(UUID tenantId, UUID patientId, String code) {
        return jdbc.update("INSERT INTO referral_codes (tenant_id, patient_id, code) VALUES (?,?,?) ON CONFLICT DO NOTHING", tenantId, patientId, code) == 1;
    }

    Optional<Code> byCode(UUID tenantId, String code) {
        return jdbc.query("SELECT id, patient_id, code FROM referral_codes WHERE tenant_id = ? AND code = ?",
                (rs, i) -> new Code(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)), tenantId, code).stream().findFirst();
    }

    Optional<UUID> attributionOf(UUID tenantId, UUID referredPatientId) {
        return jdbc.query("SELECT id FROM referral_attributions WHERE tenant_id = ? AND referred_patient_id = ?", (rs, i) -> rs.getObject(1, UUID.class), tenantId, referredPatientId)
                .stream().findFirst();
    }

    Optional<UUID> insertAttribution(UUID tenantId, UUID codeId, UUID referredPatientId) {
        return jdbc.query("INSERT INTO referral_attributions (tenant_id, code_id, referred_patient_id) VALUES (?,?,?) ON CONFLICT (tenant_id, referred_patient_id) DO NOTHING RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, codeId, referredPatientId).stream().findFirst();
    }

    /** The visit's patient, only for a completed visit. */
    Optional<UUID> completedVisitPatient(UUID tenantId, UUID entryId) {
        return jdbc.query("SELECT patient_id FROM queue_entries WHERE tenant_id = ? AND id = ? AND status = 'completed'", (rs, i) -> rs.getObject(1, UUID.class), tenantId, entryId)
                .stream().findFirst();
    }

    boolean hasCompletedVisit(UUID tenantId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM queue_entries WHERE tenant_id = ? AND patient_id = ? AND status = 'completed')", Boolean.class, tenantId, patientId));
    }

    /** The referred patient's first completed visit: set once, never moved. */
    void setFirstVisit(UUID tenantId, UUID referredPatientId, UUID entryId) {
        jdbc.update("UPDATE referral_attributions SET first_encounter_id = ? WHERE tenant_id = ? AND referred_patient_id = ? AND status = 'pending' AND first_encounter_id IS NULL",
                entryId, tenantId, referredPatientId);
    }

    List<UUID[]> waiting(UUID tenantId, int limit) {
        return jdbc.query("SELECT id, first_encounter_id FROM referral_attributions WHERE tenant_id = ? AND status = 'pending' AND first_encounter_id IS NOT NULL ORDER BY created_at LIMIT ?",
                (rs, i) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}, tenantId, limit);
    }

    /** Locks the attribution row so two sweeps cannot decide it twice. */
    Optional<Attribution> lock(UUID tenantId, UUID id) {
        return jdbc.query("SELECT a.id, a.status, a.code_id, c.patient_id, a.referred_patient_id FROM referral_attributions a JOIN referral_codes c ON c.id = a.code_id "
                + "WHERE a.tenant_id = ? AND a.id = ? FOR UPDATE OF a", (rs, i) -> new Attribution(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class), rs.getObject(5, UUID.class)), tenantId, id).stream().findFirst();
    }

    /** Rewards decided for this referrer inside the clinic month [from, to). */
    int decidedBetween(UUID tenantId, UUID referrerPatientId, Instant from, Instant to) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM referral_attributions a JOIN referral_codes c ON c.id = a.code_id WHERE a.tenant_id = ? AND c.patient_id = ? "
                + "AND a.status IN ('qualified', 'rewarded') AND a.qualified_at >= ? AND a.qualified_at < ?", Integer.class, tenantId, referrerPatientId, Timestamp.from(from), Timestamp.from(to));
        return n == null ? 0 : n;
    }

    void qualified(UUID id, Instant at) {
        jdbc.update("UPDATE referral_attributions SET status = 'qualified', qualified_at = ? WHERE id = ?", Timestamp.from(at), id);
    }

    void capped(UUID id) {
        jdbc.update("UPDATE referral_attributions SET status = 'capped' WHERE id = ?", id);
    }

    boolean rewarded(UUID tenantId, UUID id, UUID rewardRef, Instant at) {
        return jdbc.update("UPDATE referral_attributions SET status = 'rewarded', reward_ref = ?, rewarded_at = ? WHERE tenant_id = ? AND id = ? AND status = 'qualified'",
                rewardRef, Timestamp.from(at), tenantId, id) == 1;
    }

    List<Row> rows(UUID tenantId, int limit, int offset) {
        return jdbc.query("SELECT a.id, c.patient_id, c.code, a.status, a.created_at, a.qualified_at FROM referral_attributions a JOIN referral_codes c ON c.id = a.code_id "
                + "WHERE a.tenant_id = ? ORDER BY a.created_at DESC, a.id LIMIT ? OFFSET ?", (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant()), tenantId, limit, offset);
    }

    int total(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM referral_attributions WHERE tenant_id = ?", Integer.class, tenantId);
        return n == null ? 0 : n;
    }
}
