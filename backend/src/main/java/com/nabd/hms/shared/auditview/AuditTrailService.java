package com.nabd.hms.shared.auditview;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.AuditService;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-040: the Owner's audit screen. One search over every write (audit_log) and every read (phi_read_log) of the caller's clinic,
 * a per-patient access history, and an audited CSV export. Searching the audit trail is itself audited (identifiers and filter
 * values only). The tenant is bound from the caller's token at transaction start (no TenantContext.set here).
 */
@Service
@Transactional
public class AuditTrailService {

    static final int MAX_EXPORT_ROWS = 10_000;
    static final int MAX_EXPORTS_PER_HOUR = 10;
    private static final Duration DEFAULT_WINDOW = Duration.ofDays(30);

    /** The filters of one search or export, as the caller sent them. */
    public record Filters(UUID patientId, UUID actorId, String kind, String action, Instant from, Instant to) {
    }

    private final AuditTrailRepository repo;
    private final AuditService audit;
    private final ClinicClock clock;
    private final ObjectMapper json;
    private final com.nabd.hms.shared.phiread.PhiReadRecorder phiReads;

    AuditTrailService(AuditTrailRepository repo, AuditService audit, ClinicClock clock, ObjectMapper json, com.nabd.hms.shared.phiread.PhiReadRecorder phiReads) {
        this.phiReads = phiReads;
        this.repo = repo;
        this.audit = audit;
        this.clock = clock;
        this.json = json;
    }

    record Page(List<AuditTrailRepository.Row> rows, String nextCursor) {
    }

    @Transactional
    Page search(Jwt caller, Filters f, String cursor, int limit, String ip) {
        Page page = page(tenant(caller), f, cursor, limit);
        if (cursor == null || cursor.isBlank()) { // one audit row per search, not per scrolled page
            audit.record(tenant(caller), "staff", actor(caller), caller.getClaimAsString("staffName"), caller.getClaimAsString("roleName"), ip,
                    "audit.searched", "audit_log", null, null, filterMap(resolve(tenant(caller), f)));
        }
        return page;
    }

    @Transactional
    Page patientHistory(Jwt caller, UUID patientId, Instant from, Instant to, String cursor, int limit, String ip) {
        UUID tenant = tenant(caller);
        if (!repo.patientExists(tenant, patientId)) {
            throw ApiException.notFound();
        }
        Page page = page(tenant, new Filters(patientId, null, "all", null, from, to), cursor, limit);
        if (cursor == null || cursor.isBlank()) {
            audit.record(tenant, "staff", actor(caller), caller.getClaimAsString("staffName"), caller.getClaimAsString("roleName"), ip,
                    "audit.patient_history_viewed", "patient", patientId, null, filterMap(resolve(tenant, new Filters(patientId, null, "all", null, from, to))));
        }
        return page;
    }

