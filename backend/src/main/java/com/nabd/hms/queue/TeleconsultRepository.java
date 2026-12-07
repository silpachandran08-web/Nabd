package com.nabd.hms.queue;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-058: SQL of the video-consultation settings, holds and notices (tenant tables, RLS forced; every call runs in the caller's tenant transaction). */
@Repository
class TeleconsultRepository {

    record TenantSettings(boolean enabled, UUID acknowledgedBy, Instant acknowledgedAt, String ackVersion) {
    }

    record DoctorSettings(UUID staffId, boolean enabled, String feeChargeCode, Integer slotMinutes) {
    }

    record Visit(UUID appointmentId, UUID patientId, UUID doctorId, Instant startsAt, long feeMinor, String currency, UUID intentId, String state) {
    }

    private final JdbcTemplate jdbc;

    TeleconsultRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- settings --------------------------------------------------------------------------------------------------

    Optional<TenantSettings> tenantSettings(UUID tenantId) {
        return jdbc.query("SELECT enabled, acknowledged_by, acknowledged_at, ack_version FROM tenant_teleconsult_settings WHERE tenant_id = ?",
                (rs, i) -> new TenantSettings(rs.getBoolean("enabled"), rs.getObject("acknowledged_by", UUID.class),
                        rs.getTimestamp("acknowledged_at") == null ? null : rs.getTimestamp("acknowledged_at").toInstant(), rs.getString("ack_version")),
                tenantId).stream().findFirst();
    }

    /** Turning on stamps who acknowledged and when; turning off keeps the last acknowledgement for the audit trail. */
    void upsertTenant(UUID tenantId, boolean enabled, UUID actor, Instant now, String ackVersion) {
        jdbc.update("INSERT INTO tenant_teleconsult_settings (tenant_id, enabled, acknowledged_by, acknowledged_at, ack_version, updated_at) VALUES (?,?,?,?,?,?) "
                        + "ON CONFLICT (tenant_id) DO UPDATE SET enabled = EXCLUDED.enabled, updated_at = EXCLUDED.updated_at, "
                        + "acknowledged_by = COALESCE(EXCLUDED.acknowledged_by, tenant_teleconsult_settings.acknowledged_by), "
                        + "acknowledged_at = COALESCE(EXCLUDED.acknowledged_at, tenant_teleconsult_settings.acknowledged_at), "
                        + "ack_version = COALESCE(EXCLUDED.ack_version, tenant_teleconsult_settings.ack_version)",
                tenantId, enabled, enabled ? actor : null, enabled ? Timestamp.from(now) : null, enabled ? ackVersion : null, Timestamp.from(now));
    }

    Optional<DoctorSettings> doctorSettings(UUID tenantId, UUID staffId) {
        return jdbc.query("SELECT staff_id, enabled, fee_charge_code, slot_minutes FROM doctor_teleconsult_settings WHERE tenant_id = ? AND staff_id = ?",
                (rs, i) -> new DoctorSettings(rs.getObject("staff_id", UUID.class), rs.getBoolean("enabled"), rs.getString("fee_charge_code"),
                        (Integer) rs.getObject("slot_minutes")), tenantId, staffId).stream().findFirst();
    }

    List<DoctorSettings> enabledDoctors(UUID tenantId) {
        return jdbc.query("SELECT staff_id, enabled, fee_charge_code, slot_minutes FROM doctor_teleconsult_settings WHERE tenant_id = ? AND enabled",
                (rs, i) -> new DoctorSettings(rs.getObject("staff_id", UUID.class), true, rs.getString("fee_charge_code"), (Integer) rs.getObject("slot_minutes")), tenantId);
    }

    List<DoctorSettings> allDoctorSettings(UUID tenantId) {
        return jdbc.query("SELECT staff_id, enabled, fee_charge_code, slot_minutes FROM doctor_teleconsult_settings WHERE tenant_id = ?",
                (rs, i) -> new DoctorSettings(rs.getObject("staff_id", UUID.class), rs.getBoolean("enabled"), rs.getString("fee_charge_code"),
                        (Integer) rs.getObject("slot_minutes")), tenantId);
    }

    /** Partial update of what the request sent: a PUT of the same values changes nothing (idempotent). */
    void upsertDoctor(UUID tenantId, UUID staffId, boolean enabled, String feeChargeCode, Integer slotMinutes, UUID by, Instant now) {
        jdbc.update("INSERT INTO doctor_teleconsult_settings (tenant_id, staff_id, enabled, fee_charge_code, slot_minutes, updated_by, updated_at) VALUES (?,?,?,?,?,?,?) "
                        + "ON CONFLICT (tenant_id, staff_id) DO UPDATE SET enabled = EXCLUDED.enabled, fee_charge_code = EXCLUDED.fee_charge_code, "
                        + "slot_minutes = EXCLUDED.slot_minutes, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                tenantId, staffId, enabled, feeChargeCode, slotMinutes, by, Timestamp.from(now));
    }

    // ---- holds -----------------------------------------------------------------------------------------------------

    /** The booking just made becomes a video slot held until {@code holdUntil}; its end is the doctor's own video duration (the exclusion constraint guards the overlap). */
    void stampHold(UUID tenantId, UUID appointmentId, Instant end, Instant holdUntil) {
        jdbc.update("UPDATE appointments SET class = 'teleconsult', end_time = ?, hold_expires_at = ? WHERE tenant_id = ? AND id = ?",
                Timestamp.from(end), Timestamp.from(holdUntil), tenantId, appointmentId);
    }

    void insertVisit(UUID tenantId, UUID appointmentId, UUID patientId, UUID doctorId, Instant startsAt, long feeMinor, String currency) {
        jdbc.update("INSERT INTO teleconsult_visits (tenant_id, appointment_id, patient_id, doctor_id, starts_at, fee_minor, currency) VALUES (?,?,?,?,?,?,?)",
                tenantId, appointmentId, patientId, doctorId, Timestamp.from(startsAt), feeMinor, currency);
    }

    void setIntent(UUID tenantId, UUID appointmentId, UUID intentId) {
        jdbc.update("UPDATE teleconsult_visits SET intent_id = ? WHERE tenant_id = ? AND appointment_id = ?", intentId, tenantId, appointmentId);
    }

    /** held -> paid; 0 when the visit is not held (already paid, or released first). */
    int markPaid(UUID tenantId, UUID appointmentId, Instant now) {
        return jdbc.update("UPDATE teleconsult_visits SET state = 'paid', paid_at = ? WHERE tenant_id = ? AND appointment_id = ? AND state = 'held'",
                Timestamp.from(now), tenantId, appointmentId);
    }

    void clearHold(UUID tenantId, UUID appointmentId) {
        jdbc.update("UPDATE appointments SET hold_expires_at = NULL WHERE tenant_id = ? AND id = ? AND status = 'scheduled'", tenantId, appointmentId);
    }

    /** held -> expired; 0 when it was paid in the meantime (the row lock makes the two outcomes exclusive). */
    int markExpired(UUID tenantId, UUID appointmentId, Instant now) {
        return jdbc.update("UPDATE teleconsult_visits SET state = 'expired', released_at = ? WHERE tenant_id = ? AND appointment_id = ? AND state = 'held'",
                Timestamp.from(now), tenantId, appointmentId);
    }

    Optional<String> state(UUID tenantId, UUID appointmentId) {
        return jdbc.queryForList("SELECT state FROM teleconsult_visits WHERE tenant_id = ? AND appointment_id = ?", String.class, tenantId, appointmentId).stream().findFirst();
    }

    /** Held visits whose payment hold ran out: the slot is released and the patient is told. */
    List<UUID> dueHolds(UUID tenantId, Instant now) {
        return jdbc.queryForList("SELECT v.appointment_id FROM teleconsult_visits v JOIN appointments a ON a.tenant_id = v.tenant_id AND a.id = v.appointment_id "
                + "WHERE v.tenant_id = ? AND v.state = 'held' AND a.status = 'scheduled' AND a.hold_expires_at <= ? ORDER BY a.hold_expires_at LIMIT 200",
                UUID.class, tenantId, Timestamp.from(now));
    }

    /** Held visits whose appointment staff cancelled meanwhile: closed without a message (the patient was not left waiting by us). */
    List<UUID> cancelledHolds(UUID tenantId) {
        return jdbc.queryForList("SELECT v.appointment_id FROM teleconsult_visits v JOIN appointments a ON a.tenant_id = v.tenant_id AND a.id = v.appointment_id "
                + "WHERE v.tenant_id = ? AND v.state = 'held' AND a.status <> 'scheduled' LIMIT 200", UUID.class, tenantId);
    }

    List<Visit> paidUnnotified(UUID tenantId) {
        return visits("state = 'paid' AND confirm_notified_at IS NULL", tenantId);
    }

    List<Visit> expiredUnnotified(UUID tenantId) {
        return visits("state = 'expired' AND expired_notified_at IS NULL AND released_at IS NOT NULL", tenantId);
    }

    private List<Visit> visits(String where, UUID tenantId) {
        return jdbc.query("SELECT appointment_id, patient_id, doctor_id, starts_at, fee_minor, currency, intent_id, state FROM teleconsult_visits WHERE tenant_id = ? AND "
                + where + " ORDER BY created_at LIMIT 200", (rs, i) -> new Visit(rs.getObject("appointment_id", UUID.class), rs.getObject("patient_id", UUID.class),
                rs.getObject("doctor_id", UUID.class), rs.getTimestamp("starts_at").toInstant(), rs.getLong("fee_minor"), rs.getString("currency"),
                rs.getObject("intent_id", UUID.class), rs.getString("state")), tenantId);
    }

    void markConfirmNotified(UUID tenantId, UUID appointmentId, Instant now, boolean joinRequested) {
        jdbc.update("UPDATE teleconsult_visits SET confirm_notified_at = ?, join_requested_at = CASE WHEN ? THEN ? ELSE join_requested_at END WHERE tenant_id = ? AND appointment_id = ?",
                Timestamp.from(now), joinRequested, Timestamp.from(now), tenantId, appointmentId);
    }

    void markExpiredNotified(UUID tenantId, UUID appointmentId, Instant now) {
        jdbc.update("UPDATE teleconsult_visits SET expired_notified_at = ? WHERE tenant_id = ? AND appointment_id = ?", Timestamp.from(now), tenantId, appointmentId);
    }
}
