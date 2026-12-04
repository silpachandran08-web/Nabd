package com.nabd.hms.shared.auditview;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PLT-040: audit_log (writes) and phi_read_log (reads) searched together, newest first, keyset-paged on (at, kind, id). Tenant by RLS and by predicate. */
@Repository
class AuditTrailRepository {

    record Row(Instant at, String kind, long id, UUID actorId, String actorName, String actorRole, String action, String resourceType,
               UUID resourceId, UUID patientId, String patientName, String purpose, String ip) {
    }

    /** What a search asks for; the service has validated it. cursor* are null on the first page. */
    record Query(UUID tenantId, UUID patientId, UUID actorId, boolean writes, boolean reads, String action, Instant from, Instant to,
                 Instant cursorAt, String cursorKind, Long cursorId) {
    }

    private static final String UUID_RE = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";

    private final JdbcTemplate jdbc;

    AuditTrailRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Row> search(Query q, int limit) {
        List<Object> args = new ArrayList<>();
        List<String> branches = new ArrayList<>();
        if (q.writes()) {
            branches.add(writes(q, args, limit));
        }
        if (q.reads()) {
            branches.add(reads(q, args, limit));
        }
        if (branches.isEmpty()) {
            return List.of();
        }
        args.add(limit);
        String sql = "SELECT * FROM ((" + String.join(") UNION ALL (", branches) + ")) u ORDER BY at DESC, kind DESC, id DESC LIMIT ?";
        return jdbc.query(sql, (rs, i) -> new Row(rs.getTimestamp("at").toInstant(), rs.getString("kind"), rs.getLong("id"),
                rs.getObject("actor_id", UUID.class), rs.getString("actor_name"), rs.getString("actor_role"), rs.getString("action"),
                rs.getString("resource_type"), rs.getObject("resource_id", UUID.class), rs.getObject("patient_id", UUID.class),
                rs.getString("patient_name"), rs.getString("purpose"), rs.getString("ip")), args.toArray());
    }

    private String writes(Query q, List<Object> args, int limit) {
        String patientExpr = "CASE WHEN a.entity_type = 'patient' THEN a.entity_id WHEN COALESCE(a.after->>'patientId', a.before->>'patientId') ~ '" + UUID_RE
                + "' THEN COALESCE(a.after->>'patientId', a.before->>'patientId')::uuid END";
        StringBuilder sb = new StringBuilder("SELECT a.created_at AS at, 'write'::text AS kind, a.id AS id, a.actor_id, a.actor_name, a.actor_role, a.action, "
                + "a.entity_type AS resource_type, a.entity_id AS resource_id, " + patientExpr + " AS patient_id, "
                + "(SELECT p.name FROM patients p WHERE p.tenant_id = a.tenant_id AND p.id = (" + patientExpr + ")) AS patient_name, "
                + "NULL::text AS purpose, host(a.ip_address) AS ip FROM audit_log a WHERE a.tenant_id = ? AND a.created_at >= ? AND a.created_at < ?");
        args.add(q.tenantId());
        args.add(Timestamp.from(q.from()));
        args.add(Timestamp.from(q.to()));
        if (q.patientId() != null) {
            sb.append(" AND ((a.entity_type = 'patient' AND a.entity_id = ?) OR COALESCE(a.after->>'patientId', a.before->>'patientId') = ?)");
            args.add(q.patientId());
            args.add(q.patientId().toString());
        }
        if (q.actorId() != null) {
            sb.append(" AND a.actor_id = ?");
            args.add(q.actorId());
        }
        if (q.action() != null) {
            sb.append(" AND a.action = ?");
            args.add(q.action());
        }
        if (q.cursorAt() != null) {
            sb.append(" AND (a.created_at, 'write'::text, a.id) < (?, ?, ?)");
            args.add(Timestamp.from(q.cursorAt()));
            args.add(q.cursorKind());
            args.add(q.cursorId());
        }
        return sb.append(" ORDER BY a.created_at DESC, a.id DESC LIMIT ").append(limit).toString();
    }

    private String reads(Query q, List<Object> args, int limit) {
        StringBuilder sb = new StringBuilder("SELECT r.read_at AS at, 'read'::text AS kind, r.id AS id, r.actor_id, "
                + "CASE WHEN r.actor_type = 'staff' THEN s.name WHEN r.actor_type = 'patient_link' THEN 'Patient link' ELSE r.actor_type END AS actor_name, "
                + "COALESCE(ro.name, CASE WHEN r.actor_type = 'patient_link' THEN 'Patient' END) AS actor_role, 'read'::text AS action, "
                + "r.resource_type, r.resource_id, r.patient_id, p.name AS patient_name, r.purpose_code AS purpose, host(r.ip) AS ip "
                + "FROM phi_read_log r LEFT JOIN staff s ON r.actor_type = 'staff' AND s.tenant_id = r.tenant_id AND s.id = r.actor_id "
                + "LEFT JOIN roles ro ON ro.id = s.role_id LEFT JOIN patients p ON p.tenant_id = r.tenant_id AND p.id = r.patient_id "
                + "WHERE r.tenant_id = ? AND r.read_at >= ? AND r.read_at < ?");
        args.add(q.tenantId());
        args.add(Timestamp.from(q.from()));
        args.add(Timestamp.from(q.to()));
        if (q.patientId() != null) {
            sb.append(" AND r.patient_id = ?");
            args.add(q.patientId());
        }
        if (q.actorId() != null) {
            sb.append(" AND r.actor_id = ?");
            args.add(q.actorId());
        }
        if (q.cursorAt() != null) {
            sb.append(" AND (r.read_at, 'read'::text, r.id) < (?, ?, ?)");
            args.add(Timestamp.from(q.cursorAt()));
            args.add(q.cursorKind());
            args.add(q.cursorId());
        }
        return sb.append(" ORDER BY r.read_at DESC, r.id DESC LIMIT ").append(limit).toString();
    }

    boolean patientExists(UUID tenantId, UUID patientId) {
        return !jdbc.queryForList("SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?", tenantId, patientId).isEmpty();
    }

    UUID insertExport(UUID tenantId, UUID by, String filtersJson, int rowCount, String csv) {
        jdbc.update("UPDATE audit_exports SET csv = NULL WHERE tenant_id = ? AND csv IS NOT NULL AND expires_at < now()", tenantId);
        return jdbc.queryForObject("INSERT INTO audit_exports (tenant_id, requested_by, filters, row_count, csv, expires_at) "
                + "VALUES (?, ?, ?::jsonb, ?, ?, now() + interval '1 hour') RETURNING id", UUID.class, tenantId, by, filtersJson, rowCount, csv);
    }

    int exportsLastHour(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM audit_exports WHERE tenant_id = ? AND created_at > now() - interval '1 hour'", Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    record Export(UUID id, int rowCount, String csv, Instant createdAt, Instant expiresAt, boolean expired) {
    }

    Optional<Export> export(UUID tenantId, UUID by, UUID id) {
        return jdbc.query("SELECT id, row_count, csv, created_at, expires_at, expires_at < now() AS expired FROM audit_exports "
                        + "WHERE tenant_id = ? AND requested_by = ? AND id = ?",
                (rs, i) -> new Export(rs.getObject("id", UUID.class), rs.getInt("row_count"), rs.getString("csv"),
                        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("expires_at").toInstant(), rs.getBoolean("expired")),
                tenantId, by, id).stream().findFirst();
    }
}
