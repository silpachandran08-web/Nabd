package com.nabd.hms.queue;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/** ACC-012: the doctor's open queue in call order. Shared by CallOrderService and the ETA engine (which cannot depend on CallOrderService: QueueService -> EtaService). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class CallOrderResolver {
    private final QueueRepository queueRepo;
    private final ScheduleRepository scheduleRepo;

    CallOrderResolver(QueueRepository queueRepo, ScheduleRepository scheduleRepo) {
        this.queueRepo = queueRepo;
        this.scheduleRepo = scheduleRepo;
    }

    List<CallOrderPolicy.Placed> order(UUID tenantId, UUID doctorId, LocalDate day, Instant now, ZoneId zone) {
        CallOrderPolicy.Rules rules = scheduleRepo.blockAt(tenantId, doctorId, now).map(b -> {
            CallOrderPolicy.Mode mode = switch (b.walkinMode()) {
                case "reserved_only" -> CallOrderPolicy.Mode.RESERVED_ONLY;
                case "none" -> CallOrderPolicy.Mode.NONE;
                default -> CallOrderPolicy.Mode.INTERLEAVE;
            };
            return new CallOrderPolicy.Rules(mode, b.walkinRatio(), b.lateGraceMinutes(), scheduleRepo.reservedMinutes(b.id()));
        }).orElse(CallOrderPolicy.Rules.defaults());
        return CallOrderPolicy.order(queueRepo.openCandidates(tenantId, doctorId, day), rules.withSince(queueRepo.bookedSinceWalkin(tenantId, doctorId, day)), zone);
    }
}
