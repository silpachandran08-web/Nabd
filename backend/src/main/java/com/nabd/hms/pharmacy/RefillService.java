package com.nabd.hms.pharmacy;

import com.nabd.hms.clinical.api.SignedRxLines;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-031: refill reminders and refill requests. A reminder is due on (dispense date + days of supply - lead days) in the clinic's local
 * calendar; restricted schedule classes (pharmacy_schedule_rules.refill_self_serve_allowed = false) get the "visit with your prescription"
 * text and a request for them needs a pharmacist's approval before it can be packed. Messages are utility templates with the first name only
 * (no drug name) and go through the notification port, which honours consent and opt-out.
 * shortcut: the lead is the spec's default of 5 days for every clinic (no setting yet); upgrade when the clinic settings screen has it.
 */
@Service
public class RefillService {

    static final int LEAD_DAYS = 5;
    private static final Logger log = LoggerFactory.getLogger(RefillService.class);

    @io.swagger.v3.oas.annotations.media.Schema(name = "RefillRequest")
    public record Request(UUID id, UUID patientId, String patientName, UUID scheduleId, String status, boolean selfServe, UUID approvedBy, LocalDate dueOn, java.time.Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final NotificationPort notifications;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;

    RefillService(JdbcTemplate jdbc, TenantContext tenant, ClinicClock clock, NotificationPort notifications, EventPublisher events, AuditService audit,
                  ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.clock = clock;
        this.notifications = notifications;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
    }

    /** Called inside the dispense transaction: one schedule per prescription line of the dispense whose supply is longer than the lead. */
    void scheduleAfterDispense(UUID t, UUID dispenseId, UUID patientId, List<SignedRxLines.Line> lines) {
        LocalDate today = clock.today(t);
        for (SignedRxLines.Line l : lines) {
            jdbc.query("""
                    SELECT (array_agg(dl.id ORDER BY dl.id))[1] AS line_id, sum(dl.qty)::int AS qty,
                           COALESCE(bool_and(COALESCE(r.refill_self_serve_allowed, true)), true) AS self_serve
                    FROM dispense_lines dl
                    LEFT JOIN pharmacy_schedule_rules r ON r.schedule_class = dl.schedule_class_snapshot
                         AND r.market = (SELECT trim(region_code) FROM tenants WHERE id = ?)
                    WHERE dl.tenant_id = ? AND dl.dispense_id = ? AND dl.prescription_item_id = ?
                    HAVING count(*) > 0
                    """, rs -> {
                Integer days = RxQuantity.supplyDays(rs.getInt("qty"), l.dosage(), l.frequency(), l.sigPattern());
                if (days == null || days <= LEAD_DAYS) {
                    return;
                }
                jdbc.update("INSERT INTO refill_schedules (tenant_id, patient_id, dispense_line_id, due_on, self_serve) VALUES (?,?,?,?,?) " +
                        "ON CONFLICT (tenant_id, dispense_line_id) DO NOTHING", t, patientId, rs.getObject("line_id", UUID.class), today.plusDays(days - LEAD_DAYS),
                        rs.getBoolean("self_serve"));
            }, t, t, dispenseId, l.prescriptionItemId());
        }
    }

    /** One tenant's pass (the caller binds the tenant): asks the port for every reminder due today or earlier. Returns the number sent. */
    @Transactional
    public int remindDue() {
        UUID t = tenant.current();
        List<Map<String, Object>> due = jdbc.queryForList("SELECT id, patient_id, self_serve FROM refill_schedules WHERE tenant_id = ? AND status = 'scheduled' " +
                "AND due_on <= ? ORDER BY due_on, id LIMIT 200 FOR UPDATE SKIP LOCKED", t, clock.today(t));
        int sent = 0;
        for (Map<String, Object> d : due) {
            UUID id = (UUID) d.get("id"), patient = (UUID) d.get("patient_id");
            boolean selfServe = (Boolean) d.get("self_serve");
            NotificationPurpose purpose = selfServe ? NotificationPurpose.REFILL_REMINDER : NotificationPurpose.REFILL_VISIT_REMINDER;
            NotificationOutcome out = notifications.sendable(purpose, null) ? notifications.request(new NotificationRequest(purpose, "refill_schedule", id, patient,
                    null, null, List.of(firstName(t, patient)), null, null, null, "refill-due:" + id)) : null;
            if (out == null || out.duplicate() || !"requested".equalsIgnoreCase(out.status())) { // no template, no consent or opted out
                jdbc.update("UPDATE refill_schedules SET status = 'skipped' WHERE tenant_id = ? AND id = ?", t, id);
                log.info("refill reminder {} skipped (no template, no consent or opted out)", id); // ids only, never PHI
                continue;
            }
            jdbc.update("UPDATE refill_schedules SET status = 'sent', sent_at = now() WHERE tenant_id = ? AND id = ?", t, id);
            events.publish(t, DomainEventType.PHARMACY_REFILL_DUE, id, Map.of("tenantId", t, "patientRef", patient, "scheduleId", id, "selfServe", selfServe));
            sent++;
        }
        return sent;
    }

    /** A patient's (or, for a call at the desk, the pharmacist's) "refill please" against a schedule; asked twice it returns the first request. */
    @Transactional
    public Request request(UUID scheduleId) {
        UUID t = tenant.current();
        Map<String, Object> s = jdbc.queryForList("SELECT patient_id, status FROM refill_schedules WHERE tenant_id = ? AND id = ? FOR UPDATE", t, scheduleId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("The refill reminder was not found."));
        if ("cancelled".equals(s.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "refill-cancelled", "Refill cancelled", "This refill reminder was cancelled.");
        }
        jdbc.update("INSERT INTO refill_requests (tenant_id, patient_id, source_schedule_id) VALUES (?,?,?) ON CONFLICT (tenant_id, source_schedule_id) DO NOTHING",
                t, s.get("patient_id"), scheduleId);
        jdbc.update("UPDATE refill_schedules SET status = 'requested' WHERE tenant_id = ? AND id = ?", t, scheduleId);
        return byClause("r.source_schedule_id = ?", scheduleId).orElseThrow();
    }

    /**
     * PHL-015 AC (refill): the patient's "Refill please" tap on a reminder. Only a self-serve schedule that was reminded (status sent) is
     * asked for; a restricted class has no tap by design, and a tap with nothing to refill is ignored (no error to the patient).
     * Returns true when a request now exists. The caller has bound the clinic.
     */
    @Transactional
    public boolean requestFromTap(UUID patientId) {
        UUID t = tenant.current();
        return jdbc.queryForList("SELECT id FROM refill_schedules WHERE tenant_id = ? AND patient_id = ? AND status = 'sent' AND self_serve " +
                        "ORDER BY sent_at DESC, id DESC LIMIT 1 FOR UPDATE", UUID.class, t, patientId).stream().findFirst()
                .map(id -> { request(id); return true; }).orElse(false);
    }

    @Transactional(readOnly = true)
    public List<Request> list(String status) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND (?::text IS NULL OR r.status = ?) ORDER BY r.created_at DESC, r.id DESC LIMIT 100",
                (rs, i) -> map(rs), tenant.current(), status, status);
    }

    @Transactional
    public Request approve(UUID staffId, String ip, UUID id) {
        UUID t = tenant.current();
        Request r = lock(t, id);
        if ("requested".equals(r.status())) {
            jdbc.update("UPDATE refill_requests SET status = 'approved', approved_by = ? WHERE tenant_id = ? AND id = ?", staffId, t, id);
            audit(t, staffId, ip, "pharmacy.refill.approved", id);
        } else if (!"approved".equals(r.status())) {
            throw conflict(r);
        }
        return byClause("r.id = ?", id).orElseThrow();
    }

    /** Idempotent: a packed request answers 200 again and does not message twice. */
    @Transactional
    public Request packed(UUID staffId, String ip, UUID id) {
        UUID t = tenant.current();
        Request r = lock(t, id);
        if ("packed".equals(r.status()) || "collected".equals(r.status())) {
            return r;
        }
        if ("declined".equals(r.status())) {
            throw conflict(r);
        }
        if (!r.selfServe() && !"approved".equals(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "approval-required", "Approval required", "A pharmacist must approve this refill before it is packed.");
        }
        jdbc.update("UPDATE refill_requests SET status = 'packed', packed_at = now() WHERE tenant_id = ? AND id = ?", t, id);
        audit(t, staffId, ip, "pharmacy.refill.packed", id);
        // a patient who opted out is simply not told; the request is packed either way
        if (notifications.sendable(NotificationPurpose.REFILL_READY, null)) {
            notifications.request(new NotificationRequest(NotificationPurpose.REFILL_READY, "refill_request", id, r.patientId(), null, null,
                    List.of(firstName(t, r.patientId())), null, null, null, "refill-ready:" + id));
        }
        return byClause("r.id = ?", id).orElseThrow();
    }

    private static final String SELECT = "SELECT r.id, r.patient_id, p.name AS patient_name, r.source_schedule_id, r.status, s.self_serve, r.approved_by, s.due_on, r.created_at " +
            "FROM refill_requests r JOIN refill_schedules s ON s.tenant_id = r.tenant_id AND s.id = r.source_schedule_id " +
            "LEFT JOIN patients p ON p.tenant_id = r.tenant_id AND p.id = r.patient_id ";

    private Request lock(UUID t, UUID id) {
        jdbc.queryForList("SELECT 1 FROM refill_requests WHERE tenant_id = ? AND id = ? FOR UPDATE", t, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("The refill request was not found."));
        return byClause("r.id = ?", id).orElseThrow();
    }

    private java.util.Optional<Request> byClause(String clause, UUID arg) {
        return jdbc.query(SELECT + "WHERE r.tenant_id = ? AND " + clause, (rs, i) -> map(rs), tenant.current(), arg).stream().findFirst();
    }

    private static Request map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Request(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getString("patient_name"), rs.getObject("source_schedule_id", UUID.class), rs.getString("status"),
                rs.getBoolean("self_serve"), rs.getObject("approved_by", UUID.class), rs.getObject("due_on", LocalDate.class), rs.getTimestamp("created_at").toInstant());
    }

    private static ApiException conflict(Request r) {
        return new ApiException(HttpStatus.CONFLICT, "refill-state", "Not possible now", "This refill request is " + r.status() + ".");
    }

    private void audit(UUID t, UUID staffId, String ip, String action, UUID id) {
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound("The requested staff member was not found."));
        audit.record(t, "staff", staffId, a.name(), a.role(), ip, action, "refill_request", id, null, Map.of());
    }

    private String firstName(UUID t, UUID patientId) {
        String name = jdbc.query("SELECT name FROM patients WHERE tenant_id = ? AND id = ?", (rs, i) -> rs.getString(1), t, patientId).stream().findFirst().orElse("");
        return name.isBlank() ? "" : name.trim().split("\\s+")[0];
    }
}
