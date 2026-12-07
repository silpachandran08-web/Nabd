package com.nabd.hms.shared.phiread;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

@Repository
class PhiReadRepository {

    record Alert(UUID id, UUID actorId, int distinctPatients, int windowMinutes, java.time.Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final java.time.Clock clock;

    PhiReadRepository(JdbcTemplate jdbc, java.time.Clock clock) {
        this.clock = clock;
        this.jdbc = jdbc;
    }

    /** One multi-row-batched INSERT for all patients of one request. */
    void insert(PhiReadRecorder.Read r, List<UUID> patients) {
        Timestamp at = new Timestamp(r.readAtMillis());
        jdbc.batchUpdate("""
                INSERT INTO phi_read_log (tenant_id, read_at, actor_type, actor_id, session_id, patient_id, resource_type, resource_id,
                                          endpoint, purpose_code, break_glass_grant_id, ip, request_id, policy_version, decision, policy_ids)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?::inet,?,?,?,?)""", patients, 100, (ps, p) -> {
            ps.setObject(1, r.tenantId());
            ps.setTimestamp(2, at);
            ps.setString(3, r.actorId() == null ? "system" : "staff"); // PLT-039: no actor id = a signed-URL read
            ps.setObject(4, r.actorId());
            ps.setObject(5, r.sessionId());
            ps.setObject(6, p);
            ps.setString(7, r.resourceType());
            ps.setObject(8, r.resourceId());
            ps.setString(9, r.endpoint());
            ps.setString(10, r.purpose());
            ps.setObject(11, r.breakGlassGrantId());
            ps.setString(12, r.ip());
            ps.setString(13, r.requestId());
            ps.setString(14, r.policyVersion());
            ps.setString(15, r.decision());
            ps.setArray(16, r.policyIds() == null ? null : ps.getConnection().createArrayOf("text", r.policyIds().toArray()));
        });
    }

    /** PLT-041: one secure-link open. purpose treatment stands for "the clinic's own document shown to its patient"; the link is the actor. */
    void insertLinkOpen(LinkOpenLog.Open o, String resourceType, String deviceFamily, String ip, long atMillis) {
        jdbc.update("""
                INSERT INTO phi_read_log (tenant_id, read_at, actor_type, actor_id, patient_id, resource_type, resource_id, purpose_code, ip, request_id, outcome, device_family)
                VALUES (?,?,'patient_link',?,?,?,?,'treatment',?::inet,?,?,?)""",
                o.tenantId(), new Timestamp(atMillis), o.linkId(), o.patientId(), resourceType, o.resourceId(), ip, o.requestId(), o.outcome().code(), deviceFamily);
    }

    /** PLT-041: newest link opens of the bound tenant, optionally one patient's. */
    List<LinkOpenController.Item> linkOpens(UUID patientId, int limit) {
        return jdbc.query("""
                SELECT id, read_at, actor_id, patient_id, resource_type, resource_id, outcome, device_family, host(ip) AS ip FROM phi_read_log
                WHERE tenant_id = app_tenant_id() AND actor_type = 'patient_link' AND (?::uuid IS NULL OR patient_id = ?::uuid)
                ORDER BY read_at DESC, id DESC LIMIT ?""",
                (rs, i) -> new LinkOpenController.Item(rs.getLong("id"), rs.getTimestamp("read_at").toInstant(), rs.getObject("actor_id", UUID.class),
                        rs.getObject("patient_id", UUID.class), rs.getString("resource_type"), rs.getObject("resource_id", UUID.class), rs.getString("outcome"),
                        rs.getString("device_family"), rs.getString("ip")), patientId, patientId, limit);
    }

    /** The visit's patient, for endpoints keyed by queue entry whose body does not name the patient. */
    List<UUID> queueEntryPatient(UUID tenantId, UUID queueEntryId) {
        return jdbc.queryForList("SELECT patient_id FROM queue_entries WHERE tenant_id = ? AND id = ?", UUID.class, tenantId, queueEntryId);
    }

    int distinctPatientsLastHour(UUID tenantId, UUID actorId) {
        Integer n = jdbc.queryForObject("""
                SELECT count(DISTINCT patient_id) FROM phi_read_log
                WHERE tenant_id = ? AND actor_id = ? AND read_at > now() - interval '1 hour' AND resource_type NOT LIKE '%\\_list'""",
                Integer.class, tenantId, actorId);
        return n == null ? 0 : n;
    }

    /** true when this is the actor's first alert in the current clock hour. */
    boolean insertAlert(UUID tenantId, UUID actorId, int distinctPatients, int windowMinutes) {
        return jdbc.update("""
                INSERT INTO phi_read_volume_alerts (tenant_id, actor_id, distinct_patients, window_minutes, hour_bucket)
                VALUES (?,?,?,?, date_trunc('hour', now())) ON CONFLICT (tenant_id, actor_id, hour_bucket) DO NOTHING""",
                tenantId, actorId, distinctPatients, windowMinutes) == 1;
    }

    List<Alert> alerts(UUID tenantId) {
        return jdbc.query("SELECT id, actor_id, distinct_patients, window_minutes, created_at FROM phi_read_volume_alerts " +
                        "WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 50",
                (rs, i) -> new Alert(rs.getObject("id", UUID.class), rs.getObject("actor_id", UUID.class), rs.getInt("distinct_patients"),
                        rs.getInt("window_minutes"), rs.getTimestamp("created_at").toInstant()), tenantId);
    }

    int seal() {
        Integer n = jdbc.queryForObject("SELECT seal_phi_read_batches()", Integer.class);
        return n == null ? 0 : n;
    }

    void ensurePartitions() {
        // partitions are UTC days; the injected Clock is UTC (ClockConfig), so this is today's UTC date
        jdbc.queryForObject("SELECT phi_read_log_ensure_partitions(?, 2)", Integer.class, java.sql.Date.valueOf(java.time.LocalDate.now(clock)));
    }
}
