package com.nabd.hms.engagement;

import com.nabd.hms.engagement.dto.RecallRuleRequest.Trigger;
import com.nabd.hms.engagement.dto.RecallRuleResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class RecallRuleRepository {

    private static final String COLS = "id, name, specialty, trigger_type, trigger_ref, interval_days, callback_after_days, max_messages, purpose, active";
    private static final RowMapper<RecallRuleResponse> ROW = (rs, i) -> {
        String type = rs.getString("trigger_type");
        String ref = rs.getString("trigger_ref");
        Trigger t = new Trigger(type, "charge".equals(type) ? ref : null, "chronic_condition".equals(type) ? ref : null, "vaccine".equals(type) ? ref : null);
        return new RecallRuleResponse(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("specialty"), t,
                (Integer) rs.getObject("interval_days"), rs.getInt("callback_after_days"), rs.getInt("max_messages"), rs.getString("purpose"), rs.getBoolean("active"));
    };

    private final JdbcTemplate jdbc;

    RecallRuleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<RecallRuleResponse> list(UUID tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM recall_rules WHERE tenant_id = ? ORDER BY created_at, name", ROW, tenantId);
    }

    Optional<RecallRuleResponse> find(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM recall_rules WHERE tenant_id = ? AND id = ?", ROW, tenantId, id).stream().findFirst();
    }

    UUID insert(UUID tenantId, String name, String triggerType, String triggerRef, Integer intervalDays, int callbackAfterDays, int maxMessages,
                String purpose, boolean active) {
        return jdbc.queryForObject("INSERT INTO recall_rules (tenant_id, name, trigger_type, trigger_ref, interval_days, callback_after_days, max_messages, purpose, active) "
                + "VALUES (?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, tenantId, name, triggerType, triggerRef, intervalDays, callbackAfterDays, maxMessages, purpose, active);
    }

    void update(UUID tenantId, UUID id, String name, String triggerType, String triggerRef, Integer intervalDays, int callbackAfterDays, int maxMessages, boolean active) {
        jdbc.update("UPDATE recall_rules SET name = ?, trigger_type = ?, trigger_ref = ?, interval_days = ?, callback_after_days = ?, max_messages = ?, active = ?, updated_at = now() "
                + "WHERE tenant_id = ? AND id = ?", name, triggerType, triggerRef, intervalDays, callbackAfterDays, maxMessages, active, tenantId, id);
    }

    int count(UUID tenantId) {
        return jdbc.queryForObject("SELECT count(*) FROM recall_rules WHERE tenant_id = ?", Integer.class, tenantId);
    }

    /** Copies the library rules that fit the clinic's specialties (and the universal ones) that the clinic does not have yet, by name. */
    int seedStarterRules(UUID tenantId) {
        return jdbc.update("""
                INSERT INTO recall_rules (tenant_id, name, specialty, trigger_type, trigger_ref, interval_days, callback_after_days, max_messages)
                SELECT t.id, l.name, l.specialty, l.trigger_type, l.trigger_ref, l.interval_days, l.callback_after_days, l.max_messages
                  FROM tenants t JOIN recall_rule_library l
                    ON l.match_names IS NULL OR EXISTS (SELECT 1 FROM unnest(t.specialties) s WHERE lower(btrim(s)) = ANY (l.match_names))
                 WHERE t.id = ? AND NOT EXISTS (SELECT 1 FROM recall_rules r WHERE r.tenant_id = t.id AND r.name = l.name)""", tenantId);
    }
}
