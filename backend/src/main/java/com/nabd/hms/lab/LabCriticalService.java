package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabCriticalRepository.Alert;
import com.nabd.hms.lab.LabCriticalRepository.Call;
import com.nabd.hms.lab.LabCriticalRepository.Step;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-050: a validated critical result is escalated until a doctor acknowledges it. The chain (minutes after the alert is raised):
 * 0 the ordering doctor in the app; 5 the ordering doctor by WhatsApp/SMS (no value in it); 10 the duty doctor; 15 the lab manager,
 * who must phone and log the call with read-back. A clinic may override it in lab_escalation_chains. State is in the database:
 * every step is a lab_critical_alert_steps row (primary key alert+step), written in the same transaction as the send and the step
 * counter, so a restart or a second worker neither skips nor repeats a step. A step that cannot be sent is retried each run and
 * after MAX_ATTEMPTS is recorded as gave_up so the chain still moves on.
 */
@Service
@Transactional
public class LabCriticalService {

    private static final Logger log = LoggerFactory.getLogger(LabCriticalService.class);
    static final int MAX_ATTEMPTS = 3;
    static final int ACK_LIMIT_MINUTES = 15;
    private static final Set<String> CRITICAL = Set.of("C", "HH", "LL");
    /** Clinical-safety review: this is the built-in order and timing. */
    private static final List<Step> DEFAULT_CHAIN = List.of(new Step(1, 0, "ordering_doctor", "in_app"), new Step(2, 5, "ordering_doctor", "whatsapp"),
            new Step(3, 10, "duty_doctor", "whatsapp"), new Step(4, 15, "lab_manager", "whatsapp"));

    public record StepView(int step, String targetKind, String channel, int delayMinutes, String outcome, Instant at) {
    }

    public record CallView(UUID id, String calledName, String outcome, boolean readBack, String note, Instant loggedAt) {
    }

    public record AlertView(UUID id, UUID resultId, UUID orderId, UUID patientId, UUID orderingDoctorId, String status, int step, Instant raisedAt,
                            Instant ackDeadline, Instant nextStepAt, Instant acknowledgedAt, String actionNote, String testName, String value, String unit,
                            String flag, List<StepView> steps, List<CallView> calls) {
    }

    public record Metrics(int total, int acknowledgedInTime, double percent, int limitMinutes, int days) {
    }

    public record AckRequest(String action, String readBack) {
    }

    private final LabCriticalRepository repo;
    private final LabOrderRepository orders;
    private final ActorDirectory actors;
    private final NotificationPort notifications;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final TransactionTemplate nested;
    private final String linkBase;

    LabCriticalService(LabCriticalRepository repo, LabOrderRepository orders, ActorDirectory actors, NotificationPort notifications, TenantContext tenantContext,
                       ClinicClock clock, AuditService audit, EventPublisher events, PlatformTransactionManager txm,
                       @Value("${app.staff-web-base-url:http://localhost:3800}") String staffWebBase) {
        this.repo = repo;
        this.orders = orders;
        this.actors = actors;
        this.notifications = notifications;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.nested = new TransactionTemplate(txm);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.linkBase = staffWebBase.replaceAll("/+$", "") + "/lab/validate?critical=";
    }

    static boolean isCritical(String flag) {
        return flag != null && CRITICAL.contains(flag);
    }

    // ------------------------------------------------------------------ raised by validation and amendment

    /** In the caller's transaction (tenant bound). A problem here never undoes the validation: savepoint, log, and the job retries nothing because nothing was saved. */
    public void raise(UUID staffId, String ip, UUID resultId, UUID orderId, UUID patientId) {
        try {
            nested.executeWithoutResult(st -> raiseNow(staffId, ip, resultId, orderId, patientId));
        } catch (RuntimeException e) {
            log.error("PHL-050 critical alert for result {} not raised", resultId, e);
        }
    }

