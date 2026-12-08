package com.nabd.hms.exchange.abdm;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** IDC-058: SQL of abdm_hi_requests (RLS: every statement runs in the caller's tenant transaction and also names app_tenant_id()). */
@Repository
class HiRequests {

    record Row(UUID id, String transactionId, String consentRef, UUID artefactId, UUID patientId, List<String> hiTypes, Instant from, Instant to, String dataPushUrl,
               String hiuPublicKey, String hiuNonce, Instant hiuKeyExpiry, String status, Instant reviewDueAt, Instant escalateAt, Instant escalatedAt, UUID decidedBy,
               Instant decidedAt, int attempts, boolean accessLogged, Instant pushedAt, String failureCode, Instant createdAt) {
    }

    private static final String COLS = "id, transaction_id, consent_ref, artefact_id, patient_id, hi_types, date_from, date_to, data_push_url, hiu_public_key, hiu_nonce, "
            + "hiu_key_expiry, status, review_due_at, escalate_at, escalated_at, decided_by, decided_at, attempts, access_logged, pushed_at, failure_code, created_at";

    private final JdbcTemplate jdbc;

    HiRequests(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Row> byTransaction(String transactionId) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hi_requests WHERE tenant_id = app_tenant_id() AND transaction_id = ?", (rs, i) -> row(rs), transactionId).stream().findFirst();
    }

    /** IN3-D1: a patient who opted out of health-information exchange (hie_opt_outs, same module as the other HIE paths) is never served, even on a valid consent. */
    boolean optedOut(UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM hie_opt_outs WHERE tenant_id = app_tenant_id() AND patient_id = ?)", Boolean.class, patientId));
    }

    Optional<Row> find(UUID id, boolean lock) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hi_requests WHERE tenant_id = app_tenant_id() AND id = ?" + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), id).stream().findFirst();
    }

    List<Row> list(String status, int limit) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hi_requests WHERE tenant_id = app_tenant_id() AND (?::text IS NULL OR status = ?) ORDER BY created_at DESC, id DESC LIMIT ?",
                (rs, i) -> row(rs), status, status, limit);
    }

    UUID insert(String transactionId, String consentRef, UUID artefactId, UUID patientId, List<String> hiTypes, Instant from, Instant to, String url, String key, String nonce,
                Instant keyExpiry, Instant reviewDue, Instant escalateAt) {
        return jdbc.queryForObject("INSERT INTO abdm_hi_requests (tenant_id, transaction_id, consent_ref, artefact_id, patient_id, hi_types, date_from, date_to, data_push_url, "
                        + "hiu_public_key, hiu_nonce, hiu_key_expiry, status, review_due_at, escalate_at) VALUES (app_tenant_id(),?,?,?,?,?::text[],?,?,?,?,?,?,'AWAITING_REVIEW',?,?) RETURNING id",
                UUID.class, transactionId, consentRef, artefactId, patientId, "{" + String.join(",", hiTypes) + "}", ts(from), ts(to), url, key, nonce, ts(keyExpiry), ts(reviewDue), ts(escalateAt));
    }

    /** The state change of a decision: only from an open review state, so a second release or a release after a deny changes nothing. */
    boolean decide(UUID id, String status, UUID by, Instant at) {
        return jdbc.update("UPDATE abdm_hi_requests SET status = ?, decided_by = ?, decided_at = ?, next_attempt_at = CASE WHEN ?::text = 'RELEASED' THEN ?::timestamptz ELSE NULL END, updated_at = ? "
                        + "WHERE tenant_id = app_tenant_id() AND id = ? AND status IN ('AWAITING_REVIEW', 'ESCALATED')", status, by, ts(at), status, ts(at), ts(at), id) == 1;
    }

    List<UUID> escalateDue(Instant now) {
        return jdbc.queryForList("UPDATE abdm_hi_requests SET status = 'ESCALATED', escalated_at = ?, updated_at = ? WHERE tenant_id = app_tenant_id() AND status = 'AWAITING_REVIEW' "
                + "AND escalate_at <= ? AND review_due_at > ? RETURNING id", UUID.class, ts(now), ts(now), ts(now), ts(now));
    }

    List<UUID> timeoutDue(Instant now) {
        return jdbc.queryForList("UPDATE abdm_hi_requests SET status = 'TIMED_OUT', failure_code = 'review-timeout', updated_at = ? WHERE tenant_id = app_tenant_id() "
                + "AND status IN ('AWAITING_REVIEW', 'ESCALATED') AND review_due_at <= ? RETURNING id", UUID.class, ts(now), ts(now));
    }

    /** Takes one push attempt: RELEASED and due only; the next attempt is scheduled by the caller's backoff before any work, so a crash never retries at once. */
    Optional<Row> claim(UUID id, Instant now, Instant next) {
        return jdbc.query("UPDATE abdm_hi_requests SET attempts = attempts + 1, next_attempt_at = ?, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND status = 'RELEASED' "
                + "AND (next_attempt_at IS NULL OR next_attempt_at <= ?) RETURNING " + COLS, (rs, i) -> row(rs), ts(next), ts(now), id, ts(now)).stream().findFirst();
    }

    List<UUID> duePush(Instant now, int limit) {
        return jdbc.queryForList("SELECT id FROM abdm_hi_requests WHERE tenant_id = app_tenant_id() AND status = 'RELEASED' AND (next_attempt_at IS NULL OR next_attempt_at <= ?) "
                + "ORDER BY next_attempt_at NULLS FIRST LIMIT ?", UUID.class, ts(now), limit);
    }

    void accessLogged(UUID id) {
        jdbc.update("UPDATE abdm_hi_requests SET access_logged = true WHERE tenant_id = app_tenant_id() AND id = ?", id);
    }

    void pushed(UUID id, Instant at) {
        jdbc.update("UPDATE abdm_hi_requests SET status = 'PUSHED', pushed_at = ?, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND status = 'RELEASED'", ts(at), ts(at), id);
    }

    void fail(UUID id, String code, Instant at) {
        jdbc.update("UPDATE abdm_hi_requests SET status = 'FAILED', failure_code = ?, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND status IN ('AWAITING_REVIEW', 'ESCALATED', 'RELEASED')",
                code, ts(at), id);
    }

    /** ABDM closed the consent: every request still open for it ends (the review queue never offers one whose consent is gone). */
    List<UUID> failOpenForConsent(String consentRef, Instant at) {
        return jdbc.queryForList("UPDATE abdm_hi_requests SET status = 'FAILED', failure_code = 'consent-ended', updated_at = ? WHERE tenant_id = app_tenant_id() AND consent_ref = ? "
                + "AND status IN ('AWAITING_REVIEW', 'ESCALATED', 'RELEASED') RETURNING id", UUID.class, ts(at), consentRef);
    }

    List<Row> toNotify(int limit) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hi_requests WHERE tenant_id = app_tenant_id() AND notified_at IS NULL AND status IN ('PUSHED', 'DENIED', 'FAILED', 'TIMED_OUT') "
                + "ORDER BY updated_at LIMIT ?", (rs, i) -> row(rs), limit);
    }

    void notified(UUID id, Instant at) {
        jdbc.update("UPDATE abdm_hi_requests SET notified_at = ? WHERE tenant_id = app_tenant_id() AND id = ?", ts(at), id);
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant at(ResultSet rs, String c) throws SQLException {
        Timestamp t = rs.getTimestamp(c);
        return t == null ? null : t.toInstant();
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("transaction_id"), rs.getString("consent_ref"), rs.getObject("artefact_id", UUID.class),
                rs.getObject("patient_id", UUID.class), Arrays.asList((String[]) rs.getArray("hi_types").getArray()), at(rs, "date_from"), at(rs, "date_to"),
                rs.getString("data_push_url"), rs.getString("hiu_public_key"), rs.getString("hiu_nonce"), at(rs, "hiu_key_expiry"), rs.getString("status"),
                at(rs, "review_due_at"), at(rs, "escalate_at"), at(rs, "escalated_at"), rs.getObject("decided_by", UUID.class), at(rs, "decided_at"),
                rs.getInt("attempts"), rs.getBoolean("access_logged"), at(rs, "pushed_at"), rs.getString("failure_code"), at(rs, "created_at"));
    }
}
