package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.PatientDataExporter;
import com.nabd.hms.shared.PatientDataExporter.Erasure;
import com.nabd.hms.shared.PatientDataExporter.Table;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * PLT-048: executes an erasure request as a saga, never as one big delete.
 * <ol>
 * <li>{@link #approve}: the owner (permission, step-up that names this request, recorded once) schedules it at least 48 hours ahead and the
 * requester is told at once. The 48 hours are also a CHECK on dsr_requests, so no code path can store an earlier time.</li>
 * <li>{@link #begin} / {@link #runStep}: once the time has come (the worker passes the clinic clock's now), each module's tables are
 * handled in that module's own transaction together with its erasure_steps row. A failing module stays 'failed' with the exception
 * class, retries after a back-off, and the request stays 'in_progress': nothing is ever shown as completed early.</li>
 * <li>{@link #finish}: one final transaction checks every module step and re-counts what should be gone, then does the patient module
 * (withdraw consents, de-identify the patient row), queues the confirmation (the phone is read before it is removed) and completes the request.</li>
 * </ol>
 * What each table gets (delete, retain with a class, de-identify) is declared next to the module's export registry
 * ({@link PatientDataExporter.Table#erasure()}); a table without a decision is never touched. Retained data stays, restricted, for the market's
 * period in erasure_retention_rules. A legal hold stops everything and the requester is told. Logs, audit rows and events carry ids,
 * data-class names and counts only.
 */
@Service
public class ErasureService {

    static final Duration NOTICE = Duration.ofHours(48);
    /** The step-up token must name this request: "erasure-approve:" + request id. */
    public static final String STEP_UP_TARGET = "erasure-approve:";
    /** The patient module runs last, inside {@link #finish}. */
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ErasureService.class);
    static final String LAST_MODULE = "patient";
    static final String HOLD = "LEGAL_HOLD";
    private static final Pattern IDENT = Pattern.compile("[a-z_][a-z0-9_]*");
    private static final Set<String> APPROVABLE = Set.of("received", "verifying", "extended");
    private static final Map<String, String> CLASS_LABEL = Map.of("clinical", "clinical records", "tax", "invoices and tax records",
            "audit", "access and audit logs", "consent", "consent records");

    @Schema(name = "ErasureApproved")
    public record Approved(Instant scheduledFor) {
    }

    /** A refusal is an outcome so its audit row commits; the controller turns it into the 409 afterwards. */
    public record Result(Approved approved, String refusal) {
        public Approved orThrow() {
            if (refusal == null) {
                return approved;
            }
            throw new ApiException(HttpStatus.CONFLICT, "legal-hold", "Legal hold", "A legal hold stops this erasure. The patient has been told.", Map.of("code", HOLD));
        }
    }

    @Schema(name = "ErasureTableRow")
    public record Row(String module, String table, String action, String dataClass, long rows) {
    }

    @Schema(name = "ErasureRetention")
    public record Retention(String dataClass, Integer years, String basis) {
    }

    @Schema(name = "ErasureStep")
    public record StepView(String module, String status, int attempts, String lastError) {
    }

    @Schema(name = "ErasurePreview")
    public record Preview(UUID requestId, UUID patientId, String status, Instant approvedAt, Instant scheduledFor, Instant noticeSentAt, String blockedReason,
                          List<Row> tables, List<Retention> retention, List<StepView> steps) {
    }

    /** What {@link #begin} hands the worker: the modules to run now (pending, or failed and past their back-off). */
    public record Plan(UUID requestId, List<String> modules) {
    }

    /** The module whose re-count after the run still found rows: the worker marks that step failed so it runs again. */
    static final class StepFailure extends RuntimeException {
        final String module;

        StepFailure(String module) {
            super("verification: rows left in module " + module, null, false, false);
            this.module = module;
        }
    }

    private record Req(UUID id, UUID patientId, UUID requesterId, String status, String type, Instant approvedAt, Instant executeAt, Instant noticeAt, boolean authorised,
                       String blocked, Instant holdNotifiedAt) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final NotificationPort notifications;
    private final DsrService requests;
    private final List<PatientDataExporter> exporters;

    ErasureService(JdbcTemplate jdbc, TenantContext tenantContext, ClinicClock clock, AuditService audit, ActorDirectory actors, EventPublisher events,
                   NotificationPort notifications, DsrService requests, List<PatientDataExporter> exporters) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.notifications = notifications;
        this.requests = requests;
        this.exporters = exporters.stream().sorted(Comparator.comparing((PatientDataExporter e) -> LAST_MODULE.equals(e.module())).thenComparing(PatientDataExporter::module)).toList();
    }

    // ---------------------------------------------------------------- approval (owner, step-up)

    @Transactional
    public Result approve(UUID staffId, String ip, UUID requestId, UUID stepUpId, String note) {
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(ApiException::notFound);
        Req r = lock(tenant, requestId);
        if (!"erasure".equals(r.type()) || !APPROVABLE.contains(r.status()) || r.approvedAt() != null || !patientIs(tenant, r.patientId(), "active")) {
            throw invalidState();
        }
        if (onHold(tenant, r.patientId())) {
            holdOutcome(tenant, r, "staff", staffId, actor.name(), actor.role(), ip);
            return new Result(null, HOLD);
        }
        Contact contact = contact(tenant, r.requesterId());
        if (contact.phone().isBlank()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "no-mobile", "No mobile number",
                    "The person who asked has no mobile number on file, so the 48-hour notice cannot be sent. Add one first.", Map.of("code", "NO_MOBILE"));
        }
        String language = language(NotificationPurpose.ERASURE_NOTICE, contact.language());
        if (!notifications.sendable(NotificationPurpose.ERASURE_NOTICE, language)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "template-not-sendable", "Notice template not available",
                    "The erasure notice template is not approved yet, so the notice cannot be sent.", Map.of("code", "TEMPLATE_NOT_SENDABLE"));
        }
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        Instant executeAt = now.plus(NOTICE);
        int changed;
        try {
            changed = jdbc.update("UPDATE dsr_requests SET status = 'awaiting_notice', erasure_approved_at = ?, erasure_approved_by = ?, erasure_note = ?, erasure_execute_at = ?, "
                            + "erasure_notice_at = ?, erasure_step_up_id = ?, erasure_blocked_reason = NULL, erasure_hold_notified_at = NULL "
                            + "WHERE tenant_id = ? AND id = ? AND type = 'erasure' AND status IN ('received', 'verifying', 'extended') AND erasure_approved_at IS NULL",
                    Timestamp.from(now), staffId, note == null || note.isBlank() ? null : note.trim(), Timestamp.from(executeAt), Timestamp.from(now), stepUpId, tenant, requestId);
        } catch (DuplicateKeyException e) { // uq_dsr_requests_erasure_step_up: a confirmation is good for one approval
            throw new ApiException(HttpStatus.FORBIDDEN, "step-up-required", "Step-up verification required", "This confirmation was already used; confirm again.",
                    Map.of("code", "STEP_UP_REQUIRED"));
        }
        if (changed != 1) {
            throw invalidState();
        }
        notifications.request(new NotificationRequest(NotificationPurpose.ERASURE_NOTICE, "dsr_request", requestId, null, contact.phone(), language,
                List.of(executeAt.atZone(clock.zone(tenant)).toLocalDate().toString()), null, null, null, "erasure-notice:" + requestId));
        requests.step(tenant, requestId, "staff", staffId, "erasure_approved", "scheduled; patient notified");
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("executeAt", executeAt.toString());
        after.put("noteGiven", note != null && !note.isBlank());
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "dsr.erasure_approved", "dsr_request", requestId, null, after);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", requestId);
        data.put("executeAt", executeAt.toString());
        events.publish(tenant, DomainEventType.PATIENT_ERASURE_SCHEDULED, requestId, data);
        return new Result(new Approved(executeAt), null);
    }

    // ---------------------------------------------------------------- retention (PLT-049)

    /**
     * Starts the same saga for a patient whose retention clock ran out: a desk-channel erasure request that is already "approved" by the
     * retention policy (erasure_origin = 'retention'), with the same 48-hour notice. No step-up exists for it; everything else
     * (hold re-check at execution, per-module steps, verification) is shared. Returns a code: scheduled, held, open_request, no_mobile, template.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String scheduleRetention(UUID patientId, Instant now) {
        UUID tenant = tenantContext.current();
        if (!patientIs(tenant, patientId, "active")) {
            return "open_request";
        }
        if (onHold(tenant, patientId)) {
            return "held";
        }
        if (!jdbc.queryForList("SELECT 1 FROM dsr_requests WHERE tenant_id = ? AND patient_id = ? AND type = 'erasure' AND status NOT IN ('completed', 'rejected')", tenant, patientId).isEmpty()) {
            return "open_request";
        }
        Contact contact = contact(tenant, patientId);
        if (contact.phone().isBlank()) {
            return "no_mobile";
        }
        String language = language(NotificationPurpose.ERASURE_NOTICE, contact.language());
        if (!notifications.sendable(NotificationPurpose.ERASURE_NOTICE, language)) {
            return "template";
        }
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        Instant executeAt = at.plus(NOTICE);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO dsr_requests (id, tenant_id, patient_id, requester_type, requester_patient_id, type, channel, status, received_at, due_at, details, erasure_origin, "
                        + "erasure_approved_at, erasure_notice_at, erasure_execute_at) VALUES (?,?,?,'desk',?,'erasure','desk','awaiting_notice',?,?,NULL,'retention',?,?,?)",
                id, tenant, patientId, patientId, Timestamp.from(at), Timestamp.from(executeAt.plus(Duration.ofDays(1))), Timestamp.from(at), Timestamp.from(at), Timestamp.from(executeAt));
        notifications.request(new NotificationRequest(NotificationPurpose.ERASURE_NOTICE, "dsr_request", id, null, contact.phone(), language,
                List.of(executeAt.atZone(clock.zone(tenant)).toLocalDate().toString()), null, null, null, "erasure-notice:" + id));
        requests.step(tenant, id, "system", null, "erasure_approved", "retention period ended; patient notified");
        audit.record(tenant, "system", null, "retention job", "system", null, "retention.erasure_scheduled", "dsr_request", id, null, Map.of("executeAt", executeAt.toString()));
        return "scheduled:" + id;
    }

    // ---------------------------------------------------------------- dry run

    /** What an erasure would do, and where an approved one stands. Reads only; never changes anything. */
    @Transactional(readOnly = true)
    public Preview preview(UUID requestId) {
        UUID tenant = tenantContext.current();
        Req r = read(tenant, requestId);
        if (r == null) {
            throw ApiException.notFound();
        }
        if (!"erasure".equals(r.type())) {
            throw invalidState();
        }
        List<Row> rows = new ArrayList<>();
        Set<String> classes = new LinkedHashSet<>();
        for (PatientDataExporter e : exporters) {
            for (Table t : e.tables()) {
                if (!t.exported()) {
                    continue;
                }
                long n = count(tenant, r.patientId(), t);
                String action = switch (t.erasure()) {
                    case DELETE -> "delete";
                    case RETAIN -> "retain";
                    case DEIDENTIFY -> "deidentify";
                    case UNSET -> "none";
                };
                if (t.erasure() == Erasure.RETAIN && n > 0) {
                    classes.add(t.retentionClass());
                }
                rows.add(new Row(e.module(), t.name(), action, t.erasure() == Erasure.RETAIN ? t.retentionClass() : null, n));
            }
        }
        List<Retention> retention = retention(tenant).entrySet().stream().filter(x -> classes.contains(x.getKey()))
                .map(x -> new Retention(x.getKey(), x.getValue().years(), x.getValue().basis())).toList();
        List<StepView> steps = jdbc.query("SELECT module, status, attempts, last_error FROM erasure_steps WHERE tenant_id = ? AND request_id = ? ORDER BY module",
                (rs, i) -> new StepView(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4)), tenant, requestId);
        return new Preview(requestId, r.patientId(), r.status(), r.approvedAt(), r.executeAt(), r.noticeAt(), r.blocked(), List.copyOf(rows), retention, steps);
    }

    // ---------------------------------------------------------------- worker: what is due, a hold, each module, the final transaction

    /** Approved requests whose notice period is over, still waiting or part way. Nothing else is ever executed. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public List<UUID> due(Instant now) {
        return jdbc.queryForList("SELECT id FROM dsr_requests WHERE tenant_id = ? AND type = 'erasure' AND status IN ('awaiting_notice', 'in_progress') "
                + "AND erasure_approved_at IS NOT NULL AND ((erasure_approved_by IS NOT NULL AND erasure_step_up_id IS NOT NULL) OR erasure_origin = 'retention') AND erasure_notice_at IS NOT NULL "
                + "AND erasure_execute_at IS NOT NULL AND erasure_execute_at >= erasure_approved_at + interval '48 hours' AND erasure_execute_at <= ? ORDER BY erasure_execute_at, id",
                UUID.class, tenantContext.current(), Timestamp.from(now));
    }

    /** Requests blocked by a hold whose patient has not been told yet (the hold came after the approval, or the template was missing then). */
    @Transactional(propagation = Propagation.MANDATORY)
    public int tellHolds() {
        UUID tenant = tenantContext.current();
        int told = 0;
        for (UUID id : jdbc.queryForList("SELECT id FROM dsr_requests WHERE tenant_id = ? AND type = 'erasure' AND erasure_blocked_reason = ? AND erasure_hold_notified_at IS NULL "
                + "AND status NOT IN ('completed', 'rejected')", UUID.class, tenant, HOLD)) {
            if (tellHold(tenant, read(tenant, id))) {
                told++;
            }
        }
        return told;
    }

    /**
     * Starts or resumes one due request: re-checks the approval, the notice period and any legal hold (all from the database, not from
     * the caller), and returns the modules to run. null = nothing to do now (held, or not due).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Plan begin(UUID requestId, Instant now) {
        UUID tenant = tenantContext.current();
        Req r = lock(tenant, requestId);
        if (!due(r, now) || !Set.of("awaiting_notice", "in_progress").contains(r.status())) {
            return null;
        }
        if (onHold(tenant, r.patientId())) {
            holdOutcome(tenant, r, "system", null, "erasure job", "system", null);
            return null;
        }
        if (r.blocked() != null) { // the hold ended
            jdbc.update("UPDATE dsr_requests SET erasure_blocked_reason = NULL, erasure_hold_notified_at = NULL WHERE tenant_id = ? AND id = ?", tenant, requestId);
        }
        if ("awaiting_notice".equals(r.status())) {
            jdbc.update("UPDATE dsr_requests SET status = 'in_progress' WHERE tenant_id = ? AND id = ?", tenant, requestId);
            requests.step(tenant, requestId, "system", null, "erasure_started", null);
        }
        for (PatientDataExporter e : exporters) {
            jdbc.update("INSERT INTO erasure_steps (tenant_id, request_id, module) VALUES (?,?,?) ON CONFLICT (request_id, module) DO NOTHING", tenant, requestId, e.module());
        }
        List<String> modules = jdbc.queryForList("SELECT module FROM erasure_steps WHERE tenant_id = ? AND request_id = ? AND module <> ? AND (status = 'pending' OR (status = 'failed' "
                + "AND updated_at <= ?::timestamptz - interval '15 minutes' * power(2, least(attempts - 1, 6)))) ORDER BY module", String.class, tenant, requestId, LAST_MODULE, Timestamp.from(now));
        return new Plan(requestId, modules);
    }

    /** One module in its own transaction: its tables, and its step row 'done' together. false = a hold appeared; stop. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean runStep(UUID requestId, String module, Instant now) {
        UUID tenant = tenantContext.current();
        Req r = lock(tenant, requestId);
        if (!due(r, now) || !"in_progress".equals(r.status())) {
            return false;
        }
        if (onHold(tenant, r.patientId())) {
            holdOutcome(tenant, r, "system", null, "erasure job", "system", null);
            return false;
        }
        String status = jdbc.queryForList("SELECT status FROM erasure_steps WHERE tenant_id = ? AND request_id = ? AND module = ? FOR UPDATE", String.class, tenant, requestId, module)
                .stream().findFirst().orElseThrow(() -> new IllegalStateException("no step for module " + module));
        if ("done".equals(status)) {
            return true;
        }
        PatientDataExporter e = exporter(module);
        deleteTables(tenant, r.patientId(), e);
        jdbc.update("UPDATE erasure_steps SET status = 'done', attempts = attempts + 1, last_error = NULL, updated_at = ? WHERE tenant_id = ? AND request_id = ? AND module = ?",
                Timestamp.from(now), tenant, requestId, module);
        requests.step(tenant, requestId, "system", null, "erasure_step_done", module);
        return true;
    }

    /** A step that threw: recorded in its own transaction (the failed one was rolled back). Only the exception class is kept. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void stepFailed(UUID requestId, String module, RuntimeException cause, Instant now) {
        UUID tenant = tenantContext.current();
        String why = cause.getClass().getSimpleName();
        jdbc.update("INSERT INTO erasure_steps (tenant_id, request_id, module, status, attempts, last_error, updated_at) VALUES (?,?,?,'failed',1,?,?) "
                        + "ON CONFLICT (request_id, module) DO UPDATE SET status = 'failed', attempts = erasure_steps.attempts + 1, last_error = EXCLUDED.last_error, updated_at = EXCLUDED.updated_at",
                tenant, requestId, module, why, Timestamp.from(now));
        requests.step(tenant, requestId, "system", null, "erasure_step_failed", module + ": " + why);
        audit.record(tenant, "system", null, "erasure job", "system", null, "dsr.erasure_step_failed", "dsr_request", requestId, null, Map.of("module", module, "error", why));
    }

    /**
     * The final transaction. false = not ready (a module is not done yet, or a hold). When the modules are done and re-counted
     * clean, the patient module runs here and the request is completed, the confirmation queued, the event published: all together or not at all.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean finish(UUID requestId, Instant now) {
        UUID tenant = tenantContext.current();
        Req r = lock(tenant, requestId);
        if (!due(r, now) || !"in_progress".equals(r.status())) {
            return false;
        }
        if (onHold(tenant, r.patientId())) {
            holdOutcome(tenant, r, "system", null, "erasure job", "system", null);
            return false;
        }
        Set<String> done = new LinkedHashSet<>(jdbc.queryForList("SELECT module FROM erasure_steps WHERE tenant_id = ? AND request_id = ? AND status = 'done'", String.class, tenant, requestId));
        for (PatientDataExporter e : exporters) {
            if (!LAST_MODULE.equals(e.module()) && !done.contains(e.module())) {
                return false;
            }
        }
        for (PatientDataExporter e : exporters) { // the verification: what each handler said it did is really gone
            if (!LAST_MODULE.equals(e.module()) && remaining(tenant, r.patientId(), e) > 0) {
                throw new StepFailure(e.module());
            }
        }
        undeclaredPatientTables(); // fail closed (PLT-048-D1): a table with a patient column no module declared would be left behind unnoticed
        PatientDataExporter own = exporter(LAST_MODULE);
        Contact contact = contact(tenant, r.requesterId()); // read before the patient row is cleared: the requester may be the patient
        Set<String> retained = retainedClasses(tenant, r.patientId());
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        jdbc.update("UPDATE consents SET withdrawn_at = ? WHERE tenant_id = ? AND patient_id = ? AND withdrawn_at IS NULL", Timestamp.from(at), tenant, r.patientId());
        jdbc.update("DELETE FROM proxy_invites WHERE tenant_id = ? AND proxy_id IN (SELECT id FROM patient_proxies WHERE tenant_id = ? AND (subject_patient_id = ? OR proxy_patient_id = ?))",
                tenant, tenant, r.patientId(), r.patientId());
        jdbc.update("DELETE FROM secure_link_opens WHERE tenant_id = ? AND link_id IN (SELECT id FROM secure_links WHERE tenant_id = ? AND (patient_id = ? OR recipient_patient_id = ?))",
                tenant, tenant, r.patientId(), r.patientId());
        jdbc.update("UPDATE dsr_requests SET export_link_id = NULL, details = NULL, erasure_note = NULL WHERE tenant_id = ? AND (patient_id = ? OR requester_patient_id = ?)",
                tenant, r.patientId(), r.patientId());
        deleteTables(tenant, r.patientId(), own);
        jdbc.update("UPDATE patients SET name = ?, phone = '', email = NULL, address = NULL, national_id_enc = NULL, national_id_type = NULL, national_id_hash = NULL, guardian_id = NULL, paper_note = NULL, legacy_record_no = NULL, "
                        + "dob = date_trunc('year', dob)::date, dob_year_only = true, status = 'erased', erased_at = ?, restricted = ?, pseudonymous_ref = ? WHERE tenant_id = ? AND id = ?",
                pseudonym(r.patientId()), Timestamp.from(at), retained.contains("clinical") || retained.contains("tax"), pseudonym(r.patientId()), tenant, r.patientId());
        // PLT-048-D2: a record merged into this patient is the same person; it keeps no name, phone or identity either
        jdbc.update("UPDATE patients SET name = ?, phone = '', email = NULL, address = NULL, national_id_enc = NULL, national_id_type = NULL, national_id_hash = NULL, guardian_id = NULL, paper_note = NULL, legacy_record_no = NULL, "
                        + "dob = date_trunc('year', dob)::date, dob_year_only = true WHERE tenant_id = ? AND merged_into_id = ?", pseudonym(r.patientId()), tenant, r.patientId());
        jdbc.update("DELETE FROM patient_registry_summary WHERE tenant_id = ? AND (patient_id = ? OR patient_id IN (SELECT id FROM patients WHERE tenant_id = ? AND merged_into_id = ?))",
                tenant, r.patientId(), tenant, r.patientId());
        if (remaining(tenant, r.patientId(), own) > 0) {
            throw new StepFailure(LAST_MODULE);
        }
        jdbc.update("UPDATE erasure_steps SET status = 'done', attempts = attempts + 1, last_error = NULL, updated_at = ? WHERE tenant_id = ? AND request_id = ? AND module = ?",
                Timestamp.from(at), tenant, requestId, LAST_MODULE);
        Map<String, Retention> rules = retention(tenant);
        String retainedText = retained.isEmpty() ? "nothing" : String.join("; ", retained.stream().map(c -> label(c, rules.get(c))).toList());
        if (!contact.phone().isBlank()) {
            String language = language(NotificationPurpose.ERASURE_COMPLETED, contact.language());
            notifications.request(new NotificationRequest(NotificationPurpose.ERASURE_COMPLETED, "dsr_request", requestId, null, contact.phone(), language,
                    List.of("marketing and messaging data, contact details and identity details", retainedText), null, null, null, "erasure-completed:" + requestId));
        }
        jdbc.update("UPDATE dsr_requests SET status = 'completed', completed_at = ?, closure_reason = 'erased', erasure_blocked_reason = NULL WHERE tenant_id = ? AND id = ?",
                Timestamp.from(at), tenant, requestId);
        requests.step(tenant, requestId, "system", null, "erasure_completed", retainedText);
        for (String c : retained) {
            requests.step(tenant, requestId, "system", null, "erasure_retained", c + ": " + (rules.get(c) == null ? "period not set" : rules.get(c).basis()));
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("retainedClasses", List.copyOf(retained));
        after.put("modules", exporters.size());
        audit.record(tenant, "system", null, "erasure job", "system", null, "dsr.erasure_completed", "dsr_request", requestId, null, after);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", requestId);
        data.put("retainedClasses", List.copyOf(retained));
        events.publish(tenant, DomainEventType.PATIENT_ERASURE_COMPLETED, requestId, data);
        return true;
    }

    // ---------------------------------------------------------------- hold

    private boolean onHold(UUID tenant, UUID patient) {
        return !jdbc.queryForList("SELECT 1 FROM legal_holds WHERE tenant_id = ? AND released_at IS NULL AND (scope = 'tenant' OR (scope IN ('patient', 'case') AND patient_id = ?)) LIMIT 1",
                tenant, patient).isEmpty();
    }

    /** Records the block (a code, never the hold's text), audits it, and tells the requester once. */
    private void holdOutcome(UUID tenant, Req r, String actorType, UUID actorId, String actorName, String actorRole, String ip) {
        if (!HOLD.equals(r.blocked())) {
            jdbc.update("UPDATE dsr_requests SET erasure_blocked_reason = ? WHERE tenant_id = ? AND id = ?", HOLD, tenant, r.id());
            requests.step(tenant, r.id(), actorType, actorId, "erasure_blocked", HOLD);
            audit.record(tenant, actorType, actorId, actorName, actorRole, ip, "dsr.erasure_blocked", "dsr_request", r.id(), null, Map.of("reason", HOLD));
        }
        if (r.holdNotifiedAt() == null) {
            tellHold(tenant, new Req(r.id(), r.patientId(), r.requesterId(), r.status(), r.type(), r.approvedAt(), r.executeAt(), r.noticeAt(), r.authorised(), HOLD, null));
        }
    }

    private boolean tellHold(UUID tenant, Req r) {
        Contact contact = contact(tenant, r.requesterId());
        String language = language(NotificationPurpose.ERASURE_ON_HOLD, contact.language());
        if (contact.phone().isBlank() || !notifications.sendable(NotificationPurpose.ERASURE_ON_HOLD, language)) {
            return false; // tried again on the next worker pass; the owner sees the reason on the request meanwhile
        }
        notifications.request(new NotificationRequest(NotificationPurpose.ERASURE_ON_HOLD, "dsr_request", r.id(), null, contact.phone(), language, List.of(), null, null, null,
                "erasure-hold:" + r.id()));
        jdbc.update("UPDATE dsr_requests SET erasure_hold_notified_at = ? WHERE tenant_id = ? AND id = ?", Timestamp.from(clock.now()), tenant, r.id());
        requests.step(tenant, r.id(), "system", null, "erasure_hold_notified", null);
        return true;
    }

    // ---------------------------------------------------------------- tables

    private PatientDataExporter exporter(String module) {
        return exporters.stream().filter(e -> e.module().equals(module)).findFirst().orElseThrow(() -> new IllegalStateException("no module " + module));
    }

    /** Children are declared after their parents, so the reverse order deletes the children first. */
    private void deleteTables(UUID tenant, UUID patient, PatientDataExporter e) {
        List<Table> tables = new ArrayList<>(e.tables());
        for (int i = tables.size() - 1; i >= 0; i--) {
            Table t = tables.get(i);
            if (!t.exported() || t.erasure() == Erasure.RETAIN || t.erasure() == Erasure.DEIDENTIFY) {
                continue;
            }
            if (t.erasure() == Erasure.UNSET) {
                throw new IllegalStateException("erasure registry: no decision for " + t.name());
            }
            Q q = scope(tenant, patient, t);
            jdbc.update("DELETE FROM " + q.from() + " WHERE " + q.where(), q.args().toArray());
        }
    }

    /** Throws (the step fails, the request stays in_progress) when a table has a patient column that no module's registry names. */
    private void undeclaredPatientTables() {
        Set<String> declared = new LinkedHashSet<>();
        exporters.forEach(e -> e.tables().forEach(t -> declared.add(t.name())));
        List<String> missing = jdbc.queryForList("""
                SELECT DISTINCT k.relname::text FROM pg_class k JOIN pg_attribute a ON a.attrelid = k.oid AND NOT a.attisdropped AND a.attnum > 0
                WHERE k.relnamespace = 'public'::regnamespace AND k.relkind IN ('r', 'p') AND NOT k.relispartition
                  AND (a.attname = 'patient_id' OR a.attname LIKE '%\\_patient\\_id')""", String.class).stream().filter(n -> !declared.contains(n)).sorted().toList();
        if (!missing.isEmpty()) {
            log.error("erasure blocked: tables with a patient column that no module declares: {}", missing); // table names only
            throw new StepFailure(LAST_MODULE);
        }
    }

    /** Rows of the module's DELETE tables that are still there. */
    private long remaining(UUID tenant, UUID patient, PatientDataExporter e) {
        long n = 0;
        for (Table t : e.tables()) {
            if (t.exported() && t.erasure() == Erasure.DELETE) {
                n += count(tenant, patient, t);
            }
        }
        return n;
    }

    private long count(UUID tenant, UUID patient, Table t) {
        Q q = scope(tenant, patient, t);
        Long n = jdbc.queryForObject("SELECT count(*) FROM " + q.from() + " WHERE " + q.where(), Long.class, q.args().toArray());
        return n == null ? 0 : n;
    }

    /** The classes that have rows left for this patient after the run. */
    private Set<String> retainedClasses(UUID tenant, UUID patient) {
        Set<String> out = new LinkedHashSet<>();
        for (PatientDataExporter e : exporters) {
            for (Table t : e.tables()) {
                if (t.exported() && t.erasure() == Erasure.RETAIN && !out.contains(t.retentionClass()) && count(tenant, patient, t) > 0) {
                    out.add(t.retentionClass());
                }
            }
        }
        return out;
    }

    private record Q(String from, String where, List<Object> args) {
    }

    /** Same row selection as the export: root tables by their patient columns, children through the parent. Names are code constants, still checked. */
    private Q scope(UUID tenant, UUID patient, Table t) {
        ident(t.name());
        t.patientColumns().forEach(ErasureService::ident);
        String mine = "(" + String.join(" OR ", t.patientColumns().stream().map(c -> "t." + c + " = ?").toList()) + ")" + (t.filter() == null ? "" : " AND (" + t.filter() + ")");
        List<Object> args = new ArrayList<>(List.of(tenant));
        if (t.parent() == null) {
            t.patientColumns().forEach(c -> args.add(patient));
            return new Q(t.name() + " t", "t.tenant_id = ? AND " + mine, args);
        }
        args.add(tenant);
        t.patientColumns().forEach(c -> args.add(patient));
        return new Q(t.name() + " c", "c.tenant_id = ? AND c." + ident(t.parentKey()) + " IN (SELECT t.id FROM " + ident(t.parent()) + " t WHERE t.tenant_id = ? AND " + mine + ")", args);
    }

    private static String ident(String name) {
        if (name == null || !IDENT.matcher(name).matches()) {
            throw new IllegalStateException("erasure registry: not an identifier");
        }
        return name;
    }

    // ---------------------------------------------------------------- small reads

    private Map<String, Retention> retention(UUID tenant) {
        Map<String, Retention> out = new LinkedHashMap<>();
        jdbc.query("SELECT data_class, retain_years, basis FROM erasure_retention_rules WHERE region_code = (SELECT region_code FROM tenants WHERE id = ?) ORDER BY data_class",
                rs -> {
                    out.put(rs.getString(1), new Retention(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3)));
                }, tenant);
        return out;
    }

    private static String label(String dataClass, Retention rule) {
        String what = CLASS_LABEL.getOrDefault(dataClass, dataClass);
        return what + " for " + (rule == null || rule.years() == null ? "the period the law requires" : rule.years() + " years");
    }

    private record Contact(String phone, String language) {
    }

    private Contact contact(UUID tenant, UUID patient) {
        return jdbc.query("SELECT COALESCE(phone, ''), COALESCE(preferred_language, 'en') FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Contact(rs.getString(1), rs.getString(2)), tenant, patient).stream().findFirst().orElse(new Contact("", "en"));
    }

    private String language(NotificationPurpose purpose, String preferred) {
        return notifications.sendable(purpose, preferred) ? preferred : "en";
    }

    private boolean patientIs(UUID tenant, UUID patient, String status) {
        return !jdbc.queryForList("SELECT 1 FROM patients WHERE tenant_id = ? AND id = ? AND status = ?", tenant, patient, status).isEmpty();
    }

    private static boolean due(Req r, Instant now) {
        return r.approvedAt() != null && r.authorised() && r.noticeAt() != null && r.executeAt() != null
                && !r.executeAt().isBefore(r.approvedAt().plus(NOTICE)) && !r.executeAt().isAfter(now);
    }

    private Req read(UUID tenant, UUID id) {
        return jdbc.query(SELECT_REQ + " WHERE tenant_id = ? AND id = ?", ErasureService::req, tenant, id).stream().findFirst().orElse(null);
    }

    private Req lock(UUID tenant, UUID id) {
        return jdbc.query(SELECT_REQ + " WHERE tenant_id = ? AND id = ? FOR UPDATE", ErasureService::req, tenant, id).stream().findFirst().orElseThrow(ApiException::notFound);
    }

    private static final String SELECT_REQ = "SELECT id, patient_id, COALESCE(requester_patient_id, patient_id), status, type, erasure_approved_at, erasure_execute_at, erasure_notice_at, "
            + "(erasure_step_up_id IS NOT NULL OR erasure_origin = 'retention'), erasure_blocked_reason, erasure_hold_notified_at FROM dsr_requests";

    private static Req req(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Req(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), instant(rs, 6), instant(rs, 7),
                instant(rs, 8), rs.getBoolean(9), rs.getString(10), instant(rs, 11));
    }

    private static Instant instant(java.sql.ResultSet rs, int col) throws java.sql.SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    /** "ER-" and ten hex digits of a hash of the patient id: the same every time, shows nothing about the person. */
    static String pseudonym(UUID patientId) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(("erasure:" + patientId).getBytes(StandardCharsets.UTF_8));
            return "ER-" + HexFormat.of().withUpperCase().formatHex(h).substring(0, 10);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException invalidState() {
        return new ApiException(HttpStatus.CONFLICT, "invalid-state", "Cannot approve now", "This request is not an erasure request waiting for approval.", Map.of("code", "INVALID_STATE"));
    }
}