    /** An amendment replaces the value an open alert was raised for: close it (logged, no ack) so the doctor is not chasing a superseded value. */
    public void supersede(UUID staffId, String ip, UUID resultId) {
        try {
            nested.executeWithoutResult(st -> {
                UUID tenantId = tenantContext.current();
                for (UUID id : repo.closeOpenForResult(tenantId, resultId)) {
                    record(tenantId, staffId, ip, "lab.critical_superseded", id, Map.of("status", "open"), Map.of("status", "expired_logged", "resultId", resultId));
                }
            });
        } catch (RuntimeException e) {
            log.error("PHL-050 open alert for amended result {} not closed", resultId, e);
        }
    }

    private void raiseNow(UUID staffId, String ip, UUID resultId, UUID orderId, UUID patientId) {
        UUID tenantId = tenantContext.current();
        // Postgres keeps microseconds and rounds: a nanosecond clock (Linux) stored next_step_at just after "now" and the in-app step 1 was not run at once
        Instant now = clock.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        UUID doctor = orders.find(tenantId, orderId, false).map(LabOrderRepository.OrderRow::orderingDoctorId).orElse(null);
        UUID id = repo.insert(tenantId, resultId, orderId, patientId, doctor, staffId, now);
        if (id == null) return; // already open for this result
        record(tenantId, staffId, ip, "lab.critical_raised", id, Map.of(), Map.of("resultId", resultId, "orderId", orderId));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("alertId", id.toString());
        data.put("orderId", orderId.toString());
        data.put("doctorRef", doctor == null ? "owners" : doctor.toString());
        events.publish(tenantId, DomainEventType.LAB_CRITICAL_VALUE_RAISED, id, data);
        process(tenantId, id, now);
    }

    // ------------------------------------------------------------------ the escalation run

    /** One pass for the bound tenant: every open alert with a due step. Returns the number of steps done or given up. */
    public int runDue(Instant now) {
        UUID tenantId = tenantContext.current();
        int n = 0;
        for (UUID id : repo.dueIds(tenantId, now)) {
            n += process(tenantId, id, now);
        }
        return n;
    }

    private int process(UUID tenantId, UUID alertId, Instant now) {
        Alert a = repo.find(tenantId, alertId, true).orElse(null);
        List<Step> chain = chain(tenantId);
        int done = 0;
        while (a != null && "open".equals(a.status()) && a.step() < chain.size() && a.nextStepAt() != null && !a.nextStepAt().isAfter(now)) {
            Step s = chain.get(a.step());
            Alert cur = a;
            String error = null;
            try {
                nested.executeWithoutResult(st -> perform(tenantId, cur, s)); // send + step row + counter, or none of them
            } catch (RuntimeException e) {
                error = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                log.warn("PHL-050 step {} of alert {} failed (attempt {})", s.step(), alertId, a.failedAttempts() + 1, e);
            }
            if (error == null) {
                done++;
            } else if (a.failedAttempts() + 1 >= MAX_ATTEMPTS) {
                finishStep(tenantId, a, s, chain, "gave_up", error.length() > 400 ? error.substring(0, 400) : error);
                done++;
            } else {
                repo.failed(tenantId, alertId);
                break;
            }
            a = repo.find(tenantId, alertId, true).orElse(null);
        }
        return done;
    }

    private void perform(UUID tenantId, Alert a, Step s) {
        if ("whatsapp".equals(s.channel())) {
            sendTo(tenantId, a, s);
        }
        if (s.step() > 1 || !"in_app".equals(s.channel())) { // step 1 in-app is the raised event already published
            events.publish(tenantId, DomainEventType.LAB_CRITICAL_VALUE_ESCALATED, a.id(), Map.of("alertId", a.id().toString(), "step", s.step()));
        }
        finishStep(tenantId, a, s, chain(tenantId), "done", null);
    }

