package com.nabd.hms.queue;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.queue.dto.JourneyDtos.StationWrite;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** ACC-020: journey_templates and the journey columns of queue_entries. Ids, labels and statuses only. Callers run inside a tenant transaction. */
@Repository
class JourneyRepository {

    record Template(UUID id, String code, String name, int version, List<StationWrite> stations) {
    }

    /** One leg of a journey: the queue row at station seq. */
    record Leg(UUID id, UUID doctorId, UUID departmentId, String status, LocalDate queueDate, int seq, UUID templateId) {
    }

    record Position(UUID templateId, Integer seq) {
    }

    private static final TypeReference<List<StationWrite>> STATIONS = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JourneyRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    int nextVersion(UUID tenantId, String code) {
        Integer v = jdbc.queryForObject("SELECT coalesce(max(version), 0) + 1 FROM journey_templates WHERE tenant_id = ? AND code = ?", Integer.class, tenantId, code);
        return v == null ? 1 : v;
    }

    void lockCode(UUID tenantId, String code) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))", Object.class, "jt:" + tenantId + ":" + code);
    }

    UUID insert(UUID tenantId, String code, String name, int version, List<StationWrite> stations, UUID createdBy) {
        UUID id = com.nabd.hms.shared.UuidV7.next();
        jdbc.update("INSERT INTO journey_templates (id, tenant_id, code, name, stations, version, created_by) VALUES (?,?,?,?,?::jsonb,?,?)",
                id, tenantId, code, name, json.writeValueAsString(stations), version, createdBy);
        return id;
    }

    private Template template(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Template(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getInt("version"),
                json.readValue(rs.getString("stations"), STATIONS));
    }

    Optional<Template> template(UUID tenantId, UUID id) {
        return jdbc.query("SELECT * FROM journey_templates WHERE tenant_id = ? AND id = ?", this::template, tenantId, id).stream().findFirst();
    }

    /** The newest version of each code. */
    List<Template> latest(UUID tenantId) {
        return jdbc.query("SELECT DISTINCT ON (code) * FROM journey_templates WHERE tenant_id = ? ORDER BY code, version DESC", this::template, tenantId);
    }

    boolean departmentExists(UUID tenantId, UUID departmentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM departments WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, departmentId));
    }

    Optional<Position> position(UUID tenantId, UUID entryId) {
        return jdbc.query("SELECT journey_template_id, station_seq FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Position(rs.getObject("journey_template_id", UUID.class), (Integer) rs.getObject("station_seq")), tenantId, entryId).stream().findFirst();
    }

    /** CAS: only an entry that is not yet in a journey can be attached. */
    int attach(UUID tenantId, UUID entryId, UUID templateId) {
        return jdbc.update("UPDATE queue_entries SET journey_template_id = ?, station_seq = 1 WHERE tenant_id = ? AND id = ? AND journey_template_id IS NULL",
                templateId, tenantId, entryId);
    }

    void setPosition(UUID tenantId, UUID entryId, UUID templateId, int seq) {
        jdbc.update("UPDATE queue_entries SET journey_template_id = ?, station_seq = ? WHERE tenant_id = ? AND id = ?", templateId, seq, tenantId, entryId);
    }

    List<Leg> legs(UUID tenantId, UUID encounterId) {
        return jdbc.query("SELECT id, doctor_id, department_id, status, queue_date, station_seq, journey_template_id FROM queue_entries " +
                        "WHERE tenant_id = ? AND encounter_id = ? AND journey_template_id IS NOT NULL ORDER BY station_seq, created_at",
                (rs, i) -> new Leg(rs.getObject("id", UUID.class), rs.getObject("doctor_id", UUID.class), rs.getObject("department_id", UUID.class),
                        rs.getString("status"), rs.getDate("queue_date").toLocalDate(), rs.getInt("station_seq"), rs.getObject("journey_template_id", UUID.class)),
                tenantId, encounterId);
    }

    Optional<UUID> encounterOf(UUID tenantId, UUID entryId) {
        return jdbc.query("SELECT encounter_id FROM queue_entries WHERE tenant_id = ? AND id = ?", (rs, i) -> rs.getObject(1, UUID.class), tenantId, entryId).stream().findFirst();
    }
}
