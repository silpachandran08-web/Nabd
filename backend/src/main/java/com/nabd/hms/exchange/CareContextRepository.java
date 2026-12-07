package com.nabd.hms.exchange;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** IDC-057: SQL of the ABDM care contexts (abdm_care_contexts, abdm_link_requests: written only here). Every statement names tenant_id. */
@Repository
class CareContextRepository {

    /** A care context as offered to a patient: reference + the visit label. */
    record Offer(UUID id, UUID encounterId, String reference, String display) {
    }

    /** A care context claimed for linking. */
    record Claimed(UUID id, UUID patientId, UUID encounterId, String reference, String display, int attempts) {
    }

    /** Statuses a patient may still link by discovery (not in flight, not linked, not opted out). */
    private static final String OPEN = "('pending','failed','dead')";

    private final JdbcTemplate jdbc;

    CareContextRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** True when a row was inserted; (tenant, encounter) is unique, so a redelivered event adds nothing. */
    boolean insert(UUID tenant, UUID patient, UUID encounter, String display, String addressHash, String status, String reason, Instant now) {
        return jdbc.update("INSERT INTO abdm_care_contexts (tenant_id, patient_id, encounter_id, abha_address_hash, reference, display, link_status, last_error, next_attempt_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, encounter_id) DO NOTHING",
                tenant, patient, encounter, addressHash, encounter.toString(), display, status, reason, Timestamp.from(now)) > 0;
    }

    /** Rows whose 24 h window is over: dead (the alert is audited by the caller). Returns encounter ids. */
    List<UUID> expire(UUID tenant, Instant now, Instant createdBefore) {
        return jdbc.query("UPDATE abdm_care_contexts SET link_status = 'dead', updated_at = ? WHERE tenant_id = ? AND link_status IN ('pending','failed','sending') "
                        + "AND next_attempt_at <= ? AND created_at <= ? RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), Timestamp.from(now), tenant, Timestamp.from(now), Timestamp.from(createdBefore));
    }

    /** Takes the due rows for one worker: attempts + 1 and a lease before anyone else may take them again. */
    List<Claimed> claim(UUID tenant, Instant now, Instant leaseUntil, int limit) {
        return jdbc.query("UPDATE abdm_care_contexts s SET link_status = 'sending', attempts = s.attempts + 1, next_attempt_at = ?, updated_at = ? "
                        + "WHERE s.id IN (SELECT id FROM abdm_care_contexts WHERE tenant_id = ? AND link_status IN ('pending','failed','sending') AND next_attempt_at <= ? "
                        + "ORDER BY next_attempt_at, id LIMIT ? FOR UPDATE SKIP LOCKED) AND s.tenant_id = ? RETURNING s.id, s.patient_id, s.encounter_id, s.reference, s.display, s.attempts",
                (rs, i) -> new Claimed(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), rs.getInt(6)),
                Timestamp.from(leaseUntil), Timestamp.from(now), tenant, Timestamp.from(now), limit, tenant);
    }

    void markLinked(UUID tenant, UUID id, Instant now) {
        jdbc.update("UPDATE abdm_care_contexts SET link_status = 'linked', last_error = NULL, linked_at = COALESCE(linked_at, ?), updated_at = ? WHERE tenant_id = ? AND id = ?",
                Timestamp.from(now), Timestamp.from(now), tenant, id);
    }

    /** Back for a retry; the error is a short code, never message content. */
    void markFailed(UUID tenant, UUID id, String error, Instant retryAt, Instant now) {
        jdbc.update("UPDATE abdm_care_contexts SET link_status = 'failed', last_error = ?, next_attempt_at = ?, updated_at = ? WHERE tenant_id = ? AND id = ?",
                error, Timestamp.from(retryAt), Timestamp.from(now), tenant, id);
    }

