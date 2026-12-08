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

/** IDC-059: SQL of abdm_hiu_requests and abdm_hiu_records (RLS: every statement runs in the caller's tenant transaction and also names app_tenant_id()). */
@Repository
class HiuStore {

    record Row(UUID id, UUID patientId, UUID requestedBy, String purposeCode, List<String> hiTypes, Instant from, Instant to, Instant expiry, String status, UUID pendingRequestId,
               String consentRequestId, String consentId, Instant grantedFrom, Instant grantedTo, Instant eraseAt, String transactionId, byte[] privateKey, String publicKey,
               String nonce, Instant keyExpiry, int attempts, String failureCode, Instant receivedAt, Instant recordsErasedAt, Instant createdAt) {
    }

    record Item(UUID id, UUID requestId, UUID patientId, String careContext, String resourceType, String title, Instant effectiveAt, String body, Instant eraseAt) {
    }

    private static final String COLS = "id, patient_id, requested_by, purpose_code, hi_types, date_from, date_to, expiry, status, pending_request_id, consent_request_id, consent_id, "
            + "granted_from, granted_to, erase_at, transaction_id, hiu_private_key, hiu_public_key, hiu_nonce, hiu_key_expiry, attempts, failure_code, received_at, records_erased_at, created_at";

    private final JdbcTemplate jdbc;

    HiuStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The clinic of a gateway callback (SECURITY DEFINER, ids only). kind: request | consent-request | transaction. */
    Optional<UUID> tenantFor(String kind, String ref) {
        return jdbc.queryForList("SELECT abdm_hiu_tenant_for(?, ?)", UUID.class, kind, ref).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    UUID insert(UUID patient, UUID by, String purpose, List<String> hiTypes, Instant from, Instant to, Instant expiry, Instant now) {
        return jdbc.queryForObject("INSERT INTO abdm_hiu_requests (tenant_id, patient_id, requested_by, purpose_code, hi_types, date_from, date_to, expiry, next_attempt_at) "
                + "VALUES (app_tenant_id(),?,?,?,?::text[],?,?,?,?) RETURNING id", UUID.class, patient, by, purpose, "{" + String.join(",", hiTypes) + "}", ts(from), ts(to), ts(expiry), ts(now));
    }

    Optional<Row> find(UUID id, boolean lock) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hiu_requests WHERE tenant_id = app_tenant_id() AND id = ?" + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), id).stream().findFirst();
    }

