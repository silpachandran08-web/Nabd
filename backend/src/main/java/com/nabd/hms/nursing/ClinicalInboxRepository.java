package com.nabd.hms.nursing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-016: SQL for clinical_inbox_items and clinical_inbox_rules. RLS scopes every statement to the caller's tenant. */
@Repository
class ClinicalInboxRepository {

    @io.swagger.v3.oas.annotations.media.Schema(name = "ClinicalInboxItem")
    record Item(UUID id, UUID patientId, UUID conversationRef, String rule, String priority, String status, Instant slaDueAt, Instant slaBreachedAt,
                UUID answeredBy, Instant answeredAt, UUID forwardedTo, Instant createdAt, UUID encounterId) {}

    record Rules(List<String> keywords, List<String> urgentKeywords, int postProcedureDays, int slaMinutes, int urgentSlaMinutes) {
        static final Rules DEFAULTS = new Rules(List.of(), List.of(), 0, 120, 15);
    }

    private static final String COLS = "id, patient_id, conversation_ref, routed_by_rule, priority, status, sla_due_at, sla_breached_at, answered_by, answered_at, forwarded_to, created_at, encounter_id";

    private final JdbcTemplate jdbc;

    ClinicalInboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Item item(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Item(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getTimestamp(7).toInstant(), instant(rs.getTimestamp(8)), rs.getObject(9, UUID.class), instant(rs.getTimestamp(10)),
                rs.getObject(11, UUID.class), rs.getTimestamp(12).toInstant(), rs.getObject(13, UUID.class));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** One open item per conversation. A redelivery finds it (empty result); a later urgent rule shortens the SLA of the open one (empty too). */
    Optional<UUID> insertOpen(UUID tenant, UUID conversation, String rule, String priority, Instant dueAt) {
        List<UUID> id = jdbc.query("""
                INSERT INTO clinical_inbox_items (tenant_id, conversation_ref, routed_by_rule, priority, sla_due_at) VALUES (?,?,?,?,?)
                ON CONFLICT (tenant_id, conversation_ref) WHERE status = 'open' DO NOTHING RETURNING id""",
                (rs, i) -> rs.getObject(1, UUID.class), tenant, conversation, rule, priority, Timestamp.from(dueAt));
        return id.stream().findFirst();
    }

    /** COM-046: one open item per check-in (no chat thread); a redelivery finds it (empty result). */
    Optional<UUID> insertCheckin(UUID tenant, UUID patient, UUID encounter, UUID checkin, Instant dueAt) {
        return jdbc.query("""
                INSERT INTO clinical_inbox_items (tenant_id, patient_id, routed_by_rule, priority, sla_due_at, source_ref, encounter_id) VALUES (?,?,'bot_button','routine',?,?,?)
                ON CONFLICT (tenant_id, source_ref) WHERE source_ref IS NOT NULL DO NOTHING RETURNING id""",
                (rs, i) -> rs.getObject(1, UUID.class), tenant, patient, Timestamp.from(dueAt), checkin, encounter).stream().findFirst();
    }

    /** An urgent keyword arrived on a conversation that already has an open routine item: make it urgent (never the other way). */
    int escalateOpen(UUID tenant, UUID conversation, String rule, Instant dueAt) {
        return jdbc.update("""
                UPDATE clinical_inbox_items SET priority = 'urgent', routed_by_rule = ?, sla_due_at = LEAST(sla_due_at, ?)
                 WHERE tenant_id = ? AND conversation_ref = ? AND status = 'open' AND priority = 'routine'""", rule, Timestamp.from(dueAt), tenant, conversation);
    }

    /** A cleared clinical tag closes an item nobody has answered yet. */
    int closeOpen(UUID tenant, UUID conversation) {
        return jdbc.update("UPDATE clinical_inbox_items SET status = 'closed' WHERE tenant_id = ? AND conversation_ref = ? AND status = 'open'", tenant, conversation);
    }

    Optional<Item> find(UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM clinical_inbox_items WHERE id = ?", ClinicalInboxRepository::item, id).stream().findFirst();
    }

    /** Newest SLA first inside a status; keyset on (sla_due_at, id). */
    List<Item> list(String status, Instant afterDue, UUID afterId, int limit) {
        StringBuilder q = new StringBuilder("SELECT " + COLS + " FROM clinical_inbox_items WHERE status = ?");
        java.util.ArrayList<Object> a = new java.util.ArrayList<>(List.of(status));
        if (afterDue != null) {
            q.append(" AND (sla_due_at, id) > (?, ?)");
            a.add(Timestamp.from(afterDue));
            a.add(afterId);
        }
        q.append(" ORDER BY sla_due_at, id LIMIT ?");
        a.add(limit);
        return jdbc.query(q.toString(), ClinicalInboxRepository::item, a.toArray());
    }

    /** Open -> answered, once: the row that is no longer open is a 409 for the second nurse. */
    boolean markAnswered(UUID id, UUID staff, UUID templateId) {
        return jdbc.update("UPDATE clinical_inbox_items SET status = 'answered', answered_by = ?, answered_at = now(), answered_template_id = ? WHERE id = ? AND status = 'open'",
                staff, templateId, id) == 1;
    }

    boolean markForwarded(UUID id, UUID doctor) {
        return jdbc.update("UPDATE clinical_inbox_items SET status = 'forwarded', forwarded_to = ?, forwarded_at = now(), forwarded_task_id = id WHERE id = ? AND status = 'open'",
                doctor, id) == 1;
    }

    /** Open items past their SLA that were not flagged yet; flagged in the same statement so a second run finds none. */
    List<UUID> flagBreached() {
        return jdbc.query("UPDATE clinical_inbox_items SET sla_breached_at = now() WHERE status = 'open' AND sla_breached_at IS NULL AND sla_due_at < now() RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class));
    }

    Rules rules(UUID tenant) {
        return jdbc.query("SELECT keywords, urgent_keywords, post_procedure_days, sla_minutes, urgent_sla_minutes FROM clinical_inbox_rules WHERE tenant_id = ?", (rs, i) ->
                new Rules(strings(rs.getArray(1)), strings(rs.getArray(2)), rs.getInt(3), rs.getInt(4), rs.getInt(5)), tenant).stream().findFirst().orElse(Rules.DEFAULTS);
    }

    void saveRules(UUID tenant, Rules r, UUID staff) {
        jdbc.update("""
                INSERT INTO clinical_inbox_rules (tenant_id, keywords, urgent_keywords, post_procedure_days, sla_minutes, urgent_sla_minutes, updated_by)
                VALUES (?, ?::text[], ?::text[], ?, ?, ?, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET keywords = EXCLUDED.keywords, urgent_keywords = EXCLUDED.urgent_keywords,
                  post_procedure_days = EXCLUDED.post_procedure_days, sla_minutes = EXCLUDED.sla_minutes,
                  urgent_sla_minutes = EXCLUDED.urgent_sla_minutes, updated_by = EXCLUDED.updated_by, updated_at = now()""",
                tenant, pg(r.keywords()), pg(r.urgentKeywords()), r.postProcedureDays(), r.slaMinutes(), r.urgentSlaMinutes(), staff);
    }

    private static List<String> strings(Array a) throws java.sql.SQLException {
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }

    /** Postgres array literal; words are validated to letters, digits, spaces and hyphens before they reach here. */
    private static String pg(List<String> words) {
        return "{" + String.join(",", words.stream().map(w -> "\"" + w + "\"").toList()) + "}";
    }
}