    void markSkipped(UUID tenant, UUID id, String reason, Instant now) {
        jdbc.update("UPDATE abdm_care_contexts SET link_status = 'skipped', last_error = ?, updated_at = ? WHERE tenant_id = ? AND id = ?", reason, Timestamp.from(now), tenant, id);
    }

    /** The patient's care contexts a discovery or link may still offer. */
    List<Offer> offers(UUID tenant, UUID patient) {
        return jdbc.query("SELECT id, encounter_id, reference, display FROM abdm_care_contexts WHERE tenant_id = ? AND patient_id = ? AND link_status IN " + OPEN
                        + " ORDER BY created_at DESC, id LIMIT 100",
                (rs, i) -> new Offer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)), tenant, patient);
    }

    /** The offers among the given references (the patient's own, still open). */
    List<Offer> offersAmong(UUID tenant, UUID patient, String[] references) {
        return jdbc.query("SELECT id, encounter_id, reference, display FROM abdm_care_contexts WHERE tenant_id = ? AND patient_id = ? AND link_status IN " + OPEN
                        + " AND reference = ANY(?)",
                (rs, i) -> new Offer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)), tenant, patient, references);
    }

    /** Links the patient's open care contexts among the references; returns the ones linked now. */
    List<Offer> linkAmong(UUID tenant, UUID patient, String[] references, Instant now) {
        return jdbc.query("UPDATE abdm_care_contexts SET link_status = 'linked', last_error = NULL, linked_at = ?, updated_at = ? WHERE tenant_id = ? AND patient_id = ? "
                        + "AND link_status IN " + OPEN + " AND reference = ANY(?) RETURNING id, encounter_id, reference, display",
                (rs, i) -> new Offer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)),
                Timestamp.from(now), Timestamp.from(now), tenant, patient, references);
    }

    /** The link reference already issued for this gateway request id (a repeated init). */
    Optional<String> linkRefOf(UUID tenant, String requestId) {
        return jdbc.queryForList("SELECT link_ref FROM abdm_link_requests WHERE tenant_id = ? AND request_id = ?", String.class, tenant, requestId).stream().findFirst();
    }

    boolean insertLinkRequest(UUID tenant, String requestId, String linkRef, UUID patient, String[] references, Instant expires) {
        return jdbc.update("INSERT INTO abdm_link_requests (tenant_id, request_id, link_ref, patient_id, refs, expires_at) VALUES (?,?,?,?,?,?) ON CONFLICT (tenant_id, request_id) DO NOTHING",
                tenant, requestId, linkRef, patient, references, Timestamp.from(expires)) > 0;
    }

    /** Single use: the first caller gets the bound patient and references, every later one (or an expired reference) gets nothing. */
    Optional<LinkRequest> useLinkRequest(UUID tenant, String linkRef, Instant now) {
        return jdbc.query("UPDATE abdm_link_requests SET used_at = ? WHERE tenant_id = ? AND link_ref = ? AND used_at IS NULL AND expires_at > ? RETURNING patient_id, refs",
                (rs, i) -> new LinkRequest(rs.getObject(1, UUID.class), (String[]) rs.getArray(2).getArray()), Timestamp.from(now), tenant, linkRef, Timestamp.from(now))
                .stream().findFirst();
    }

    record LinkRequest(UUID patientId, String[] references) {
    }

    /** Counts per status and the newest link, for the owner's integration card. */
    Summary summary(UUID tenant) {
        return jdbc.queryForObject("SELECT count(*) FILTER (WHERE link_status = 'linked'), count(*) FILTER (WHERE link_status IN ('pending','sending','failed')), "
                        + "count(*) FILTER (WHERE link_status = 'dead'), count(*) FILTER (WHERE link_status = 'skipped'), max(linked_at) FROM abdm_care_contexts WHERE tenant_id = ?",
                (rs, i) -> new Summary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), tenant);
    }

    record Summary(long linked, long pending, long dead, long skipped, Instant lastLinkedAt) {
    }
}