    Optional<Row> findByPending(UUID pending, boolean lock) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hiu_requests WHERE tenant_id = app_tenant_id() AND pending_request_id = ?" + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), pending).stream().findFirst();
    }

    Optional<Row> findByConsentRequest(String ref, boolean lock) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hiu_requests WHERE tenant_id = app_tenant_id() AND consent_request_id = ?" + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), ref).stream().findFirst();
    }

    Optional<Row> findByTransaction(String tx, boolean lock) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hiu_requests WHERE tenant_id = app_tenant_id() AND transaction_id = ?" + (lock ? " FOR UPDATE" : ""), (rs, i) -> row(rs), tx).stream().findFirst();
    }

    List<Row> list(UUID patient, int limit) {
        return jdbc.query("SELECT " + COLS + " FROM abdm_hiu_requests WHERE tenant_id = app_tenant_id() AND (?::uuid IS NULL OR patient_id = ?) ORDER BY created_at DESC, id DESC LIMIT ?",
                (rs, i) -> row(rs), patient, patient, limit);
    }

    /** Requests with a gateway call to make (QUEUED: consent; GRANTED: fetch; FETCHED: data request) that are due. */
    List<UUID> dueSend(Instant now, int limit) {
        return jdbc.queryForList("SELECT id FROM abdm_hiu_requests WHERE tenant_id = app_tenant_id() AND status IN ('QUEUED', 'GRANTED', 'FETCHED') AND next_attempt_at <= ? "
                + "ORDER BY next_attempt_at LIMIT ?", UUID.class, ts(now), limit);
    }

    /** One send attempt: only a due request, with a fresh REQUEST-ID; the next attempt is scheduled before any work, so a crash never retries at once. */
    Optional<Row> claim(UUID id, Instant now, Instant next) {
        return jdbc.query("UPDATE abdm_hiu_requests SET attempts = attempts + 1, next_attempt_at = ?, pending_request_id = gen_random_uuid(), updated_at = ? WHERE tenant_id = app_tenant_id() "
                + "AND id = ? AND status IN ('QUEUED', 'GRANTED', 'FETCHED') AND next_attempt_at <= ? RETURNING " + COLS, (rs, i) -> row(rs), ts(next), ts(now), id, ts(now)).stream().findFirst();
    }

    void keyMaterial(UUID id, byte[] sealedPrivate, String publicKey, String nonce, Instant keyExpiry) {
        jdbc.update("UPDATE abdm_hiu_requests SET hiu_private_key = ?, hiu_public_key = ?, hiu_nonce = ?, hiu_key_expiry = ? WHERE tenant_id = app_tenant_id() AND id = ?",
                sealedPrivate, publicKey, nonce, ts(keyExpiry), id);
    }

    void sent(UUID id, Instant at) {
        jdbc.update("UPDATE abdm_hiu_requests SET status = 'REQUESTED', updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND status = 'QUEUED'", ts(at), id);
    }

    boolean consentRequested(UUID pending, String consentRequestId, Instant at) {
        return jdbc.update("UPDATE abdm_hiu_requests SET consent_request_id = ?, status = 'REQUESTED', updated_at = ? WHERE tenant_id = app_tenant_id() AND pending_request_id = ? "
                + "AND status IN ('QUEUED', 'REQUESTED')", consentRequestId, ts(at), pending) == 1;
    }

    boolean granted(UUID id, String consentId, Instant at) {
        return jdbc.update("UPDATE abdm_hiu_requests SET status = 'GRANTED', consent_id = ?, next_attempt_at = ?, attempts = 0, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? "
                + "AND status IN ('QUEUED', 'REQUESTED')", consentId, ts(at), ts(at), id) == 1;
    }

    boolean fetched(UUID id, Instant from, Instant to, Instant eraseAt, Instant at) {
        return jdbc.update("UPDATE abdm_hiu_requests SET status = 'FETCHED', granted_from = ?, granted_to = ?, erase_at = ?, next_attempt_at = ?, attempts = 0, updated_at = ? "
                + "WHERE tenant_id = app_tenant_id() AND id = ? AND status = 'GRANTED'", ts(from), ts(to), ts(eraseAt), ts(at), ts(at), id) == 1;
    }

    boolean dataRequested(UUID id, String transactionId, Instant at) {
        return jdbc.update("UPDATE abdm_hiu_requests SET status = 'DATA_REQUESTED', transaction_id = ?, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND status = 'FETCHED'",
                transactionId, ts(at), id) == 1;
    }

    /** The data push is single-use: only DATA_REQUESTED becomes RECEIVED, and the one-time private key goes with it. */
    boolean received(UUID id, Instant at) {
        return jdbc.update("UPDATE abdm_hiu_requests SET status = 'RECEIVED', received_at = ?, hiu_private_key = NULL, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? "
                + "AND status = 'DATA_REQUESTED'", ts(at), ts(at), id) == 1;
    }

    /** Ends an open request (or, for revocation, a received one) in a terminal status; the one-time key is dropped. */
    boolean end(UUID id, String status, String failureCode, Instant at, boolean fromReceived) {
        return jdbc.update("UPDATE abdm_hiu_requests SET status = ?, failure_code = ?, hiu_private_key = NULL, updated_at = ? WHERE tenant_id = app_tenant_id() AND id = ? "
                + "AND status IN ('QUEUED', 'REQUESTED', 'GRANTED', 'FETCHED', 'DATA_REQUESTED'" + (fromReceived ? ", 'RECEIVED'" : "") + ")", status, failureCode, ts(at), id) == 1;
    }

    List<UUID> expireDue(Instant now) {
        return jdbc.queryForList("UPDATE abdm_hiu_requests SET status = 'EXPIRED', failure_code = 'request-expired', hiu_private_key = NULL, updated_at = ? WHERE tenant_id = app_tenant_id() "
                + "AND status IN ('QUEUED', 'REQUESTED', 'GRANTED', 'FETCHED', 'DATA_REQUESTED') AND expiry <= ? RETURNING id", UUID.class, ts(now), ts(now));
    }

    // ------------------------------------------------------------------ items

    void insertItem(UUID requestId, UUID patient, String careContext, String type, String title, Instant effective, String body, Instant eraseAt) {
        jdbc.update("INSERT INTO abdm_hiu_records (tenant_id, request_id, patient_id, care_context, resource_type, title, effective_at, body, erase_at) VALUES (app_tenant_id(),?,?,?,?,?,?,?::jsonb,?)",
                requestId, patient, careContext, type, title, ts(effective), body, ts(eraseAt));
    }

    List<Item> items(UUID requestId, Instant now) {
        return jdbc.query("SELECT id, request_id, patient_id, care_context, resource_type, title, effective_at, body::text AS body, erase_at FROM abdm_hiu_records "
                + "WHERE tenant_id = app_tenant_id() AND request_id = ? AND erase_at > ? ORDER BY effective_at DESC NULLS LAST, created_at, id",
                (rs, i) -> new Item(rs.getObject("id", UUID.class), rs.getObject("request_id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("care_context"),
                        rs.getString("resource_type"), rs.getString("title"), at(rs, "effective_at"), rs.getString("body"), at(rs, "erase_at")), requestId, ts(now));
    }

    /** Deletes the stored copies of one request (revocation) and notes it. */
    int eraseRequest(UUID requestId, Instant at) {
        int n = jdbc.update("DELETE FROM abdm_hiu_records WHERE tenant_id = app_tenant_id() AND request_id = ?", requestId);
        jdbc.update("UPDATE abdm_hiu_requests SET records_erased_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND records_erased_at IS NULL", ts(at), requestId);
        return n;
    }

    /** Deletes every copy whose time has come; returns the requests that lost items. */
    List<UUID> eraseDue(Instant now) {
        List<UUID> ids = jdbc.queryForList("DELETE FROM abdm_hiu_records WHERE tenant_id = app_tenant_id() AND erase_at <= ? RETURNING request_id", UUID.class, ts(now));
        List<UUID> distinct = ids.stream().distinct().toList();
        for (UUID id : distinct) {
            jdbc.update("UPDATE abdm_hiu_requests SET records_erased_at = ? WHERE tenant_id = app_tenant_id() AND id = ? AND records_erased_at IS NULL", ts(now), id);
        }
        return distinct;
    }

    boolean patientExists(UUID patient) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM patients WHERE tenant_id = app_tenant_id() AND id = ?)", Boolean.class, patient));
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant at(ResultSet rs, String c) throws SQLException {
        Timestamp t = rs.getTimestamp(c);
        return t == null ? null : t.toInstant();
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("requested_by", UUID.class), rs.getString("purpose_code"),
                Arrays.asList((String[]) rs.getArray("hi_types").getArray()), at(rs, "date_from"), at(rs, "date_to"), at(rs, "expiry"), rs.getString("status"),
                rs.getObject("pending_request_id", UUID.class), rs.getString("consent_request_id"), rs.getString("consent_id"), at(rs, "granted_from"), at(rs, "granted_to"),
                at(rs, "erase_at"), rs.getString("transaction_id"), rs.getBytes("hiu_private_key"), rs.getString("hiu_public_key"), rs.getString("hiu_nonce"), at(rs, "hiu_key_expiry"),
                rs.getInt("attempts"), rs.getString("failure_code"), at(rs, "received_at"), at(rs, "records_erased_at"), at(rs, "created_at"));
    }
}
