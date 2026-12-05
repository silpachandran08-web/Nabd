package com.nabd.hms.queue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nabd.hms.queue.dto.SlotTypeDtos.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** ACC-014: slot types, their session rules and the doctor directory (RLS scopes every query to the tenant). */
@Repository
class SlotTypeRepository {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;

    SlotTypeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    UUID insert(UUID tenantId, String code, Map<String, String> labels, String colour) {
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("INSERT INTO slot_types (id, tenant_id, code, labels, colour) VALUES (?,?,?,?::jsonb,?)",
                    id, tenantId, code, JSON.writeValueAsString(labels == null ? Map.of() : labels), colour);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return id;
    }

    boolean exists(UUID tenantId, String code) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM slot_types WHERE tenant_id = ? AND code = ?)", Boolean.class, tenantId, code));
    }

    List<SlotTypeResponse> list(UUID tenantId) {
        return jdbc.query("SELECT id, code, labels::text, colour FROM slot_types WHERE tenant_id = ? ORDER BY code", (rs, i) -> {
            try {
                return new SlotTypeResponse(rs.getObject(1, UUID.class), rs.getString(2),
                        JSON.readValue(rs.getString(3), new TypeReference<Map<String, String>>() {}), rs.getString(4));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }, tenantId);
    }

    boolean hoursBelongToDoctor(UUID tenantId, UUID doctorId, UUID hoursId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM doctor_working_hours WHERE tenant_id = ? AND doctor_id = ? AND id = ?)", Boolean.class, tenantId, doctorId, hoursId));
    }

    void replaceRules(UUID tenantId, UUID hoursId, List<RuleWrite> rules) {
        jdbc.update("DELETE FROM session_slot_type_rules WHERE tenant_id = ? AND working_hours_id = ?", tenantId, hoursId);
        for (RuleWrite r : rules) {
            jdbc.update("INSERT INTO session_slot_type_rules (tenant_id, working_hours_id, slot_type_id, from_minute, to_minute) " +
                    "SELECT ?, ?, id, ?, ? FROM slot_types WHERE tenant_id = ? AND code = ?", tenantId, hoursId, r.fromMinute(), r.toMinute(), tenantId, r.slotType());
        }
    }

    List<RuleResponse> rules(UUID tenantId, UUID hoursId) {
        return jdbc.query("SELECT st.code, r.from_minute, r.to_minute FROM session_slot_type_rules r JOIN slot_types st ON st.id = r.slot_type_id " +
                        "WHERE r.tenant_id = ? AND r.working_hours_id = ? ORDER BY r.from_minute NULLS FIRST, st.code",
                (rs, i) -> new RuleResponse(rs.getString(1), (Integer) rs.getObject(2), (Integer) rs.getObject(3)), tenantId, hoursId);
    }

    /** Codes the session allows at this minute of the clinic day; empty = the session is untyped. */
    List<String> allowedAt(UUID tenantId, UUID hoursId, int minute) {
        return jdbc.queryForList("SELECT st.code FROM session_slot_type_rules r JOIN slot_types st ON st.id = r.slot_type_id " +
                "WHERE r.tenant_id = ? AND r.working_hours_id = ? AND (r.from_minute IS NULL OR (? >= r.from_minute AND ? < r.to_minute))",
                String.class, tenantId, hoursId, minute, minute);
    }

    boolean doctorExists(UUID tenantId, UUID doctorId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM staff WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, doctorId));
    }

    /** PATCH-like: a null field keeps the stored value. */
    ProfileResponse upsertProfile(UUID tenantId, UUID doctorId, List<String> languages, String gender) {
        jdbc.update("INSERT INTO doctor_directory_profiles (tenant_id, staff_id, languages, gender) VALUES (?,?,COALESCE(?::text[], '{}'),?) " +
                        "ON CONFLICT (tenant_id, staff_id) DO UPDATE SET languages = COALESCE(?::text[], doctor_directory_profiles.languages), " +
                        "gender = COALESCE(?, doctor_directory_profiles.gender)",
                tenantId, doctorId, arr(languages), gender, arr(languages), gender);
        return jdbc.queryForObject("SELECT languages, gender FROM doctor_directory_profiles WHERE tenant_id = ? AND staff_id = ?",
                (rs, i) -> new ProfileResponse(List.of(strings(rs.getArray(1))), rs.getString(2)), tenantId, doctorId);
    }

    /** Doctors = staff with working hours (same definition as the queue board). Language and slot type match exactly. */
    List<DoctorListItem> doctors(UUID tenantId, String specialty, String language, String slotType) {
        return jdbc.query("""
                SELECT s.id, s.name,
                  (SELECT ssp.code FROM staff_specialty_profiles ssp WHERE ssp.tenant_id = s.tenant_id AND ssp.staff_id = s.id AND ssp.is_primary) AS specialty,
                  COALESCE(dp.languages, '{}') AS languages,
                  ARRAY(SELECT DISTINCT st.code FROM session_slot_type_rules r JOIN slot_types st ON st.id = r.slot_type_id
                        JOIN doctor_working_hours h ON h.id = r.working_hours_id WHERE h.tenant_id = s.tenant_id AND h.doctor_id = s.id ORDER BY 1) AS slot_types
                FROM staff s LEFT JOIN doctor_directory_profiles dp ON dp.tenant_id = s.tenant_id AND dp.staff_id = s.id
                WHERE s.tenant_id = ? AND s.status = 'active'
                  AND EXISTS (SELECT 1 FROM doctor_working_hours h WHERE h.tenant_id = s.tenant_id AND h.doctor_id = s.id)
                  AND (?::text IS NULL OR EXISTS (SELECT 1 FROM staff_specialty_profiles ssp WHERE ssp.tenant_id = s.tenant_id AND ssp.staff_id = s.id AND ssp.code = ?))
                  AND (?::text IS NULL OR ? = ANY (COALESCE(dp.languages, '{}')))
                  AND (?::text IS NULL OR EXISTS (SELECT 1 FROM session_slot_type_rules r JOIN slot_types st ON st.id = r.slot_type_id
                        JOIN doctor_working_hours h ON h.id = r.working_hours_id WHERE h.tenant_id = s.tenant_id AND h.doctor_id = s.id AND st.code = ?))
                ORDER BY s.name, s.id
                """, (rs, i) -> new DoctorListItem(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        List.of(strings(rs.getArray(4))), List.of(strings(rs.getArray(5)))),
                tenantId, specialty, specialty, language, language, slotType, slotType);
    }

    private static String[] strings(Array a) throws SQLException {
        return a == null ? new String[0] : (String[]) a.getArray();
    }

    private static String arr(List<String> l) {
        return l == null ? null : "{" + String.join(",", new ArrayList<>(l)) + "}"; // codes are validated ^[a-z]{2,3}$
    }
}
