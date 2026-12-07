package com.nabd.hms.insurance.internal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** FIN-037: SQL of preauth_requests, preauth_events and payer_packages. Every statement names the tenant (RLS is the second lock). */
@Repository
class PreauthRepository {

    record Row(UUID id, UUID patientId, UUID visitId, UUID policyId, UUID payerId, String payerName, String payerKind, UUID parentId, String partner,
               String externalRef, String status, List<String> diagnosisCodes, List<PreauthClaimFhir.Procedure> procedures, String reason,
               long requestedMinor, Long approvedMinor, String currency, List<UUID> documentIds, String queryText, Instant slaDueAt, int attempts,
               Instant nextAttemptAt, String lastError, Instant decidedAt, Instant createdAt) {
    }

    record EventRow(UUID id, String kind, String message, List<UUID> documentIds, Long approvedMinor, UUID actorId, Instant createdAt) {
    }

    record PackageRow(UUID id, UUID payerId, String code, String name, long rateMinor) {
    }

    private static final String SELECT = "SELECT r.id, r.patient_id, r.visit_id, r.policy_id, r.payer_id, py.name AS payer_name, py.kind AS payer_kind, r.parent_id, " +
            "r.partner, r.external_ref, r.status, r.diagnosis_codes, r.procedures::text AS procedures, r.reason, r.requested_minor, r.approved_minor, r.currency, " +
            "r.document_ids, r.query_text, r.sla_due_at, r.attempts, r.next_attempt_at, r.last_error, r.decided_at, r.created_at " +
            "FROM preauth_requests r JOIN insurance_payers py ON py.id = r.payer_id ";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RowMapper<Row> row;

    PreauthRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.row = (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("visit_id", UUID.class),
                rs.getObject("policy_id", UUID.class), rs.getObject("payer_id", UUID.class), rs.getString("payer_name"), rs.getString("payer_kind"),
                rs.getObject("parent_id", UUID.class), rs.getString("partner"), rs.getString("external_ref"), rs.getString("status"),
                List.of((String[]) rs.getArray("diagnosis_codes").getArray()),
                json.readValue(rs.getString("procedures"), new TypeReference<List<PreauthClaimFhir.Procedure>>() { }), rs.getString("reason"),
                rs.getLong("requested_minor"), (Long) rs.getObject("approved_minor"), rs.getString("currency").trim(),
                List.of((UUID[]) rs.getArray("document_ids").getArray()), rs.getString("query_text"), instant(rs.getTimestamp("sla_due_at")),
                rs.getInt("attempts"), instant(rs.getTimestamp("next_attempt_at")), rs.getString("last_error"), instant(rs.getTimestamp("decided_at")),
                rs.getTimestamp("created_at").toInstant());
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    // ---------------------------------------------------------------- requests

    UUID insert(UUID tenantId, UUID patientId, UUID visitId, UUID policyId, UUID payerId, UUID parentId, List<String> diagnosisCodes,
                List<PreauthClaimFhir.Procedure> procedures, String reason, long requestedMinor, String currency, List<UUID> documentIds,
                Instant slaDueAt, Instant now, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO preauth_requests (tenant_id, patient_id, visit_id, policy_id, payer_id, parent_id, diagnosis_codes, procedures, " +
                        "reason, requested_minor, currency, document_ids, sla_due_at, next_attempt_at, created_by, created_at, updated_at) " +
                        "VALUES (?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, patientId, visitId, policyId, payerId, parentId, diagnosisCodes.toArray(String[]::new),
                json.writeValueAsString(procedures), reason, requestedMinor, currency, documentIds.toArray(UUID[]::new), ts(slaDueAt), ts(now),
                staffId, ts(now), ts(now));
    }

