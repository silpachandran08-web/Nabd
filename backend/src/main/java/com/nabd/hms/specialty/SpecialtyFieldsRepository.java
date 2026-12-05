package com.nabd.hms.specialty;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-044: specialty_field_sets (reference data, no RLS), observations and patient attributes (tenant RLS). */
@Repository
class SpecialtyFieldsRepository {

    record FieldSetRow(String id, int version, String profileCode, String scope, String schemaJson, String hintsJson) {
    }

    record Visit(UUID patientId, UUID doctorId) {
    }

    record ObservationRow(UUID id, String profileCode, String fieldSetId, int schemaVersion, String valuesJson, Instant recordedAt, UUID recordedBy) {
    }

    record AttributeRow(String key, String valueJson, int schemaVersion, Instant recordedAt) {
    }

    private static final String SETS = "SELECT DISTINCT ON (id) id, version, profile_code, scope, json_schema::text, ui_hints::text FROM specialty_field_sets ";

    private final JdbcTemplate jdbc;

    SpecialtyFieldsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static FieldSetRow set(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new FieldSetRow(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6));
    }

    /** The current (highest) version of each of the profile's field sets. */
    List<FieldSetRow> currentSets(String profileCode) {
        return jdbc.query(SETS + "WHERE profile_code = ? ORDER BY id, version DESC", SpecialtyFieldsRepository::set, profileCode);
    }

    List<FieldSetRow> currentPatientSets() {
        return jdbc.query(SETS + "WHERE scope = 'patient' ORDER BY id, version DESC", SpecialtyFieldsRepository::set);
    }

    Optional<FieldSetRow> currentSet(String id) {
        return jdbc.query(SETS + "WHERE id = ? ORDER BY id, version DESC", SpecialtyFieldsRepository::set, id).stream().findFirst();
    }

    Optional<Visit> visit(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT patient_id, doctor_id FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Visit(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), tenantId, queueEntryId).stream().findFirst();
    }

    Optional<String> noteStatus(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT status FROM clinical_notes WHERE tenant_id = ? AND queue_entry_id = ?",
                (rs, i) -> rs.getString(1), tenantId, queueEntryId).stream().findFirst();
    }

    /** Locks the row so two concurrent saves of one visit and set serialise. */
    Optional<ObservationRow> observationForUpdate(UUID tenantId, UUID queueEntryId, String fieldSetId) {
        return jdbc.query(OBS + "WHERE tenant_id = ? AND queue_entry_id = ? AND field_set_id = ? FOR UPDATE",
                SpecialtyFieldsRepository::obs, tenantId, queueEntryId, fieldSetId).stream().findFirst();
    }

    List<ObservationRow> observations(UUID tenantId, UUID queueEntryId) {
        return jdbc.query(OBS + "WHERE tenant_id = ? AND queue_entry_id = ? ORDER BY recorded_at, field_set_id",
                SpecialtyFieldsRepository::obs, tenantId, queueEntryId);
    }

    private static final String OBS = "SELECT id, profile_code, field_set_id, schema_version, \"values\"::text, recorded_at, recorded_by FROM specialty_observations ";

    private static ObservationRow obs(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new ObservationRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5),
                rs.getTimestamp(6).toInstant(), rs.getObject(7, UUID.class));
    }

    UUID upsertObservation(UUID tenantId, UUID patientId, UUID queueEntryId, String profileCode, String fieldSetId, int version,
                           String valuesJson, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO specialty_observations (tenant_id, patient_id, queue_entry_id, profile_code, field_set_id, "
                + "schema_version, \"values\", recorded_by) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?) "
                + "ON CONFLICT (tenant_id, queue_entry_id, field_set_id) DO UPDATE SET schema_version = EXCLUDED.schema_version, "
                + "\"values\" = EXCLUDED.\"values\", recorded_by = EXCLUDED.recorded_by, recorded_at = now() RETURNING id",
                UUID.class, tenantId, patientId, queueEntryId, profileCode, fieldSetId, version, valuesJson, staffId);
    }

    Optional<AttributeRow> attributeForUpdate(UUID tenantId, UUID patientId, String key) {
        return jdbc.query(ATTR + "WHERE tenant_id = ? AND patient_id = ? AND key = ? FOR UPDATE",
                SpecialtyFieldsRepository::attr, tenantId, patientId, key).stream().findFirst();
    }

    List<AttributeRow> attributes(UUID tenantId, UUID patientId) {
        return jdbc.query(ATTR + "WHERE tenant_id = ? AND patient_id = ? ORDER BY key", SpecialtyFieldsRepository::attr, tenantId, patientId);
    }

    private static final String ATTR = "SELECT key, value::text, schema_version, recorded_at FROM specialty_patient_attributes ";

    private static AttributeRow attr(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new AttributeRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getTimestamp(4).toInstant());
    }

    void upsertAttribute(UUID tenantId, UUID patientId, String key, String valueJson, int version, UUID staffId, String beforeJson) {
        jdbc.update("INSERT INTO specialty_patient_attributes (tenant_id, patient_id, key, value, schema_version, recorded_by) "
                + "VALUES (?, ?, ?, ?::jsonb, ?, ?) ON CONFLICT (tenant_id, patient_id, key) DO UPDATE SET value = EXCLUDED.value, "
                + "schema_version = EXCLUDED.schema_version, recorded_by = EXCLUDED.recorded_by, recorded_at = now()",
                tenantId, patientId, key, valueJson, version, staffId);
        jdbc.update("INSERT INTO specialty_patient_attribute_events (tenant_id, patient_id, key, before, after, schema_version, actor_id) "
                + "VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)", tenantId, patientId, key, beforeJson, valueJson, version, staffId);
    }
}
