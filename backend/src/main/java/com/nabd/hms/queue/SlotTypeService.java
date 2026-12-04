package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.queue.dto.SlotTypeDtos.*;
import com.nabd.hms.shared.persistence.PrimaryOnly;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ACC-014: slot types, their session rules, doctor directory filters, and the booking-time type check. */
@PrimaryOnly // the booking-time check is a safety read, never from the replica
@Service
class SlotTypeService {

    private final SlotTypeRepository repo;
    private final ScheduleRepository scheduleRepo;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    SlotTypeService(SlotTypeRepository repo, ScheduleRepository scheduleRepo, ClinicClock clock, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.scheduleRepo = scheduleRepo;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    UUID create(UUID tenantId, UUID staffId, SlotTypeWrite req) {
        if (repo.exists(tenantId, req.code())) {
            throw codeExists();
        }
        try {
            UUID id = repo.insert(tenantId, req.code(), req.labels(), req.colour());
            audit(tenantId, staffId, "schedule.slot_type_created", "slot_type", id, null, Map.of("code", req.code()));
            return id;
        } catch (DuplicateKeyException e) { // concurrent create of the same code
            throw codeExists();
        }
    }

    @Transactional
    List<SlotTypeResponse> list(UUID tenantId) {
        return repo.list(tenantId);
    }

    @Transactional
    List<RuleResponse> replaceRules(UUID tenantId, UUID staffId, UUID doctorId, UUID hoursId, RulesWrite req) {
        if (!repo.hoursBelongToDoctor(tenantId, doctorId, hoursId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found.");
        }
        for (RuleWrite r : req.rules()) {
            boolean whole = r.fromMinute() == null && r.toMinute() == null;
            boolean range = r.fromMinute() != null && r.toMinute() != null && r.fromMinute() >= 0 && r.toMinute() <= 1440 && r.fromMinute() < r.toMinute();
            if (!whole && !range) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-slot-type-rule", "Invalid slot type rule",
                        "Give both fromMinute and toMinute (0-1440, from before to) or neither for the whole session.", Map.of("code", "INVALID_RULE"));
            }
            if (!repo.exists(tenantId, r.slotType())) {
                throw unknownType(r.slotType());
            }
        }
        List<RuleResponse> before = repo.rules(tenantId, hoursId);
        repo.replaceRules(tenantId, hoursId, req.rules());
        List<RuleResponse> after = repo.rules(tenantId, hoursId);
        audit(tenantId, staffId, "schedule.slot_type_rules_replaced", "doctor_working_hours", hoursId, before, after);
        return after;
    }

    @Transactional
    ProfileResponse updateProfile(UUID tenantId, UUID staffId, UUID doctorId, ProfileWrite req) {
        if (!repo.doctorExists(tenantId, doctorId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "doctor-not-found", "Doctor not found", "doctorId does not reference a doctor in this clinic.");
        }
        ProfileResponse out = repo.upsertProfile(tenantId, doctorId, req.languages(), req.gender());
        audit(tenantId, staffId, "schedule.doctor_directory_profile_updated", "staff", doctorId, null, Map.of("languages", out.languages()));
        return out;
    }

    @Transactional
    DoctorList doctors(UUID tenantId, String specialty, String language, String slotType) {
        return new DoctorList(repo.doctors(tenantId, blank(specialty), blank(language), blank(slotType)));
    }

    /**
     * Called by the desk booking after SlotValidator accepted the time. A session with no rules covering the minute is untyped
     * (no constraint). Otherwise the booking must name a type the session allows there; a desk user may override with a reason (audited).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void require(UUID tenantId, UUID callerStaffId, UUID doctorId, Instant start, String type, String overrideReason) {
        if (type != null && !repo.exists(tenantId, type)) {
            throw unknownType(type);
        }
        var block = scheduleRepo.blockAt(tenantId, doctorId, start);
        if (block.isEmpty()) {
            return; // token sessions and unknown blocks are not typed
        }
        int minute = ScheduleGrid.minuteOf(start.atZone(clock.zone(tenantId)).toLocalTime());
        List<String> allowed = repo.allowedAt(tenantId, block.get().id(), minute);
        if (allowed.isEmpty() || (type != null && allowed.contains(type))) {
            return;
        }
        if (type != null && overrideReason != null && !overrideReason.isBlank() && callerStaffId != null) {
            audit(tenantId, callerStaffId, "schedule.slot_type_override", "doctor_working_hours", block.get().id(), Map.of("allowed", allowed),
                    Map.of("slotType", type, "reason", overrideReason.strip(), "doctorId", doctorId.toString(), "start", start.toString()));
            return;
        }
        String code = type == null ? "SLOT_TYPE_REQUIRED" : "SLOT_TYPE_MISMATCH";
        throw new ApiException(HttpStatus.BAD_REQUEST, type == null ? "slot-type-required" : "slot-type-mismatch", "Wrong visit type for this slot",
                "This session is for: " + String.join(", ", allowed) + ".", Map.of("code", code, "allowed", allowed));
    }

    private void audit(UUID tenantId, UUID staffId, String action, String entity, UUID entityId, Object before, Object after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found."));
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, action, entity, entityId, before, after);
    }

    private static ApiException codeExists() {
        return new ApiException(HttpStatus.CONFLICT, "code-exists", "Slot type code exists", "A slot type with this code already exists.", Map.of("code", "CODE_EXISTS"));
    }

    private static ApiException unknownType(String code) {
        return new ApiException(HttpStatus.BAD_REQUEST, "unknown-slot-type", "Unknown slot type", "No slot type '" + code + "' is defined.", Map.of("code", "UNKNOWN_SLOT_TYPE"));
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
