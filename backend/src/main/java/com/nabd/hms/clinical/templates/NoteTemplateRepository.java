package com.nabd.hms.clinical.templates;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.clinical.templates.NoteTemplateModels.TemplateRow;

/**
 * Every query is scoped to the tenant, and to "the caller's own personal templates or the clinic's shared ones" (CLN-011):
 * a doctor never sees or touches another doctor's personal templates.
 */
@Repository
class NoteTemplateRepository {

    private static final String COLS = "id, doctor_id, name, subjective, objective, assessment, plan, tags::text AS tags_json, " +
            "favourite, created_at, updated_at, scope, specialty_code, sections::text AS sections_json";
    private static final String VISIBLE = "tenant_id = ? AND (doctor_id = ? OR scope = 'clinic')";

    private final JdbcTemplate jdbc;

    NoteTemplateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Personal first, then clinic; scope and specialty filter when given. */
    List<TemplateRow> list(UUID tenantId, UUID doctorId, String scope, String specialty) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM note_templates WHERE " + VISIBLE);
        List<Object> args = new ArrayList<>(List.of(tenantId, doctorId));
        if (scope != null) {
            sql.append(" AND scope = ?");
            args.add(scope);
        }
        if (specialty != null) {
            sql.append(" AND specialty_code = ?");
            args.add(specialty);
        }
        sql.append(" ORDER BY scope = 'clinic', favourite DESC, lower(name), id");
        return jdbc.query(sql.toString(), mapper(), args.toArray());
    }

    Optional<TemplateRow> find(UUID tenantId, UUID doctorId, UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM note_templates WHERE " + VISIBLE + " AND id = ?",
                mapper(), tenantId, doctorId, id).stream().findFirst();
    }

    int count(UUID tenantId, UUID doctorId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM note_templates WHERE tenant_id = ? AND doctor_id = ?",
                Integer.class, tenantId, doctorId);
        return n == null ? 0 : n;
    }

    int countClinic(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM note_templates WHERE tenant_id = ? AND scope = 'clinic'",
                Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    /** doctorId is null for a clinic template (the table's CHECK ties the two). */
    UUID insert(UUID tenantId, UUID doctorId, String scope, String specialtyCode, String name, String subjective,
                String objective, String assessment, String plan, String tagsJson, String sectionsJson, boolean favourite) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO note_templates (id, tenant_id, doctor_id, scope, specialty_code, name, subjective, objective, " +
                        "assessment, plan, tags, sections, favourite) VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?)",
                id, tenantId, doctorId, scope, specialtyCode, name, subjective, objective, assessment, plan, tagsJson,
                sectionsJson, favourite);
        return id;
    }

    int update(UUID tenantId, UUID doctorId, UUID id, String specialtyCode, String name, String subjective, String objective,
               String assessment, String plan, String tagsJson, String sectionsJson, boolean favourite) {
        return jdbc.update("UPDATE note_templates SET specialty_code = ?, name = ?, subjective = ?, objective = ?, assessment = ?, " +
                        "plan = ?, tags = ?::jsonb, sections = ?::jsonb, favourite = ? WHERE " + VISIBLE + " AND id = ?",
                specialtyCode, name, subjective, objective, assessment, plan, tagsJson, sectionsJson, favourite,
                tenantId, doctorId, id);
    }

    int delete(UUID tenantId, UUID doctorId, UUID id) {
        return jdbc.update("DELETE FROM note_templates WHERE " + VISIBLE + " AND id = ?", tenantId, doctorId, id);
    }

    private RowMapper<TemplateRow> mapper() {
        return (rs, i) -> {
            String doctor = rs.getString("doctor_id");
            return new TemplateRow(
                    UUID.fromString(rs.getString("id")),
                    doctor == null ? null : UUID.fromString(doctor),
                    rs.getString("name"), rs.getString("subjective"), rs.getString("objective"),
                    rs.getString("assessment"), rs.getString("plan"), rs.getString("tags_json"),
                    rs.getBoolean("favourite"),
                    rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("scope"), rs.getString("specialty_code"), rs.getString("sections_json"));
        };
    }
}
