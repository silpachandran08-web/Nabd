package com.nabd.hms.platform.incident;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.platform.PlatformAudit;
import com.nabd.hms.platform.ticket.TicketPhiRedactor;
import io.swagger.v3.oas.annotations.media.Schema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PLT-051: the DPO's breach case workflow. A case opens from an operator (POST) or from a security alert (audit-chain verify failure),
 * starts its CERT-In (6 h) and DPDP Board (72 h) clocks at detection, pages the DPO, logs every notification (regulator, clinic owner,
 * patients) with channel and template version, and closes with a root cause. Clinics only confirm facts; they never see a case.
 * Drill cases run the same flow but send nothing. Everything stored is redacted of phone numbers, emails, IDs and MRNs first (no PHI).
 * Not @Transactional as a class: each write is one short own transaction so the SMTP calls (IncidentMailer) never sit inside one.
 */
@Service
public class IncidentService {

    private static final Logger log = LoggerFactory.getLogger(IncidentService.class);
    static final Set<String> SEVERITIES = Set.of("low", "medium", "high", "critical");

    @Schema(name = "Plt051IncidentOpened")
    public record Opened(UUID caseId, Instant certInDueAt, Instant dpdpDueAt) {
    }

    @Schema(name = "Plt051IncidentClock")
    public record ClockView(String key, Instant dueAt, String state, Instant metAt) {
    }

    @Schema(name = "Plt051IncidentEvent")
    public record EventView(long id, Instant at, UUID actor, String kind, Map<String, Object> detail) {
    }

    @Schema(name = "Plt051IncidentSummary")
    public record Summary(UUID id, String region, String severity, String category, String status, boolean drill, Instant detectedAt,
                          int affectedTenantCount, List<ClockView> clocks) {
    }

    @Schema(name = "Plt051IncidentDetail")
    public record Detail(UUID id, String region, String severity, String category, String summary, String status, boolean drill, String source,
                         Instant detectedAt, List<UUID> affectedTenantIds, Integer affectedRecordsEstimate, List<ClockView> clocks,
                         String rootCause, Instant closedAt, List<EventView> timeline) {
    }

    @Schema(name = "Plt051IncidentNotified")
    public record Notified(long notificationId, String mode, int sent) {
    }

    @Schema(name = "Plt051DrillStatus")
    public record DrillStatus(UUID tenantId, Instant lastDrillAt) {
    }

    private record Row(UUID id, String region, String severity, String category, String summary, String status, boolean drill, String source,
                       Instant detectedAt, List<UUID> tenants, Integer estimate, Instant certIn, Instant dpdp, String rootCause, Instant closedAt) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformAudit audit;
    private final EventPublisher events;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final IncidentMailer mailer;
    private final DpoPager pager;
    private final TransactionTemplate own;
    private final com.nabd.hms.organization.api.RegionRules regions;

