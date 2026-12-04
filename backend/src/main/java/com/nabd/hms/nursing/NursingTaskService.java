package com.nabd.hms.nursing;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.Cursor;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-017: a doctor hands a task to a nurse (or a nurse role); the nurse acknowledges (compare-and-set: one winner), completes with a note or
 * declines with a reason; an unacknowledged task past its due time plus the escalation delay is escalated once to the charge nurse.
 * shortcut: "all on-duty nurses" is every active staff member holding the assigned role (no shift roster check); add the roster when shifts are authoritative.
 * shortcut: the escalation delay is one deployment property (app.nursing.task-escalation-minutes, default 15 from the story), not a per-clinic setting.
 */
@Service
public class NursingTaskService {

    static final Set<String> STATUSES = Set.of("open", "acknowledged", "done", "declined", "cancelled");

    public record AssigneeRequest(UUID staffId, String role) {}

    public record CreateRequest(UUID patientId, UUID queueEntryId, AssigneeRequest assignee, String title, String details, Instant dueAt) {}

    public record TaskView(UUID id, UUID patientId, String patientName, UUID queueEntryId, UUID assigneeStaffId, String assigneeRole, String title, String details,
                           Instant dueAt, String status, boolean overdue, boolean escalated, UUID acknowledgedBy, String acknowledgedByName, Instant acknowledgedAt,
                           Instant completedAt, String completionNote, String declineReason, Instant createdAt) {}

    public record Page(List<TaskView> items, String nextCursor) {}

    private final NursingTaskRepository repo;
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final int escalationMinutes;

    NursingTaskService(NursingTaskRepository repo, TenantScope tenantScope, ClinicClock clock, EventPublisher events, AuditService audit, ActorDirectory actors,
                       @Value("${app.nursing.task-escalation-minutes:15}") int escalationMinutes) {
        this.repo = repo;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.escalationMinutes = escalationMinutes;
    }

    @Transactional
    public Map<String, Object> create(UUID t, UUID staff, String ip, CreateRequest in) {
        if (in == null || in.patientId() == null || in.dueAt() == null) throw invalid("patientId and dueAt are required.");
        String title = in.title() == null ? "" : in.title().trim();
        if (title.isEmpty() || title.length() > 120) throw invalid("title: 1 to 120 characters.");
        if (in.details() != null && in.details().length() > 1000) throw invalid("details: at most 1000 characters.");
        AssigneeRequest as = in.assignee();
        UUID assigneeStaff = as == null ? null : as.staffId();
        String assigneeRole = as == null || as.role() == null || as.role().isBlank() ? null : as.role().trim();
        if (assigneeStaff == null && assigneeRole == null) throw invalid("assignee: a staffId or a role is required.");
        List<ActorDirectory.Actor> nurses = actors.listActiveWithEdit(t, "nursing");
        if (assigneeStaff != null && nurses.stream().noneMatch(a -> a.id().equals(assigneeStaff))) throw invalid("assignee.staffId must be an active staff member who can act on nursing tasks.");
        if (assigneeStaff == null && nurses.stream().noneMatch(a -> assigneeRole.equals(a.role()))) throw invalid("assignee.role must be a role that can act on nursing tasks.");
        if (!repo.patientExists(in.patientId())) throw ApiException.notFound("The patient was not found.");
        if (in.queueEntryId() != null && !repo.visitMatchesPatient(in.queueEntryId(), in.patientId())) throw invalid("queueEntryId is not a visit of this patient.");
        UUID id = repo.insert(t, in.patientId(), in.queueEntryId(), staff, assigneeStaff, assigneeRole, title, in.details(), in.dueAt());
        Map<String, Object> after = new HashMap<>(Map.of("status", "open", "dueAt", in.dueAt().toString()));
        if (assigneeRole != null) after.put("assigneeRole", assigneeRole);
        if (assigneeStaff != null) after.put("assigneeStaffId", assigneeStaff.toString());
        audited(t, staff, ip, "nursing.task_created", id, null, after);
        Map<String, Object> ev = new HashMap<>(Map.of("taskId", id, "dueAt", in.dueAt().toString()));
        if (assigneeRole != null) ev.put("assigneeRole", assigneeRole);
        if (assigneeStaff != null) ev.put("assigneeStaffId", assigneeStaff);
        events.publish(t, DomainEventType.NURSING_TASK_CREATED, id, ev);
        return Map.of("taskId", id);
    }

    @Transactional
    public Map<String, Object> acknowledge(UUID t, UUID staff, String ip, UUID id) {
        NursingTaskRepository.Task task = requireEligible(t, staff, id);
        if (!repo.acknowledge(id, staff)) throw alreadyTaken();
        audited(t, staff, ip, "nursing.task_acknowledged", id, Map.of("status", task.status()), Map.of("status", "acknowledged"));
        return Map.of("status", "acknowledged");
    }

    @Transactional
    public Map<String, Object> complete(UUID t, UUID staff, String ip, UUID id, String note) {
        if (note != null && note.length() > 1000) throw invalid("note: at most 1000 characters.");
        NursingTaskRepository.Task task = load(id);
        if ("acknowledged".equals(task.status()) && !staff.equals(task.acknowledgedBy())) throw notAssignee();
        if (!"acknowledged".equals(task.status())) throw wrongState(task.status());
        if (!repo.complete(id, staff, note == null || note.isBlank() ? null : note.trim())) throw wrongState("changed");
        audited(t, staff, ip, "nursing.task_completed", id, Map.of("status", "acknowledged"), Map.of("status", "done"));
        return Map.of("status", "done");
    }