    private void finishStep(UUID tenantId, Alert a, Step s, List<Step> chain, String outcome, String detail) {
        repo.logStep(tenantId, a.id(), s, outcome, detail);
        int next = a.step() + 1;
        if ("gave_up".equals(outcome)) {
            // Clinical-safety review: a step that could not reach anyone leaves a trace, and an exhausted chain nobody was told through is published again
            record(tenantId, null, null, "lab.critical_gave_up", a.id(), Map.of(), Map.of("step", s.step(), "channel", s.channel(), "target", s.targetKind()));
            if (next >= chain.size() && repo.steps(tenantId, a.id()).stream().noneMatch(l -> l.step() > 1 && "done".equals(l.outcome()))) {
                events.publish(tenantId, DomainEventType.LAB_CRITICAL_VALUE_ESCALATED, a.id(), Map.of("alertId", a.id().toString(), "step", s.step(), "exhausted", true));
            }
        }
        Instant nextAt = next < chain.size() ? a.createdAt().plus(Duration.ofMinutes(chain.get(next).delayMinutes())) : null;
        repo.advance(tenantId, a.id(), next, nextAt);
    }

    /** The message names no value, patient or test: only the link. Throws when nobody can be reached, so the step is not marked done. */
    private void sendTo(UUID tenantId, Alert a, Step s) {
        if (!notifications.sendable(NotificationPurpose.LAB_CRITICAL_ATTENTION, "en")) {
            throw new IllegalStateException("template lab_critical_attention is not approved");
        }
        List<UUID> to = recipients(tenantId, a, s.targetKind());
        int sent = 0;
        for (UUID staff : to) {
            Optional<String> phone = actors.activeMobilePhone(tenantId, staff);
            if (phone.isEmpty()) continue;
            notifications.request(new NotificationRequest(NotificationPurpose.LAB_CRITICAL_ATTENTION, "lab_critical_alert", a.id(), null, phone.get(), "en",
                    List.of(linkBase + a.id()), null, null, null, "lab-critical:" + a.id() + ":" + s.step() + ":" + staff));
            sent++;
        }
        if (sent == 0) throw new IllegalStateException("no recipient with a mobile number for " + s.targetKind());
    }

    /** Clinical-safety review: no duty rota exists, so duty_doctor and owner both mean the clinic owners; no ordering doctor on the order means the owners too. */
    private List<UUID> recipients(UUID tenantId, Alert a, String kind) {
        return switch (kind) {
            case "ordering_doctor" -> a.orderingDoctorId() != null ? List.of(a.orderingDoctorId()) : owners(tenantId);
            case "lab_manager" -> a.raisedBy() == null ? owners(tenantId) : List.of(a.raisedBy());
            default -> owners(tenantId);
        };
    }

    private List<UUID> owners(UUID tenantId) {
        return actors.activeOwners(tenantId).stream().map(ActorDirectory.OwnerContact::id).toList();
    }

    private List<Step> chain(UUID tenantId) {
        List<Step> c = repo.chain(tenantId);
        return c.isEmpty() ? DEFAULT_CHAIN : c;
    }

    // ------------------------------------------------------------------ acknowledge, call log, read

    /** 200 for the same person repeating; 409 already-acknowledged for anyone else. A late ack after the chain ended is accepted. */
    public AlertView acknowledge(UUID staffId, String ip, UUID id, AckRequest req) {
        UUID tenantId = tenantContext.current();
        Alert a = repo.find(tenantId, id, true).orElseThrow(() -> ApiException.notFound("Alert not found."));
        String note = req.action() == null ? "" : req.action().strip();
        if (note.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Say what action was taken.");
        }
        if ("acknowledged".equals(a.status())) {
            if (staffId.equals(a.acknowledgedBy())) return view(tenantId, a);
            throw new ApiException(HttpStatus.CONFLICT, "already-acknowledged", "Already acknowledged", "This alert was acknowledged by someone else.");
        }
        Instant now = clock.now();
        repo.acknowledge(tenantId, id, staffId, note, now);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("action", note);
        if (req.readBack() != null && !req.readBack().isBlank()) after.put("readBack", req.readBack().strip());
        record(tenantId, staffId, ip, "lab.critical_acknowledged", id, Map.of("status", a.status()), after);
        long minutes = Duration.between(a.createdAt(), now).toMinutes();
        events.publish(tenantId, DomainEventType.LAB_CRITICAL_VALUE_ACKNOWLEDGED, id, Map.of("alertId", id.toString(), "minutesToAck", minutes));
        return view(tenantId, repo.find(tenantId, id, false).orElseThrow());
    }

