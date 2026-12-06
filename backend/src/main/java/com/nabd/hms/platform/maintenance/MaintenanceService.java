package com.nabd.hms.platform.maintenance;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.platform.PlatformAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-060: schedule a planned maintenance window for regions or named clinics, validated per clinic against its market's night hours
 * and the 24 h notice, and tell every affected clinic: one platform.maintenance.scheduled.v1 per clinic (WhatsApp to the owners by
 * MaintenanceScheduledNotifier; the in-app notice and the staff banner read {@link #noticesFor}).
 * shortcut: the fan-out is one loop of one transaction per clinic after the window row is committed; a clinic whose event fails
 * is logged and left out of notifiedTenants (the window and the in-app notice still exist). Move to a retrying job past a few hundred clinics.
 */
@Service
public class MaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceService.class);

    public record ScheduleResult(UUID windowId, int notifiedTenants) {
    }

    public record WindowRow(UUID id, List<String> regions, int tenantCount, Instant startsAt, Instant endsAt, String reason, String status) {
    }

    /** phase: announced (owners only, until the last hour), imminent (everyone, last hour), in_progress. */
    public record Notice(UUID windowId, Instant startsAt, Instant endsAt, String phase) {
    }

    private record Tenant(UUID id, String region, ZoneId zone) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformAudit audit;
    private final EventPublisher events;
    private final TenantContext tenantContext;
    private final Clock clock;
    private final TransactionTemplate own;

    MaintenanceService(JdbcTemplate jdbc, PlatformAudit audit, EventPublisher events, TenantContext tenantContext, Clock clock,
                       PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.events = events;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.own = new TransactionTemplate(txm);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public ScheduleResult schedule(List<String> regions, List<UUID> tenantIds, Instant startsAt, Instant endsAt, String reason,
                                   UUID operator, String ip) {
        List<Tenant> tenants = affected(regions, tenantIds);
        if (tenants.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "no-affected-tenants", "NO_AFFECTED_TENANTS", "No clinic matches these regions.");
        }
        Instant now = clock.instant();
        for (Tenant t : tenants) {
            MaintenanceRules.validate(t.region(), t.zone(), startsAt, endsAt, now);
        }
        UUID id = UUID.randomUUID();
        List<UUID> ids = tenants.stream().map(Tenant::id).toList();
        own.executeWithoutResult(s -> jdbc.update("INSERT INTO master.maintenance_windows (id, regions, tenant_ids, starts_at, ends_at, reason, created_by) " +
                        "VALUES (?, ?::text[], ?::uuid[], ?, ?, ?, ?)", id, array(regions), array(ids),
                Timestamp.from(startsAt), Timestamp.from(endsAt), reason, operator));
        audit.record(null, operator, ip, "platform_maintenance.scheduled", "maintenance_window", id,
                Map.of("regions", regions, "tenantCount", ids.size(), "startsAt", startsAt.toString(), "endsAt", endsAt.toString(), "reason", reason));
        int notified = 0;
        for (Tenant t : tenants) {
            try {
                own.executeWithoutResult(s -> events.publish(t.id(), DomainEventType.PLATFORM_MAINTENANCE_SCHEDULED, id,
                        Map.of("windowId", id, "tenantIds", List.of(t.id()), "startsAt", startsAt.toString(), "endsAt", endsAt.toString())));
                notified++;
            } catch (RuntimeException e) {
                log.warn("maintenance window {}: no event for tenant {}: {}", id, t.id(), e.getMessage());
            }
        }
        return new ScheduleResult(id, notified);
    }

    @Transactional(readOnly = true)
    public List<WindowRow> list(int limit) {
        return jdbc.query("SELECT id, regions, cardinality(tenant_ids), starts_at, ends_at, reason, status FROM master.maintenance_windows " +
                        "ORDER BY starts_at DESC LIMIT ?",
                (rs, i) -> new WindowRow(rs.getObject(1, UUID.class), List.of((String[]) rs.getArray(2).getArray()), rs.getInt(3),
                        rs.getTimestamp(4).toInstant(), rs.getTimestamp(5).toInstant(), rs.getString(6), rs.getString(7)), limit);
    }

    /** The calling clinic's upcoming or running windows. An owner sees one from the moment it is scheduled; other staff from 1 h before it starts. */
    @Transactional(readOnly = true)
    public List<Notice> noticesFor(boolean owner) {
        UUID tenant = tenantContext.current();
        Instant now = clock.instant();
        return jdbc.query("SELECT id, starts_at, ends_at FROM master.maintenance_windows WHERE status = 'scheduled' AND ? = ANY(tenant_ids) " +
                        "AND ends_at > ? ORDER BY starts_at LIMIT 20",
                (rs, i) -> {
                    Instant start = rs.getTimestamp(2).toInstant();
                    String phase = !now.isBefore(start) ? "in_progress" : !now.isBefore(start.minus(MaintenanceRules.STAFF_BANNER)) ? "imminent" : "announced";
                    return new Notice(rs.getObject(1, UUID.class), start, rs.getTimestamp(3).toInstant(), phase);
                }, tenant, Timestamp.from(now)).stream().filter(n -> owner || !n.phase().equals("announced")).toList();
    }

    private List<Tenant> affected(List<String> regions, List<UUID> tenantIds) {
        List<Tenant> found = jdbc.query("SELECT id, region_code, timezone FROM tenants WHERE region_code = ANY(?::text[]) " +
                        "AND status NOT IN ('provisioning', 'offboarded') AND (?::uuid[] IS NULL OR id = ANY(?::uuid[])) ORDER BY id",
                (rs, i) -> new Tenant(rs.getObject(1, UUID.class), rs.getString(2).trim(), ZoneId.of(rs.getString(3))),
                array(regions), tenantIds == null || tenantIds.isEmpty() ? null : array(tenantIds), tenantIds == null || tenantIds.isEmpty() ? null : array(tenantIds));
        if (tenantIds != null && !tenantIds.isEmpty() && found.size() < tenantIds.stream().distinct().count()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "tenant-not-in-region", "TENANT_NOT_IN_REGION",
                    "Every named clinic must exist, be live and belong to one of the listed regions.");
        }
        return found;
    }

    private static String array(List<?> values) {
        return "{" + String.join(",", values.stream().map(String::valueOf).toList()) + "}";
    }
}
