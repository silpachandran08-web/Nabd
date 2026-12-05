package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * IDC-022: the clinic resolves a correction request (DPDP s.12). Demographic fields (name, date of birth, gender, address) are applied
 * by the desk once the ID was checked; a clinical correction is routed to a clinician, who amends the note through the existing note
 * amendment endpoint and records it here, or records why the original stands (clinical records are amended, never rewritten). The
 * clinical decisions need a step-up confirmation that names this request and works once. Every change is audited before and after;
 * the closing writes a request step and publishes patient.dsr.completed.v1 (ids and outcome only).
 */
@Service
public class DsrCorrectionService {

    static final String STEP_UP_TARGET = "dsr-decision:";
    private static final Set<String> ACTIONS = Set.of("apply", "route", "amend", "refuse");
    private static final Set<String> GENDERS = Set.of("male", "female", "other");

    /** changes: only the fields to correct (name, dob as yyyy-MM-dd, gender, address); doctorId is for route. */
    @Schema(name = "DsrDecision")
    public record Decision(String action, Map<String, String> changes, String reason, Boolean idChecked, UUID doctorId) {
    }

    @Schema(name = "DsrDecisionResult")
    public record Result(String status, String outcome) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final DsrService requests;
    private final StepUpVerifier stepUp;
    private final NotificationPort notifications;

    DsrCorrectionService(JdbcTemplate jdbc, TenantContext tenantContext, ClinicClock clock, AuditService audit, ActorDirectory actors, EventPublisher events,
                         DsrService requests, StepUpVerifier stepUp, NotificationPort notifications) {
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.requests = requests;
        this.stepUp = stepUp;
    }

    @Transactional
    public Result decide(UUID staffId, String ip, boolean isOwner, UUID id, Decision d, String stepUpToken) {
        if (d == null || d.action() == null || !ACTIONS.contains(d.action())) {
            throw bad("action must be apply, route, amend or refuse.");
        }
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(ApiException::notFound);
        Map<String, Object> r = jdbc.queryForList("SELECT patient_id, type, status, routed_to FROM dsr_requests WHERE tenant_id = ? AND id = ? FOR UPDATE", tenant, id)
                .stream().findFirst().orElseThrow(ApiException::notFound);
        if (!"correction".equals(r.get("type"))) {
            throw new ApiException(HttpStatus.CONFLICT, "invalid-state", "Not a correction", "This request is not a correction request.", Map.of("code", "INVALID_STATE"));
        }
        if (Set.of("completed", "rejected").contains((String) r.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "already-closed", "Already closed", "This request was already closed.", Map.of("code", "ALREADY_CLOSED"));
        }
        UUID patient = (UUID) r.get("patient_id");
        UUID routedTo = (UUID) r.get("routed_to");
        boolean mayDecideClinical = routedTo != null && (routedTo.equals(staffId) || isOwner);
        return switch (d.action()) {
            case "apply" -> {
                if (routedTo != null) {
                    throw routedAlready();
                }
                yield apply(tenant, actor, staffId, ip, id, patient, d);
            }
            case "route" -> route(tenant, actor, staffId, ip, id, d);
            case "amend" -> {
                if (!mayDecideClinical) {
                    throw forbidden();
                }
                yield close(tenant, actor, staffId, ip, id, "amended", "completed", required(d.reason(), 1000), stepUpId(stepUpToken, staffId, id));
            }
            default -> { // refuse: a clinical one is the clinician's call, a demographic one the desk's
                if (routedTo != null && !mayDecideClinical) {
                    throw forbidden();
                }
                yield close(tenant, actor, staffId, ip, id, "refused", "rejected", required(d.reason(), 1000), routedTo == null ? null : stepUpId(stepUpToken, staffId, id));
            }
        };
    }

