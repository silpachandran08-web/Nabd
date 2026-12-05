package com.nabd.hms.clinical;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.clinical.VitalsModels.QueueEntrySnapshot;
import static com.nabd.hms.clinical.VitalsModels.VitalsRow;

@Repository
class VitalsRepository {

    private final JdbcTemplate jdbc;

    VitalsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<QueueEntrySnapshot> findQueueEntrySnapshot(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT patient_id, status FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new QueueEntrySnapshot(UUID.fromString(rs.getString("patient_id")), rs.getString("status")),
                tenantId, queueEntryId).stream().findFirst();
    }

    Optional<VitalsRow> findByQueueEntry(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT * FROM vitals WHERE tenant_id = ? AND queue_entry_id = ?",
                mapper(), tenantId, queueEntryId).stream().findFirst();
    }

    /** NUR-019: findByQueueEntry for many visits in one query. */
    List<VitalsRow> findByQueueEntries(UUID tenantId, List<UUID> queueEntryIds) {
        return jdbc.query("SELECT * FROM vitals WHERE tenant_id = ? AND queue_entry_id IN (" + marks(queueEntryIds) + ")",
                mapper(), withTenant(tenantId, queueEntryIds));
    }

    /** NUR-019: findPatientDob for many patients in one query. */
    java.util.Map<UUID, LocalDate> findPatientDobs(UUID tenantId, List<UUID> patientIds) {
        java.util.Map<UUID, LocalDate> out = new java.util.HashMap<>();
        jdbc.query("SELECT id, dob FROM patients WHERE tenant_id = ? AND id IN (" + marks(patientIds) + ")",
                rs -> { out.put(UUID.fromString(rs.getString("id")), rs.getDate("dob").toLocalDate()); }, withTenant(tenantId, patientIds));
        return out;
    }

    private static String marks(List<UUID> ids) {
        return String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    }

    private static Object[] withTenant(UUID tenantId, List<UUID> ids) {
        List<Object> args = new java.util.ArrayList<>(List.of(tenantId));
        args.addAll(ids);
        return args.toArray();
    }

    /** NUR-022: a patient's vitals across visits, newest first. */
    List<VitalsRow> findByPatient(UUID tenantId, UUID patientId, int limit) {
        return jdbc.query("SELECT * FROM vitals WHERE tenant_id = ? AND patient_id = ? ORDER BY recorded_at DESC LIMIT ?",
                mapper(), tenantId, patientId, limit);
    }

    /** CLN-046: the newest {@code limit} vitals of a patient at or after {@code from}, newest first. */
    List<VitalsRow> findByPatientSince(UUID tenantId, UUID patientId, Instant from, int limit) {
        return jdbc.query("SELECT * FROM vitals WHERE tenant_id = ? AND patient_id = ? AND recorded_at >= ? ORDER BY recorded_at DESC LIMIT ?",
                mapper(), tenantId, patientId, java.sql.Timestamp.from(from), limit);
    }

    boolean patientExists(UUID tenantId, UUID patientId) {
        return !jdbc.queryForList("SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?", tenantId, patientId).isEmpty();
    }

    Optional<LocalDate> findPatientDob(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT dob FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, i) -> rs.getDate("dob").toLocalDate(), tenantId, patientId).stream().findFirst();
    }

    /** A patient's most recent recorded weight and when that weight was recorded. */
    record WeightReading(BigDecimal weightKg, Instant recordedAt /* null = unknown */) {
    }

    /** NB-112 / DOC-036: the paediatric dose calculator sources weight from here: the most recent vitals row carrying a weight, across any visit,
     * with the time the weight itself was recorded. Legacy rows (weight saved before V72) have an unknown weight time:
     * it is returned as null, never estimated from recorded_at. A row with a known time outranks any unknown-time row. */
    Optional<WeightReading> findLatestWeight(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT weight_kg, weight_recorded_at AS weight_at FROM vitals " +
                        "WHERE tenant_id = ? AND patient_id = ? AND weight_kg IS NOT NULL " +
                        "ORDER BY weight_recorded_at DESC NULLS LAST, recorded_at DESC LIMIT 1",
                (rs, i) -> new WeightReading(rs.getBigDecimal("weight_kg"),
                        rs.getTimestamp("weight_at") == null ? null : rs.getTimestamp("weight_at").toInstant()),
                tenantId, patientId).stream().findFirst();
    }

    /** Freely correctable — no signed/locked concept for vitals. A null argument keeps the stored value (V2-008),
     * so a second save carrying only a pulse can no longer wipe the height, weight, BP, temperature and SpO2. */
    void upsert(UUID tenantId, UUID queueEntryId, UUID patientId, BigDecimal heightCm, BigDecimal weightKg,
                Integer bpSystolic, Integer bpDiastolic, Integer pulseBpm, BigDecimal tempCelsius,
                Integer spo2Percent, BigDecimal bloodSugar, Integer painScore, UUID recordedBy,
                BigDecimal headCircumferenceCm, String lengthOrHeight, String glucoseUnit, String glucoseContext) {
        jdbc.update(
                "INSERT INTO vitals (tenant_id, queue_entry_id, patient_id, height_cm, weight_kg, bp_systolic, " +
                        "  bp_diastolic, pulse_bpm, temp_celsius, spo2_percent, blood_sugar, pain_score, recorded_by, head_circumference_cm, length_or_height, glucose_unit, glucose_context, weight_recorded_at) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, CASE WHEN ?::numeric IS NOT NULL THEN now() END) " +
                        "ON CONFLICT (queue_entry_id) DO UPDATE SET " +
                        "  height_cm = COALESCE(EXCLUDED.height_cm, vitals.height_cm), " +
                        "  weight_kg = COALESCE(EXCLUDED.weight_kg, vitals.weight_kg), " +
                        "  weight_recorded_at = CASE WHEN EXCLUDED.weight_kg IS NOT NULL THEN now() ELSE vitals.weight_recorded_at END, " +
                        "  bp_systolic = COALESCE(EXCLUDED.bp_systolic, vitals.bp_systolic), " +
                        "  bp_diastolic = COALESCE(EXCLUDED.bp_diastolic, vitals.bp_diastolic), " +
                        "  pulse_bpm = COALESCE(EXCLUDED.pulse_bpm, vitals.pulse_bpm), " +
                        "  temp_celsius = COALESCE(EXCLUDED.temp_celsius, vitals.temp_celsius), " +
                        "  spo2_percent = COALESCE(EXCLUDED.spo2_percent, vitals.spo2_percent), " +
                        "  blood_sugar = COALESCE(EXCLUDED.blood_sugar, vitals.blood_sugar), " +
                        // the unit and context belong to the number: they change only with a new sugar value, so a mmol/L figure is never read as mg/dL
                        "  glucose_unit = CASE WHEN EXCLUDED.blood_sugar IS NOT NULL THEN EXCLUDED.glucose_unit ELSE vitals.glucose_unit END, " +
                        "  glucose_context = CASE WHEN EXCLUDED.blood_sugar IS NOT NULL THEN EXCLUDED.glucose_context ELSE vitals.glucose_context END, " +
                        "  pain_score = COALESCE(EXCLUDED.pain_score, vitals.pain_score), " +
                        "  head_circumference_cm = COALESCE(EXCLUDED.head_circumference_cm, vitals.head_circumference_cm), " +
                        "  length_or_height = COALESCE(EXCLUDED.length_or_height, vitals.length_or_height), " +
                        "  recorded_by = EXCLUDED.recorded_by, recorded_at = now()",
                tenantId, queueEntryId, patientId, heightCm, weightKg, bpSystolic, bpDiastolic, pulseBpm,
                tempCelsius, spo2Percent, bloodSugar, painScore, recordedBy, headCircumferenceCm, lengthOrHeight, glucoseUnit, glucoseContext, weightKg);
    }

    private RowMapper<VitalsRow> mapper() {
        return (rs, i) -> new VitalsRow(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("queue_entry_id")),
                UUID.fromString(rs.getString("patient_id")),
                rs.getBigDecimal("height_cm"),
                rs.getBigDecimal("weight_kg"),
                (Integer) rs.getObject("bp_systolic"),
                (Integer) rs.getObject("bp_diastolic"),
                (Integer) rs.getObject("pulse_bpm"),
                rs.getBigDecimal("temp_celsius"),
                (Integer) rs.getObject("spo2_percent"),
                rs.getBigDecimal("blood_sugar"),
                rs.getObject("pain_score") == null ? null : rs.getInt("pain_score"),
                UUID.fromString(rs.getString("recorded_by")),
                rs.getTimestamp("recorded_at").toInstant(),
                rs.getBigDecimal("head_circumference_cm"),
                rs.getString("length_or_height"),
                rs.getString("glucose_unit"),
                rs.getString("glucose_context"));
    }
}