    Optional<Row> find(UUID tenantId, UUID id) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND r.id = ?", row, tenantId, id).stream().findFirst();
    }

    Optional<Row> findByRef(UUID tenantId, String partner, String externalRef) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND r.partner = ? AND r.external_ref = ? FOR UPDATE OF r", row, tenantId, partner, externalRef).stream().findFirst();
    }

    /** Newest first; at most 100. Any filter may be null. */
    List<Row> list(UUID tenantId, String status, UUID patientId, UUID visitId) {
        StringBuilder sql = new StringBuilder(SELECT + "WHERE r.tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenantId));
        if (status != null) {
            sql.append(" AND r.status = ?");
            args.add(status);
        }
        if (patientId != null) {
            sql.append(" AND r.patient_id = ?");
            args.add(patientId);
        }
        if (visitId != null) {
            sql.append(" AND r.visit_id = ?");
            args.add(visitId);
        }
        return jdbc.query(sql.append(" ORDER BY r.created_at DESC, r.id DESC LIMIT 100").toString(), row, args.toArray());
    }

    List<Row> children(UUID tenantId, UUID parentId) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND r.parent_id = ? ORDER BY r.created_at, r.id", row, tenantId, parentId);
    }

    /** Draft rows whose next attempt is due, locked for this transaction. */
    List<Row> lockDue(UUID tenantId, Instant now, int limit) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND r.status = 'draft' AND r.next_attempt_at <= ? ORDER BY r.next_attempt_at, r.id LIMIT ? FOR UPDATE OF r SKIP LOCKED",
                row, tenantId, ts(now), limit);
    }

    List<Row> lockPollDue(UUID tenantId, Instant now, int limit) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND r.status = 'submitted' AND r.next_poll_at <= ? ORDER BY r.next_poll_at, r.id LIMIT ? FOR UPDATE OF r SKIP LOCKED",
                row, tenantId, ts(now), limit);
    }

    Optional<Row> lock(UUID tenantId, UUID id) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND r.id = ? FOR UPDATE OF r", row, tenantId, id).stream().findFirst();
    }

    void scheduleRetry(UUID tenantId, UUID id, int attempts, Instant next, Instant now) {
        jdbc.update("UPDATE preauth_requests SET attempts = ?, next_attempt_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?", attempts, ts(next), ts(now), tenantId, id);
    }

    void schedulePoll(UUID tenantId, UUID id, Instant next, Instant now) {
        jdbc.update("UPDATE preauth_requests SET next_poll_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?", ts(next), ts(now), tenantId, id);
    }

    /** The partner accepted the request: status submitted, reference stored, first poll scheduled. Only from draft. */
    int submitted(UUID tenantId, UUID id, String partner, String externalRef, Instant pollAt, Instant now) {
        return jdbc.update("UPDATE preauth_requests SET status = 'submitted', partner = ?, external_ref = coalesce(external_ref, ?), attempts = 0, next_attempt_at = NULL, " +
                "next_poll_at = ?, last_error = NULL, query_text = NULL, updated_at = ? WHERE tenant_id = ? AND id = ? AND status = 'draft'", partner, externalRef, ts(pollAt), ts(now), tenantId, id);
    }

    void lastError(UUID tenantId, UUID id, String error, Instant now) {
        jdbc.update("UPDATE preauth_requests SET last_error = ?, updated_at = ? WHERE tenant_id = ? AND id = ? AND status = 'draft'", error, ts(now), tenantId, id);
    }

    /** nextAttempt null = the partner refused the payload: no more automatic retries, the desk sees the error. */
    void failed(UUID tenantId, UUID id, String error, Instant nextAttempt, Instant now) {
        jdbc.update("UPDATE preauth_requests SET last_error = ?, next_attempt_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ? AND status = 'draft'", error, ts(nextAttempt), ts(now), tenantId, id);
    }

    /** The insurer's outcome (or the desk's cancel). Only from {@code from}; returns 0 when the row moved on meanwhile. */
    int moveTo(UUID tenantId, UUID id, String from, String to, Long approvedMinor, String queryText, Instant decidedAt, Instant now) {
        return jdbc.update("UPDATE preauth_requests SET status = ?, approved_minor = coalesce(?, approved_minor), query_text = ?, decided_at = ?, next_attempt_at = NULL, next_poll_at = NULL, " +
                "updated_at = ? WHERE tenant_id = ? AND id = ? AND status = ?", to, approvedMinor, queryText, ts(decidedAt), ts(now), tenantId, id, from);
    }

    /** The desk answered a query: queued for resubmission (draft, external reference kept), documents added. */
    int requeueAfterQuery(UUID tenantId, UUID id, List<UUID> documentIds, Instant now) {
        return jdbc.update("UPDATE preauth_requests SET status = 'draft', attempts = 0, next_attempt_at = ?, next_poll_at = NULL, last_error = NULL, " +
                        "document_ids = ?, updated_at = ? WHERE tenant_id = ? AND id = ? AND status = 'queried'", ts(now), documentIds.toArray(UUID[]::new), ts(now), tenantId, id);
    }

    // ---------------------------------------------------------------- events

    /** Appends one event; false when {@code eventKey} was already stored for this request (a redelivered webhook). */
    boolean addEvent(UUID tenantId, UUID preauthId, String kind, String eventKey, String message, List<UUID> documentIds, Long approvedMinor, UUID actorId, Instant at) {
        return jdbc.update("INSERT INTO preauth_events (tenant_id, preauth_id, kind, event_key, message, document_ids, approved_minor, actor_id, created_at) " +
                        "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING", tenantId, preauthId, kind, eventKey, message,
                documentIds.toArray(UUID[]::new), approvedMinor, actorId, ts(at)) == 1;
    }

    /** Oldest first. */
    List<EventRow> events(UUID tenantId, UUID preauthId) {
        return jdbc.query("SELECT id, kind, message, document_ids, approved_minor, actor_id, created_at FROM preauth_events WHERE tenant_id = ? AND preauth_id = ? ORDER BY created_at, id",
                (rs, i) -> new EventRow(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("message"),
                        List.of((UUID[]) rs.getArray("document_ids").getArray()), (Long) rs.getObject("approved_minor"), rs.getObject("actor_id", UUID.class),
                        rs.getTimestamp("created_at").toInstant()), tenantId, preauthId);
    }

    // ---------------------------------------------------------------- cross-clinic reads (definers)

    Optional<UUID> tenantForRef(String partner, String externalRef) {
        return jdbc.queryForList("SELECT preauth_tenant_for_ref(?, ?)", UUID.class, partner, externalRef).stream().filter(java.util.Objects::nonNull).findFirst();
    }


    // ---------------------------------------------------------------- government-scheme packages

    List<PackageRow> packages(UUID tenantId, UUID payerId) {
        return jdbc.query("SELECT id, payer_id, code, name, rate_minor FROM payer_packages WHERE tenant_id = ? AND payer_id = ? ORDER BY lower(code)",
                (rs, i) -> new PackageRow(rs.getObject("id", UUID.class), rs.getObject("payer_id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getLong("rate_minor")),
                tenantId, payerId);
    }

    List<PackageRow> packagesByCode(UUID tenantId, UUID payerId, Collection<String> lowerCodes) {
        if (lowerCodes.isEmpty()) return List.of();
        return jdbc.query("SELECT id, payer_id, code, name, rate_minor FROM payer_packages WHERE tenant_id = ? AND payer_id = ? AND lower(code) = ANY (?)",
                (rs, i) -> new PackageRow(rs.getObject("id", UUID.class), rs.getObject("payer_id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getLong("rate_minor")),
                tenantId, payerId, lowerCodes.toArray(String[]::new));
    }

    UUID insertPackage(UUID tenantId, UUID payerId, String code, String name, long rateMinor, UUID staffId) {
        return jdbc.queryForObject("INSERT INTO payer_packages (tenant_id, payer_id, code, name, rate_minor, created_by) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, payerId, code, name, rateMinor, staffId);
    }
}