    IncidentService(JdbcTemplate jdbc, PlatformAudit audit, EventPublisher events, Clock clock, ObjectMapper mapper, IncidentMailer mailer,
                    DpoPager pager, PlatformTransactionManager txm, com.nabd.hms.organization.api.RegionRules regions) {
        this.regions = regions;
        this.jdbc = jdbc;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
        this.mapper = mapper;
        this.mailer = mailer;
        this.pager = pager;
        this.own = new TransactionTemplate(txm);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Opened open(String severity, String category, Instant detectedAt, String summary, List<UUID> tenantIds, String region,
                       Integer estimate, boolean drill, String source, UUID operator, String ip) {
        Instant now = clock.instant();
        if (!SEVERITIES.contains(severity)) {
            throw bad("INVALID_SEVERITY", "Severity must be low, medium, high or critical.");
        }
        if (detectedAt.isAfter(now.plus(Duration.ofMinutes(5)))) {
            throw bad("DETECTED_IN_FUTURE", "The detection time cannot be in the future.");
        }
        List<UUID> tenants = tenantIds == null ? List.of() : tenantIds.stream().distinct().toList();
        String market = marketOf(tenants, region);
        var rules = regions.region(market);
        Map<String, Instant> due = IncidentClocks.forRegion(rules.incidentCertHours(), rules.incidentBoardHours(), detectedAt);
        UUID id = UUID.randomUUID();
        String clean = TicketPhiRedactor.redact(summary).text();
        own.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO master.incident_cases (id, region, severity, category, summary, detected_at, declared_by, source, affected_tenant_ids, "
                            + "affected_records_estimate, cert_in_due_at, dpdp_due_at, market_clocks, drill) VALUES (?,?,?,?,?,?,?,?,?::uuid[],?,?,?,?::jsonb,?)",
                    id, market, severity, category, clean, Timestamp.from(detectedAt), operator, source, uuidArray(tenants), estimate,
                    ts(due.get(IncidentClocks.KEY_CERT_IN)), ts(due.get(IncidentClocks.KEY_DPDP)), json(isoMap(due)), drill);
            jdbc.update("INSERT INTO master.incident_events (case_id, actor, kind, detail) VALUES (?,?,'status',?::jsonb)", id, operator,
                    json(Map.of("status", "open", "drill", drill, "source", source)));
        });
        audit.record(null, operator, ip, "platform_incident.opened", "incident_case", id,
                Map.of("severity", severity, "category", category, "region", market, "tenantCount", tenants.size(), "drill", drill, "source", source));
        boolean queued = false;
        if (!tenants.isEmpty()) {
            try {
                own.executeWithoutResult(s -> events.publish(tenants.get(0), DomainEventType.PLATFORM_INCIDENT_OPENED, id,
                        Map.of("caseId", id, "severity", severity, "affectedTenantIds", tenants)));
                queued = true;
            } catch (RuntimeException e) {
                log.warn("incident {}: opened event not queued, paging directly ({})", id, e.getClass().getSimpleName()); // log-phi-ok: id and exception class name only
            }
        }
        if (!queued) {
            try {
                pager.page(id);
            } catch (RuntimeException e) {
                log.error("incident {}: DPO page failed ({})", id, e.getClass().getSimpleName()); // log-phi-ok: id and class only; the case stays open and visible on the console
            }
        }
        return new Opened(id, due.get(IncidentClocks.KEY_CERT_IN), due.get(IncidentClocks.KEY_DPDP));
    }

    /** Intake for a security alert: one open case per category and clinic, so a nightly repeat or an outbox retry never opens a second. Null when one exists. */
    public UUID openFromAlert(String category, String severity, Instant detectedAt, UUID tenantId, String summary) {
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM master.incident_cases WHERE source = 'alert' AND category = ? AND status <> 'closed' "
                + "AND ?::uuid = ANY(affected_tenant_ids)", Integer.class, category, tenantId);
        if (existing != null && existing > 0) {
            return null;
        }
        try {
            return open(severity, category, detectedAt, summary, List.of(tenantId), null, null, false, "alert", null, null).caseId();
        } catch (org.springframework.dao.DuplicateKeyException race) {
            return null; // a concurrent delivery won (V5531 partial unique index): one open alert case per category and clinic
        }
    }

    public Notified notify(UUID caseId, String recipientType, String channel, String templateId, List<UUID> tenantIds, UUID operator, String ip) {
        Row c = openCase(caseId);
        var t = IncidentTemplates.find(templateId).orElseThrow(() -> bad("UNKNOWN_TEMPLATE", "No such notification template."));
        if (!t.recipientType().equals(recipientType)) {
            throw bad("TEMPLATE_RECIPIENT_MISMATCH", "This template is for " + t.recipientType() + " notifications.");
        }
        if (!t.channels().contains(channel)) {
            throw bad("CHANNEL_NOT_ALLOWED", "This template cannot go out on that channel.");
        }
        List<UUID> targets = List.of();
        if (!"regulator".equals(recipientType)) {
            targets = tenantIds == null || tenantIds.isEmpty() ? c.tenants() : tenantIds.stream().distinct().toList();
            if (targets.isEmpty() || !new LinkedHashSet<>(c.tenants()).containsAll(targets)) {
                throw bad("TENANT_NOT_AFFECTED", "Every named clinic must be one of the case's affected clinics.");
            }
        }
        // a drill sends nothing; only the clinic owner email is sent by the platform (regulator forms and patient notices are filed by the DPO and logged here)
        boolean send = !c.drill() && "tenant".equals(recipientType) && "email".equals(channel);
        int sent = 0;
        if (send) {
            List<String> owners = jdbc.queryForList("SELECT DISTINCT o.email::text FROM tenants t JOIN brands b ON b.id = t.brand_id JOIN owners o ON o.id = b.owner_id "
                    + "WHERE t.id = ANY(?::uuid[]) AND o.status = 'active' ORDER BY 1", String.class, uuidArray(targets));
            sent = mailer.send(owners, "Nabd privacy incident notice for your clinic",
                    "Nabd Compliance Ops has opened a privacy incident (reference " + caseId.toString().substring(0, 8) + ") that may affect your clinic.\n"
                            + "We will contact you with the facts we hold and the next steps. Please confirm facts when we ask; Nabd runs the notification process.");
            if (sent == 0) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "notification-not-sent", "NOTIFICATION_NOT_SENT", "No clinic owner email was accepted; nothing was logged as sent.");
            }
        }
        String mode = c.drill() ? "simulated" : send ? "sent" : "recorded";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("recipientType", recipientType);
        detail.put("channel", channel);
        detail.put("templateId", t.id());
        detail.put("templateVersion", t.version());
        detail.put("mode", mode);
        detail.put("sent", sent);
        detail.put("tenantIds", targets);
        if (t.clock() != null) {
            detail.put("clock", t.clock());
        }
        boolean regulator = "regulator".equals(recipientType);
        long[] eventId = new long[1];
        own.executeWithoutResult(s -> {
            eventId[0] = jdbc.queryForObject("INSERT INTO master.incident_events (case_id, actor, kind, detail) VALUES (?,?,'notification',?::jsonb) RETURNING id",
                    Long.class, caseId, operator, json(detail));
            if (regulator) {
                jdbc.update("UPDATE master.incident_cases SET status = 'notified' WHERE id = ? AND status IN ('open', 'contained')", caseId);
            }
        });
        audit.record(null, operator, ip, "platform_incident.notified", "incident_case", caseId,
                Map.of("recipientType", recipientType, "channel", channel, "templateId", t.id(), "templateVersion", t.version(), "mode", mode));
        return new Notified(eventId[0], mode, sent);
    }

    public void contain(UUID caseId, UUID operator, String ip) {
        openCase(caseId);
        own.executeWithoutResult(s -> {
            jdbc.update("UPDATE master.incident_cases SET status = 'contained' WHERE id = ? AND status = 'open'", caseId);
            jdbc.update("INSERT INTO master.incident_events (case_id, actor, kind, detail) VALUES (?,?,'status',?::jsonb)", caseId, operator, json(Map.of("status", "contained")));
        });
        audit.record(null, operator, ip, "platform_incident.contained", "incident_case", caseId, Map.of());
    }

    public void note(UUID caseId, String text, UUID operator, String ip) {
        openCase(caseId);
        String clean = TicketPhiRedactor.redact(text).text();
        own.executeWithoutResult(s -> jdbc.update("INSERT INTO master.incident_events (case_id, actor, kind, detail) VALUES (?,?,'note',?::jsonb)",
                caseId, operator, json(Map.of("text", clean))));
        audit.record(null, operator, ip, "platform_incident.note_added", "incident_case", caseId, Map.of());
    }

    /** Closing is the DPO's alone (incidents:manage is also held by super_admin, who may run the case but not sign it off). */
    public void close(UUID caseId, String rootCause, List<String> actions, String operatorRole, UUID operator, String ip) {
        if (!"compliance_dpo".equals(operatorRole)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "FORBIDDEN", "Only the compliance DPO can close an incident case.");
        }
        Row c = openCase(caseId);
        String cause = TicketPhiRedactor.redact(rootCause).text();
        List<String> acts = actions == null ? List.of() : actions.stream().map(a -> TicketPhiRedactor.redact(a).text()).toList();
        Instant now = clock.instant();
        own.executeWithoutResult(s -> {
            jdbc.update("UPDATE master.incident_cases SET status = 'closed', root_cause = ?, closed_at = ? WHERE id = ?", cause, Timestamp.from(now), caseId);
            jdbc.update("INSERT INTO master.incident_events (case_id, actor, kind, detail) VALUES (?,?,'status',?::jsonb)", caseId, operator,
                    json(Map.of("status", "closed", "actions", acts, "drill", c.drill())));
        });
        audit.record(null, operator, ip, "platform_incident.closed", "incident_case", caseId, Map.of("drill", c.drill(), "actionCount", acts.size()));
    }

    public List<Summary> list() {
        Instant now = clock.instant();
        return jdbc.query(SELECT + " ORDER BY detected_at DESC LIMIT 100", (rs, i) -> map(rs), new Object[0]).stream()
                .map(r -> new Summary(r.id(), r.region(), r.severity(), r.category(), r.status(), r.drill(), r.detectedAt(), r.tenants().size(), clocks(r, now))).toList();
    }

    public Detail detail(UUID id) {
        Row r = find(id);
        List<EventView> timeline = jdbc.query("SELECT id, at, actor, kind, detail::text FROM master.incident_events WHERE case_id = ? ORDER BY id",
                (rs, i) -> new EventView(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getObject(3, UUID.class), rs.getString(4), parse(rs.getString(5))), id);
        return new Detail(r.id(), r.region(), r.severity(), r.category(), r.summary(), r.status(), r.drill(), r.source(), r.detectedAt(), r.tenants(),
                r.estimate(), clocks(r, clock.instant()), r.rootCause(), r.closedAt(), timeline);
    }

    /** The last closed drill per clinic: what a clinic's health card (PLT-050) shows as "last drill". */
    public List<DrillStatus> drillStatus() {
        return jdbc.query("SELECT t, max(closed_at) FROM master.incident_cases c, unnest(c.affected_tenant_ids) t WHERE c.drill AND c.status = 'closed' "
                + "GROUP BY t ORDER BY t", (rs, i) -> new DrillStatus(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant()));
    }

    // ---- internals ----

    private static final String SELECT = "SELECT id, region, severity, category, summary, status, drill, source, detected_at, affected_tenant_ids, "
            + "affected_records_estimate, cert_in_due_at, dpdp_due_at, root_cause, closed_at FROM master.incident_cases";

    private Row map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getBoolean(7),
                rs.getString(8), rs.getTimestamp(9).toInstant(), List.of((UUID[]) rs.getArray(10).getArray()), (Integer) rs.getObject(11),
                inst(rs.getTimestamp(12)), inst(rs.getTimestamp(13)), rs.getString(14), inst(rs.getTimestamp(15)));
    }

    private Row find(UUID id) {
        return jdbc.query(SELECT + " WHERE id = ?", (rs, i) -> map(rs), id).stream().findFirst().orElseThrow(() -> ApiException.notFound("No such incident case."));
    }

    private Row openCase(UUID id) {
        Row r = find(id);
        if ("closed".equals(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "case-closed", "CASE_CLOSED", "This incident case is closed.");
        }
        return r;
    }

    private List<ClockView> clocks(Row r, Instant now) {
        List<ClockView> out = new ArrayList<>();
        addClock(out, r, IncidentClocks.KEY_CERT_IN, r.certIn(), now);
        addClock(out, r, IncidentClocks.KEY_DPDP, r.dpdp(), now);
        return out;
    }

    private void addClock(List<ClockView> out, Row r, String key, Instant due, Instant now) {
        if (due == null) {
            return;
        }
        List<Timestamp> met = jdbc.queryForList("SELECT at FROM master.incident_events WHERE case_id = ? AND kind = 'notification' AND detail->>'clock' = ? "
                + "AND detail->>'mode' <> 'simulated' ORDER BY id LIMIT 1", Timestamp.class, r.id(), key);
        // a drill's regulator form is simulated but still stops that drill's own clock
        if (met.isEmpty() && r.drill()) {
            met = jdbc.queryForList("SELECT at FROM master.incident_events WHERE case_id = ? AND kind = 'notification' AND detail->>'clock' = ? ORDER BY id LIMIT 1",
                    Timestamp.class, r.id(), key);
        }
        Instant metAt = met.isEmpty() ? null : met.get(0).toInstant();
        out.add(new ClockView(key, due, IncidentClocks.state(r.detectedAt(), due, now, metAt), metAt));
    }

    private String marketOf(List<UUID> tenants, String region) {
        if (tenants.isEmpty()) {
            if (region == null) {
                throw bad("REGION_REQUIRED", "Name the region when no clinic is affected yet.");
            }
            return region;
        }
        List<String> regions = jdbc.queryForList("SELECT DISTINCT trim(region_code) FROM tenants WHERE id = ANY(?::uuid[])", String.class, uuidArray(tenants));
        Integer found = jdbc.queryForObject("SELECT count(*) FROM tenants WHERE id = ANY(?::uuid[])", Integer.class, uuidArray(tenants));
        if (found == null || found < tenants.size()) {
            throw bad("UNKNOWN_TENANT", "Every affected clinic must exist.");
        }
        if (regions.size() > 1) {
            throw bad("MIXED_REGIONS", "One case covers one region: open a case per region.");
        }
        if (region != null && !region.equals(regions.get(0))) {
            throw bad("REGION_MISMATCH", "The named region does not match the affected clinics.");
        }
        return regions.get(0);
    }

    private static ApiException bad(String code, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code.toLowerCase().replace('_', '-'), code, detail);
    }

    private static Instant inst(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Map<String, String> isoMap(Map<String, Instant> due) {
        Map<String, String> m = new LinkedHashMap<>();
        due.forEach((k, v) -> m.put(k, v.toString()));
        return m;
    }

    private static String uuidArray(List<UUID> ids) {
        return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalArgumentException("incident detail is not serializable", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String s) {
        try {
            JsonNode n = mapper.readTree(s);
            return mapper.convertValue(n, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