    @Transactional
    UUID export(Jwt caller, Filters f, String format, String ip) {
        if (format != null && !format.equals("csv")) {
            throw bad("format must be csv.");
        }
        UUID tenant = tenant(caller);
        if (repo.exportsLastHour(tenant) >= MAX_EXPORTS_PER_HOUR) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate-limited", "Too many exports", "Up to " + MAX_EXPORTS_PER_HOUR + " audit exports an hour. Try again later.");
        }
        Filters r = resolve(tenant, f);
        List<AuditTrailRepository.Row> rows = repo.search(query(tenant, r, null), MAX_EXPORT_ROWS + 1);
        if (rows.size() > MAX_EXPORT_ROWS) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "too-many-rows", "Too many rows", "An export holds up to " + MAX_EXPORT_ROWS + " rows. Narrow the dates or filters.",
                    Map.of("code", "TOO_MANY_ROWS"));
        }
        UUID id = repo.insertExport(tenant, actor(caller), toJson(filterMap(r)), rows.size(), AuditCsv.render(rows));
        phiReads.recordRead(AuditCsv.patientIds(rows), "audit_export", id); // PLT-039: one Read row set for every patient in the file
        Map<String, Object> after = new LinkedHashMap<>(filterMap(r));
        after.put("rows", rows.size());
        audit.record(tenant, "staff", actor(caller), caller.getClaimAsString("staffName"), caller.getClaimAsString("roleName"), ip,
                "audit.exported", "audit_export", id, null, after);
        return id;
    }

    /** Only the staff member who made the export reads it, and only for one hour; anyone else gets a 404. */
    @Transactional
    AuditTrailRepository.Export download(Jwt caller, UUID id, String ip) {
        UUID tenant = tenant(caller);
        AuditTrailRepository.Export e = repo.export(tenant, actor(caller), id).orElseThrow(ApiException::notFound);
        if (e.expired() || e.csv() == null) {
            throw new ApiException(HttpStatus.GONE, "export-expired", "Export expired", "This export is no longer available. Make a new one.");
        }
        audit.record(tenant, "staff", actor(caller), caller.getClaimAsString("staffName"), caller.getClaimAsString("roleName"), ip,
                "audit.export_downloaded", "audit_export", id, null, Map.of("rows", e.rowCount()));
        return e;
    }

    private Page page(UUID tenant, Filters f, String cursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw bad("limit is 1 to 100.");
        }
        List<AuditTrailRepository.Row> rows = repo.search(query(tenant, resolve(tenant, f), cursor), limit + 1);
        String next = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            AuditTrailRepository.Row last = rows.get(limit - 1);
            next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.at() + "|" + last.kind() + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
        }
        return new Page(rows, next);
    }

    /** Defaults the window (the last 30 days) and enforces 13 months at most; kind to all. */
    private Filters resolve(UUID tenant, Filters f) {
        String kind = f.kind() == null ? "all" : f.kind();
        if (!List.of("all", "write", "read").contains(kind)) {
            throw bad("kind is write, read or all.");
        }
        Instant to = f.to() == null ? clock.now() : f.to();
        Instant from = f.from() == null ? to.minus(DEFAULT_WINDOW) : f.from();
        if (!from.isBefore(to)) {
            throw bad("from must be before to.");
        }
        if (to.isAfter(from.atZone(clock.zone(tenant)).plusMonths(13).toInstant())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "range-too-large", "Range too large", "Pick a period of 13 months or less.", Map.of("code", "RANGE_TOO_LARGE"));
        }
        String action = f.action() == null || f.action().isBlank() ? null : f.action().strip();
        if (action != null && action.length() > 100) {
            throw bad("action is too long.");
        }
        return new Filters(f.patientId(), f.actorId(), kind, action, from, to);
    }

    private AuditTrailRepository.Query query(UUID tenant, Filters r, String cursor) {
        Instant at = null;
        String kind = null;
        Long id = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] p = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", 3);
                at = Instant.parse(p[0]);
                kind = p[1];
                id = Long.parseLong(p[2]);
                if (!kind.equals("write") && !kind.equals("read")) {
                    throw new IllegalArgumentException();
                }
            } catch (RuntimeException e) {
                throw bad("Invalid cursor.");
            }
        }
        boolean isRead = "read".equals(r.action());
        return new AuditTrailRepository.Query(tenant, r.patientId(), r.actorId(), !r.kind().equals("read") && !isRead,
                !r.kind().equals("write") && (r.action() == null || isRead), r.action() == null || isRead ? null : r.action(), r.from(), r.to(), at, kind, id);
    }

    private static Map<String, Object> filterMap(Filters r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("patientId", r.patientId() == null ? null : r.patientId().toString());
        m.put("actorId", r.actorId() == null ? null : r.actorId().toString());
        m.put("kind", r.kind());
        m.put("action", r.action());
        m.put("from", r.from().toString());
        m.put("to", r.to().toString());
        return m;
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static UUID tenant(Jwt j) {
        return UUID.fromString(j.getClaimAsString("tenantId"));
    }

    private static UUID actor(Jwt j) {
        return UUID.fromString(j.getSubject());
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