    public UUID logCall(UUID staffId, String ip, UUID id, String calledName, String outcome, boolean readBack, String note) {
        UUID tenantId = tenantContext.current();
        Alert a = repo.find(tenantId, id, true).orElseThrow(() -> ApiException.notFound("Alert not found."));
        if (!Set.of("reached", "no_answer", "voicemail").contains(outcome)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Outcome must be reached, no_answer or voicemail.");
        }
        UUID callId = repo.addCall(tenantId, id, calledName.strip(), outcome, readBack, note == null || note.isBlank() ? null : note.strip(), staffId, clock.now());
        // Clinical-safety review: only a reached call with read-back, and only after every step has run, closes the chain without a doctor's ack.
        if ("open".equals(a.status()) && "reached".equals(outcome) && readBack && a.step() >= chain(tenantId).size()) {
            repo.expireLogged(tenantId, id);
        }
        record(tenantId, staffId, ip, "lab.critical_call_logged", id, Map.of(), Map.of("outcome", outcome, "readBack", readBack));
        return callId;
    }

    @Transactional(readOnly = true)
    public List<AlertView> open() {
        UUID tenantId = tenantContext.current();
        return repo.open(tenantId, 100).stream().map(a -> view(tenantId, a)).toList();
    }

    /** Share of alerts raised in the last N days that were acknowledged within 15 minutes (the pilot target is 95%). */
    @Transactional(readOnly = true)
    public Metrics metrics(int days) {
        UUID tenantId = tenantContext.current();
        int[] m = repo.metric(tenantId, clock.now().minus(Duration.ofDays(days)), ACK_LIMIT_MINUTES);
        return new Metrics(m[0], m[1], m[0] == 0 ? 0.0 : Math.round(m[1] * 1000.0 / m[0]) / 10.0, ACK_LIMIT_MINUTES, days);
    }

    private AlertView view(UUID tenantId, Alert a) {
        List<Step> chain = chain(tenantId);
        List<StepView> steps = new ArrayList<>();
        Map<Integer, LabCriticalRepository.StepLog> logged = new LinkedHashMap<>();
        repo.steps(tenantId, a.id()).forEach(r -> logged.put(r.step(), r));
        for (Step s : chain) {
            LabCriticalRepository.StepLog l = logged.get(s.step());
            steps.add(new StepView(s.step(), s.targetKind(), s.channel(), s.delayMinutes(), l == null ? "pending" : l.outcome(),
                    l == null ? a.createdAt().plus(Duration.ofMinutes(s.delayMinutes())) : l.at()));
        }
        String[] r = repo.resultLine(tenantId, a.resultId());
        List<CallView> calls = repo.calls(tenantId, a.id()).stream().map(c -> new CallView(c.id(), c.calledName(), c.outcome(), c.readBack(), c.note(), c.at())).toList();
        return new AlertView(a.id(), a.resultId(), a.orderId(), a.patientId(), a.orderingDoctorId(), a.status(), a.step(), a.createdAt(),
                a.createdAt().plus(Duration.ofMinutes(ACK_LIMIT_MINUTES)), a.nextStepAt(), a.acknowledgedAt(), a.actionNote(), r[0], r[1], r[2], r[3], steps, calls);
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, UUID id, Map<String, Object> before, Map<String, Object> after) {
        String[] who = staffId == null ? new String[]{"System", "system"}
                : actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, staffId == null ? "system" : "staff", staffId, who[0], who[1], ip, action, "lab_critical_alert", id, before, after);
    }
}