    private Result apply(UUID tenant, ActorDirectory.Actor actor, UUID staffId, String ip, UUID id, UUID patient, Decision d) {
        if (!Boolean.TRUE.equals(d.idChecked())) {
            throw bad("Confirm that the patient's ID was checked.");
        }
        Map<String, String> ch = d.changes();
        if (ch == null || ch.isEmpty() || !Set.of("name", "dob", "gender", "address").containsAll(ch.keySet())) {
            throw bad("changes must name at least one of name, dob, gender or address.");
        }
        Map<String, Object> before = jdbc.queryForList("SELECT name, dob::text AS dob, gender, address FROM patients WHERE tenant_id = ? AND id = ? AND status = 'active'", tenant, patient).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "invalid-state", "Patient not active", "The patient record is no longer active, so it cannot be corrected.", Map.of("code", "PATIENT_NOT_ACTIVE")));
        Map<String, Object> from = new LinkedHashMap<>(), to = new LinkedHashMap<>();
        StringBuilder set = new StringBuilder();
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        for (Map.Entry<String, String> e : ch.entrySet()) {
            String v = e.getValue() == null ? "" : e.getValue().trim();
            Object val = switch (e.getKey()) {
                case "name" -> {
                    if (v.isEmpty() || v.length() > 200) throw bad("name must be 1 to 200 characters.");
                    yield v;
                }
                case "dob" -> parseDob(v);
                case "gender" -> {
                    if (!GENDERS.contains(v)) throw bad("gender must be male, female or other.");
                    yield v;
                }
                default -> {
                    if (v.length() > 500) throw bad("address is too long.");
                    yield v.isEmpty() ? null : v;
                }
            };
            from.put(e.getKey(), before.get(e.getKey()));
            to.put(e.getKey(), val instanceof Date dt ? dt.toString() : val);
            set.append(set.length() == 0 ? "" : ", ").append(e.getKey()).append(" = ?");
            args.add(val);
        }
        if (ch.containsKey("dob")) {
            set.append(", dob_year_only = false"); // a corrected full date is no longer a year only
        }
        args.add(tenant);
        args.add(patient);
        jdbc.update("UPDATE patients SET " + set + " WHERE tenant_id = ? AND id = ?", args.toArray());
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "patient.correction.applied", "patient", patient, from, to);
        jdbc.update("UPDATE dsr_requests SET correction_scope = 'demographic' WHERE tenant_id = ? AND id = ?", tenant, id);
        return close(tenant, actor, staffId, ip, id, "applied", "completed", null, null);
    }

    private Result route(UUID tenant, ActorDirectory.Actor actor, UUID staffId, String ip, UUID id, Decision d) {
        ActorDirectory.Actor doctor = d.doctorId() == null ? null : actors.findActor(tenant, d.doctorId()).orElse(null);
        if (doctor == null || !doctor.clinician() || !actors.listClinicians(tenant).stream().anyMatch(a -> a.id().equals(doctor.id()))) { // listClinicians = active only
            throw bad("doctorId must be an active clinician of this clinic.");
        }
        jdbc.update("UPDATE dsr_requests SET status = 'in_progress', correction_scope = 'clinical', routed_to = ?, routed_at = ? WHERE tenant_id = ? AND id = ?",
                d.doctorId(), Timestamp.from(clock.now()), tenant, id);
        requests.step(tenant, id, "staff", staffId, "routed_to_clinician", null);
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "dsr.correction.routed", "dsr_request", id, null, Map.of("doctorId", d.doctorId().toString()));
        return new Result("in_progress", null);
    }

    private Result close(UUID tenant, ActorDirectory.Actor actor, UUID staffId, String ip, UUID id, String outcome, String status, String reason, UUID stepUpId) {
        try {
            jdbc.update("UPDATE dsr_requests SET status = ?, closure_outcome = ?, closure_reason = ?, completed_at = ?, decided_by = ?, decision_step_up_id = ? WHERE tenant_id = ? AND id = ?",
                    status, outcome, reason, Timestamp.from(clock.now()), staffId, stepUpId, tenant, id);
        } catch (DuplicateKeyException e) { // uq_dsr_requests_decision_step_up: the confirmation was already used
            throw new ApiException(HttpStatus.FORBIDDEN, "step-up-required", "Confirmation already used", "Confirm again to decide this request.", Map.of("code", "STEP_UP_REQUIRED"));
        }
        requests.step(tenant, id, "staff", staffId, "correction_" + outcome, null);
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "dsr.correction." + outcome, "dsr_request", id, null, Map.of("outcome", outcome));
        events.publish(tenant, DomainEventType.PATIENT_DSR_COMPLETED, id, Map.of("requestId", id, "type", "CORRECTION", "outcome", outcome));
        tellRequester(tenant, id, "refused".equals(outcome) ? "declined" : "done");
        return new Result(status, outcome);
    }

    /**
     * COM-051: a request that came from WhatsApp is answered there: case reference and outcome word only (no field, no reason, no
     * patient data). Best effort: no mobile or no approved template means no message, and the closing still stands (the clinic sees why).
     */
    private void tellRequester(UUID tenant, UUID id, String word) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT COALESCE(p.phone, '') AS phone, COALESCE(p.preferred_language, 'en') AS lang FROM dsr_requests d "
                + "JOIN patients p ON p.tenant_id = d.tenant_id AND p.id = d.requester_patient_id WHERE d.tenant_id = ? AND d.id = ? AND d.channel = 'whatsapp'", tenant, id);
        if (r.isEmpty() || ((String) r.get(0).get("phone")).isBlank()) {
            return;
        }
        String lang = notifications.sendable(NotificationPurpose.DSR_STATUS, (String) r.get(0).get("lang")) ? (String) r.get(0).get("lang") : "en";
        if (!notifications.sendable(NotificationPurpose.DSR_STATUS, lang)) {
            requests.step(tenant, id, "system", null, "status_message_skipped", "template not approved");
            return;
        }
        notifications.request(new NotificationRequest(NotificationPurpose.DSR_STATUS, "dsr_request", id, null, (String) r.get(0).get("phone"), lang,
                List.of(DsrService.caseRef(id), word), null, null, null, "dsr-status:" + id + ":" + word));
        requests.step(tenant, id, "system", null, "status_message_requested", word);
    }

    /** Clinical decisions: the confirmation must name this request; its id is stored under a unique index, so it works once. */
    private UUID stepUpId(String token, UUID staffId, UUID id) {
        return stepUp.requireFor(token, staffId, STEP_UP_TARGET + id).assertionId();
    }

    private Date parseDob(String v) {
        LocalDate d;
        try {
            d = LocalDate.parse(v);
        } catch (DateTimeParseException e) {
            throw bad("dob must be a date as yyyy-MM-dd.");
        }
        if (d.isAfter(LocalDate.ofInstant(clock.now(), java.time.ZoneOffset.UTC)) || d.getYear() < 1900) {
            throw bad("dob is not a plausible date.");
        }
        return Date.valueOf(d);
    }

    private static String required(String s, int max) {
        if (s == null || s.isBlank() || s.length() > max) {
            throw bad("reason is required (up to " + max + " characters).");
        }
        return s.trim();
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "not-your-request", "Not allowed", "Only the clinician this request was routed to, or the owner, can decide it.",
                Map.of("code", "NOT_ROUTED_TO_YOU"));
    }

    private static ApiException routedAlready() {
        return new ApiException(HttpStatus.CONFLICT, "invalid-state", "Routed to a clinician", "This request is with a clinician; it is closed by amending or refusing.",
                Map.of("code", "INVALID_STATE"));
    }
}
