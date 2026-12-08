package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.OrganizationConfig;
import com.nabd.hms.queue.dto.CallNextResponse;
import com.nabd.hms.queue.dto.QueueEntryResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;


/** ACC-012: applies {@link CallOrderPolicy} to a doctor's open queue: call-next, and position / reason / expected range for lists. */
@Service
public class CallOrderService {

    private final QueueRepository queueRepo;
    private final ScheduleRepository scheduleRepo;
    private final DoctorSessionRepository sessionRepo;
    private final QueueService queueService;
    private final OrganizationConfig departments;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EtaService eta;
    private final CallOrderResolver resolver;

    CallOrderService(QueueRepository queueRepo, ScheduleRepository scheduleRepo, DoctorSessionRepository sessionRepo,
                     QueueService queueService, OrganizationConfig departments, TenantContext tenantContext, ClinicClock clock,
                     AuditService audit, ActorDirectory actors, EtaService eta, CallOrderResolver resolver) {
        this.eta = eta;
        this.resolver = resolver;
        this.queueRepo = queueRepo;
        this.scheduleRepo = scheduleRepo;
        this.sessionRepo = sessionRepo;
        this.queueService = queueService;
        this.departments = departments;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    /** The doctor's open queue in call order, under the session rules covering "now" (defaults when no session covers it). */
    private List<CallOrderPolicy.Placed> order(UUID tenantId, UUID doctorId, LocalDate day, ZoneId zone) {
        return resolver.order(tenantId, doctorId, day, clock.now(), zone);
    }

    @Transactional
    public CallNextResponse callNext(UUID callerStaffId, UUID doctorId, UUID expectedHeadId) {
        UUID tenantId = tenantContext.current(); // bound at transaction start (PLT-019)
        if (!queueRepo.staffExists(tenantId, doctorId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "doctor-not-found", "Doctor not found", "That doctor doesn't exist in this clinic.");
        }
        LocalDate day = clock.clinicDate(tenantId);
        if (sessionRepo.latest(tenantId, doctorId, day).map(s -> "paused".equals(s.state())).orElse(false)) {
            throw conflict("queue-paused", "QUEUE_PAUSED", "Queue paused", "The doctor has paused the queue.");
        }
        queueRepo.lockDoctorDay(tenantId, doctorId, day); // two taps / two desks serialise here; the status CAS below is the backstop
        var waiting = queueRepo.listForDay(tenantId, doctorId, null, day, false).stream()
                .filter(e -> "waiting".equals(e.status())).map(e -> e.id()).collect(java.util.stream.Collectors.toSet());
        var head = order(tenantId, doctorId, day, clock.zone(tenantId)).stream().filter(p -> waiting.contains(p.id())).findFirst()
                .orElseThrow(() -> conflict("queue-empty", "QUEUE_EMPTY", "Queue empty", "Nobody is waiting for this doctor."));
        if (expectedHeadId != null && !expectedHeadId.equals(head.id())) {
            throw conflict("stale-head", "STALE_HEAD", "Queue changed", "The next patient is no longer the one your screen shows.");
        }
        var entry = queueRepo.findById(tenantId, head.id()).orElseThrow();
        List<String> sequence = departments.resolveStatusSequence(tenantId, entry.departmentId());
        int at = sequence.indexOf("waiting");
        String next = at >= 0 && at + 1 < sequence.size() ? sequence.get(at + 1) : "in_consult";
        QueueEntryResponse moved = queueService.move(tenantId, callerStaffId, head.id(), "waiting", next, head.reason());
        String shown = head.lateAsWalkin() && !"priority".equals(head.reason()) ? CallOrderPolicy.LATE_TEXT : head.reason();
        queueRepo.markCalled(tenantId, doctorId, day, head.id(), shown);
        var actor = actors.findActor(tenantId, callerStaffId).orElseThrow();
        audit.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), null, "queue.call_next", "queue_entry", head.id(), null,
                Map.of("doctorId", doctorId, "reason", head.reason())); // priority calls are the audited override
        return new CallNextResponse(withPlacement(moved, null, shown, null), head.reason());
    }

    /** Position (1 = next), why-here and an expected range for each still-open entry of each doctor-day; other entries come back unchanged. */
    @Transactional
    public List<QueueEntryResponse> annotate(List<QueueEntryResponse> entries) {
        return entries.isEmpty() ? entries : annotate(tenantContext.current(), entries);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // marker: always called inside the caller's tx
    private List<QueueEntryResponse> annotate(UUID tenantId, List<QueueEntryResponse> entries) {
        ZoneId zone = clock.zone(tenantId);
        Map<UUID, CallOrderPolicy.Placed> byId = new HashMap<>();
        Map<UUID, Integer> pos = new HashMap<>();
        Map<UUID, String> rangeById = new HashMap<>();
        for (var key : entries.stream().map(e -> List.of(e.doctorId(), e.queueDate())).distinct().toList()) {
            UUID doctorId = (UUID) key.get(0);
            var placed = order(tenantId, doctorId, (LocalDate) key.get(1), zone);
            for (int i = 0; i < placed.size(); i++) {
                pos.put(placed.get(i).id(), i + 1);
                byId.put(placed.get(i).id(), placed.get(i));
            }
            if (!placed.isEmpty()) { // ACC-017: the real range from the ETA projection (p50-p80, 5-minute grid)
                for (var r : eta.day(doctorId, (LocalDate) key.get(1)).results()) if (r.entryId() != null) rangeById.put(r.entryId(), eta.label(r));
            }
        }
        return entries.stream().map(e -> {
            Integer p = pos.get(e.id());
            if (p == null) return e;
            var pl = byId.get(e.id());
            String why = pl.lateAsWalkin() && !"priority".equals(pl.reason()) ? CallOrderPolicy.LATE_TEXT : pl.reason();
            return withPlacement(e, p, why, rangeById.get(e.id()));
        }).toList();
    }

    /** Check-in without the placement read: callers annotate AFTER commit so the doctor-day lock is not held for the ETA/placement reads (ACC-003; two tenant binds, OPS-020 budget re-measured). */
    @Transactional
    public QueueEntryResponse checkIn(UUID tenantId, UUID callerStaffId, com.nabd.hms.queue.dto.CheckInRequest req) {
        return queueService.checkIn(tenantId, callerStaffId, req);
    }

    private static QueueEntryResponse withPlacement(QueueEntryResponse e, Integer position, String reason, String range) {
        return new QueueEntryResponse(e.id(), e.appointmentId(), e.patientId(), e.doctorId(), e.departmentId(), e.parentQueueEntryId(),
                e.encounterId(), e.encounterClass(), e.currentStage(), e.workflowDefinitionId(), e.queueDate(), e.tokenNumber(), e.status(),
                e.priority(), e.priorityReason(), e.priorityFlaggedBy(), e.priorityFlaggedAt(), e.priorityAcknowledgedBy(),
                e.priorityAcknowledgedAt(), e.source(), e.presentingComplaint(), e.paymentMode(), e.createdAt(), e.transferReason(),
                e.transferReasonNote(), e.ageYears(), e.gender(), e.doctorName(), e.waitMinutes(), e.visitType(), e.appointmentStatus(),
                position, reason, range);
    }

    private static ApiException conflict(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.CONFLICT, slug, title, detail, Map.of("code", code));
    }
}