    @Transactional
    public Map<String, Object> decline(UUID t, UUID staff, String ip, UUID id, String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500) throw invalid("reason: 1 to 500 characters.");
        NursingTaskRepository.Task task = requireEligible(t, staff, id);
        if ("acknowledged".equals(task.status()) && !staff.equals(task.acknowledgedBy())) throw notAssignee();
        if (!repo.decline(id, staff, reason.trim())) throw alreadyTaken();
        audited(t, staff, ip, "nursing.task_declined", id, Map.of("status", task.status()), Map.of("status", "declined"));
        return Map.of("status", "declined");
    }

    @Transactional(readOnly = true)
    public Page list(UUID t, UUID staff, String view, String status, UUID queueEntryId, String cursor, int limit) {
        String v = view == null || view.isBlank() ? "mine" : view;
        if (!Set.of("mine", "role", "created").contains(v)) throw invalid("view must be mine, role or created.");
        List<String> statuses = status == null || status.isBlank() || "active".equals(status) ? List.of("open", "acknowledged")
                : "all".equals(status) ? List.copyOf(STATUSES) : List.of(status);
        if (!STATUSES.containsAll(statuses)) throw invalid("status must be active, all, open, acknowledged, done, declined or cancelled.");
        int n = Math.max(1, Math.min(limit, 100));
        Cursor c = cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor);
        ActorDirectory.Actor me = actors.findActor(t, staff).orElseThrow(() -> ApiException.notFound("The staff member was not found."));
        List<NursingTaskRepository.Task> rows = repo.list(v, staff, me.role(), repo.isChargeNurse(staff), statuses, queueEntryId, c == null ? null : c.createdAt(), c == null ? null : c.id(), n + 1);
        List<NursingTaskRepository.Task> page = rows.subList(0, Math.min(n, rows.size()));
        String next = rows.size() > n ? new Cursor(page.get(page.size() - 1).dueAt(), page.get(page.size() - 1).id()).encode() : null;
        Instant now = clock.now();
        return new Page(page.stream().map(x -> view(x, now)).toList(), next);
    }

    /** Escalation job, one tenant: tasks still unacknowledged escalationMinutes after their due time are flagged once and the nurses' topic is told. */
    public int escalateOverdue(UUID tenantId) {
        return escalateOverdue(tenantId, clock.now());
    }

    int escalateOverdue(UUID tenantId, Instant now) {
        return tenantScope.run(tenantId, () -> {
            List<UUID> ids = repo.escalateOverdue(now.minus(escalationMinutes, ChronoUnit.MINUTES));
            for (UUID id : ids) {
                audit.record(tenantId, "system", null, "System", "System", null, "nursing.task_escalated", "nursing_task", id, null, Map.of("status", "open"));
                events.publish(tenantId, DomainEventType.NURSING_TASK_ESCALATED, id, Map.of("taskId", id));
            }
            return ids.size();
        });
    }

    // ---- helpers ----

    @Transactional // marker for TenancyRulesTest: every caller is already inside a transaction
    private NursingTaskRepository.Task load(UUID id) {
        return repo.find(id).orElseThrow(() -> ApiException.notFound("The nursing task was not found."));
    }

    /** The task must be open (or taken by the caller) and addressed to the caller or to the caller's role. */
    private NursingTaskRepository.Task requireEligible(UUID t, UUID staff, UUID id) {
        NursingTaskRepository.Task task = load(id);
        ActorDirectory.Actor me = actors.findActor(t, staff).orElseThrow(() -> ApiException.notFound("The staff member was not found."));
        boolean addressed = staff.equals(task.assigneeStaffId()) || (task.assigneeStaffId() == null && me.role() != null && me.role().equals(task.assigneeRole()));
        if (!addressed && !staff.equals(task.acknowledgedBy())) throw notAssignee();
        if (!"open".equals(task.status()) && !("acknowledged".equals(task.status()) && staff.equals(task.acknowledgedBy()))) throw alreadyTaken();
        return task;
    }

    private void audited(UUID t, UUID staff, String ip, String action, UUID entity, Object before, Object after) {
        ActorDirectory.Actor a = actors.findActor(t, staff).orElse(new ActorDirectory.Actor(staff, "Unknown", "Unknown", false));
        audit.record(t, "staff", staff, a.name(), a.role(), ip, action, "nursing_task", entity, before, after);
    }

    private static TaskView view(NursingTaskRepository.Task x, Instant now) {
        boolean overdue = ("open".equals(x.status()) || "acknowledged".equals(x.status())) && x.dueAt().isBefore(now);
        return new TaskView(x.id(), x.patientId(), x.patientName(), x.queueEntryId(), x.assigneeStaffId(), x.assigneeRole(), x.title(), x.details(), x.dueAt(), x.status(),
                overdue, x.escalatedAt() != null, x.acknowledgedBy(), x.acknowledgedByName(), x.acknowledgedAt(), x.completedAt(), x.completionNote(), x.declineReason(), x.createdAt());
    }

    private static ApiException alreadyTaken() {
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_TAKEN", "Already taken", "Someone already acknowledged, declined or finished this task.");
    }

    private static ApiException notAssignee() {
        return new ApiException(HttpStatus.FORBIDDEN, "NOT_ASSIGNEE", "Not the assignee", "This task is not yours.");
    }

    private static ApiException wrongState(String status) {
        return new ApiException(HttpStatus.CONFLICT, "task-state", "Wrong state", "Acknowledge the task first (current state: " + status + ").");
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
