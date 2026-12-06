package com.nabd.hms.queue;

import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.queue.dto.WaitlistEntryResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.nabd.hms.queue.QueueModels.WaitlistEntryRow;
import static com.nabd.hms.queue.QueueModels.WorkingHoursRow;

/**
 * NB-099: a freed appointment slot is offered to the doctor's waitlist, oldest join first, with a
 * 15-minute window to accept. Booking a waitlist offer bypasses AppointmentService.book()'s
 * holiday/capacity checks deliberately — this exact slot already passed them once when it was
 * first booked, cancelling doesn't reopen the clinic on a holiday or change a session's cap, and
 * going straight to AppointmentRepository also sidesteps a circular dependency (AppointmentService
 * calls onSlotFreed() below, so this class can't depend back on AppointmentService).
 */
@Service
public class WaitlistService {

    private static final Logger log = LoggerFactory.getLogger(WaitlistService.class);
    private static final int OFFER_WINDOW_MINUTES = 15;
    private static final int DEFAULT_SLOT_MINUTES = 15;

    /** REC-028: entries the front desk may still book into a chosen slot (booked/cancelled are final). */
    private static final Set<String> CHOSEN_SLOT_STATUSES = Set.of("waiting", "offered", "expired");

    private final WaitlistRepository repo;
    private final AppointmentRepository appointmentRepo;
    private final ScheduleRepository scheduleRepo;
    private final QueueRepository queueRepo;
    private final TenantContext tenantContext;
    private final AuditService auditService;

    private final ClinicClock clock;
    private final SlotValidator slotValidator;

    private final ActorDirectory actors;
    private final EventPublisher events;
    private final com.nabd.hms.engagement.api.RecallBookings recalls; // COM-054
    private final int minLeadMinutes;
    private final int offerFanout;

    WaitlistService(WaitlistRepository repo, AppointmentRepository appointmentRepo, ScheduleRepository scheduleRepo,
                     QueueRepository queueRepo, TenantContext tenantContext, AuditService auditService, ClinicClock clock,
                     SlotValidator slotValidator, ActorDirectory actors, EventPublisher events,
                     @org.springframework.beans.factory.annotation.Value("${app.waitlist.min-lead-minutes:30}") int minLeadMinutes,
                     // ACC-027: 1 = one offer at a time in queue order (default); 3 = "offer to the top 3, first accept wins"
                     @org.springframework.beans.factory.annotation.Value("${app.waitlist.offer-fanout:1}") int offerFanout,
                     com.nabd.hms.engagement.api.RecallBookings recalls) {
        this.recalls = recalls;
        this.minLeadMinutes = minLeadMinutes;
        this.offerFanout = Math.max(1, offerFanout);
        this.actors = actors;
        this.events = events;
        this.slotValidator = slotValidator;
        this.clock = clock;
        this.repo = repo;
        this.appointmentRepo = appointmentRepo;
        this.scheduleRepo = scheduleRepo;
        this.queueRepo = queueRepo;
        this.tenantContext = tenantContext;
        this.auditService = auditService;
    }

    @Transactional
    public WaitlistEntryResponse join(UUID tenantId, UUID doctorId, UUID patientId) {
        tenantContext.set(tenantId);
        AppointmentService.requirePatientAndDoctor(appointmentRepo, tenantId, patientId, doctorId);
        try {
            UUID id = repo.insert(tenantId, doctorId, patientId);
            log.info("patient {} joined waitlist {} for doctor {}", patientId, id, doctorId);
            return toResponse(repo.findById(tenantId, id).orElseThrow());
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "already-waitlisted", "Already on the waitlist",
                    "This patient is already waiting for this doctor.");
        }
    }

    @Transactional
    public List<WaitlistEntryResponse> list(UUID tenantId, UUID doctorId) {
        tenantContext.set(tenantId);
        expireAndCascade(tenantId, doctorId);
        return repo.listForDoctor(tenantId, doctorId).stream().map(this::toResponse).toList();
    }

    /** Called from AppointmentService.cancel() right after a slot is freed. */
    @Transactional
    void onSlotFreed(UUID tenantId, UUID doctorId, Instant freedSlotStart) {
        expireAndCascade(tenantId, doctorId);
        if (!offerable(freedSlotStart)) { // ACC-026: a missed 10:00 cancelled at 14:00 is not for sale
            log.info("freed slot {} of doctor {} starts within {} min or is past: not offered", freedSlotStart, doctorId, minLeadMinutes);
            return;
        }
        queueRepo.lockDoctorDay(tenantId, doctorId, clock.clinicDate(tenantId, freedSlotStart)); // same lock as booking
        if (!repo.hasLiveOffer(tenantId, doctorId, freedSlotStart)) {
            offerSlot(tenantId, doctorId, freedSlotStart);
        }
    }

    /**
     * ACC-027: offers the slot to the next eligible waiting entries (one, or the top {@code offerFanout} in broadcast mode), 15 minutes each,
     * and publishes scheduling.waitlist.offer_made.v1 per offer (the Edge sends the WhatsApp buttons for chat entries). Caller holds the doctor-day lock.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private void offerSlot(UUID tenantId, UUID doctorId, Instant slot) {
        java.time.LocalTime local = slot.atZone(clock.zone(tenantId)).toLocalTime();
        for (WaitlistEntryRow next : repo.findEligible(tenantId, doctorId, slot, clock.clinicDate(tenantId, slot), local, offerFanout)) {
            Instant expiresAt = clock.now().plus(OFFER_WINDOW_MINUTES, ChronoUnit.MINUTES);
            UUID offerId = repo.offer(tenantId, next.id(), doctorId, slot, expiresAt);
            if (offerId == null) {
                continue;
            }
            events.publish(tenantId, DomainEventType.WAITLIST_OFFER_MADE, offerId, Map.of("offerId", offerId, "waitlistEntryId", next.id(),
                    "doctorId", doctorId, "slotStart", slot, "expiresAt", expiresAt));
            log.info("waitlist entry {} offered freed slot {} for doctor {}, expires {}", next.id(), slot, doctorId, expiresAt);
        }
    }

    /** ACC-026: only a slot that starts at least the minimum lead time from now may be offered. */
    private boolean offerable(Instant slotStart) {
        return slotStart.isAfter(clock.now().plus(minLeadMinutes, ChronoUnit.MINUTES));
    }

    /** ACC-026: the expiry job's per-tenant step (bound tenant): closes every lapsed offer and passes its slot on, without anyone opening the list. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    int expireDue(UUID tenantId) {
        List<UUID> doctors = repo.doctorsWithStaleOffers(tenantId);
        doctors.forEach(d -> expireAndCascade(tenantId, d));
        return doctors.size();
    }

    /** Closes out any offer past its 15-minute window and re-offers each lapsed slot to whoever is next in line (once per slot, even in broadcast mode). */
    private void expireAndCascade(UUID tenantId, UUID doctorId) {
        if (doctorId == null) {
            return;
        }
        java.util.Set<Instant> slots = new java.util.LinkedHashSet<>();
        for (WaitlistEntryRow stale : repo.findStaleOffers(tenantId, doctorId)) {
            repo.markExpired(tenantId, stale.id());
            repo.closeOffers(tenantId, stale.id(), "expired");
            log.info("waitlist offer {} expired unaccepted (patient {}, slot {})", stale.id(), stale.patientId(), stale.offeredSlotStart());
            if (offerable(stale.offeredSlotStart())) {
                slots.add(stale.offeredSlotStart());
            }
        }
        for (Instant slot : slots) {
            if (!repo.hasLiveOffer(tenantId, doctorId, slot)) {
                offerSlot(tenantId, doctorId, slot);
            }
        }
    }

    @Transactional
    public WaitlistEntryResponse accept(UUID tenantId, UUID callerStaffId, UUID id) {
        return accept(tenantId, callerStaffId, id, null);
    }

    /**
     * chosenSlotStart null = accept the offered slot (unchanged NB-099 behaviour). Non-null (REC-028) = book
     * this entry into that slot instead; if it equals the entry's live offer it is the plain accept.
     */
    @Transactional
    public WaitlistEntryResponse accept(UUID tenantId, UUID callerStaffId, UUID id, Instant chosenSlotStart) {
        tenantContext.set(tenantId);
        WaitlistEntryRow entry = repo.findById(tenantId, id).orElseThrow(ApiException::notFound);
        expireAndCascade(tenantId, entry.doctorId());
        entry = repo.findById(tenantId, id).orElseThrow(ApiException::notFound); // re-read: may have just expired/cascaded above

        if (chosenSlotStart != null
                && !("offered".equals(entry.status()) && chosenSlotStart.equals(entry.offeredSlotStart()))) {
            return bookChosenSlot(tenantId, callerStaffId, entry, chosenSlotStart);
        }

        if ("expired".equals(entry.status())) { // ACC-026: 410, the offer ran out
            throw new ApiException(HttpStatus.GONE, "offer-expired", "Offer expired",
                    "This waitlist offer has expired.", Map.of("code", "OFFER_EXPIRED"));
        }
        if (!"offered".equals(entry.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "offer-expired", "Offer no longer available",
                    "This waitlist offer has expired or was already used.");
        }
        if (!entry.offeredSlotStart().isAfter(clock.now())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "in-past", "Time in the past",
                    "The offered slot has already started.", Map.of("code", "IN_PAST"));
        }

        int slotMinutes = resolveSlotMinutes(tenantId, entry.doctorId(), entry.offeredSlotStart());
        Instant end = entry.offeredSlotStart().plus(slotMinutes, ChronoUnit.MINUTES);
        UUID appointmentId;
        try {
            appointmentId = appointmentRepo.insert(tenantId, entry.patientId(), entry.doctorId(), entry.offeredSlotStart(), end, false, "system");
        } catch (DataIntegrityViolationException | org.springframework.dao.PessimisticLockingFailureException e) {
            // vanishingly unlikely (the slot was free the moment it was offered) but never silently drop the claim
            throw SlotValidator.slotTakenOrRethrow(e);
        }
        if (!repo.claimOffer(tenantId, id, appointmentId)) {
            // lost the race against expiry between the check above and this claim — undo the booking
            appointmentRepo.cancel(tenantId, appointmentId, "waitlist-offer-expired");
            throw new ApiException(HttpStatus.CONFLICT, "offer-expired", "Offer no longer available",
                    "This waitlist offer has expired or was already used.");
        }
        settleAccepted(tenantId, entry, entry.offeredSlotStart(), appointmentId);
        log.info("waitlist entry {} accepted by {}: appointment {} booked for patient {} with doctor {}",
                id, callerStaffId, appointmentId, entry.patientId(), entry.doctorId());
        return toResponse(repo.findById(tenantId, id).orElseThrow());
    }

    /** Every booking path publishes scheduling.appointment.booked.v1 (COM-054); same payload as AppointmentService. */
    private void publishBooked(UUID tenantId, UUID appointmentId, UUID doctorId, Instant start) {
        events.publish(tenantId, DomainEventType.APPOINTMENT_BOOKED, appointmentId,
                Map.of("appointmentId", appointmentId, "doctorId", doctorId, "startTime", start, "status", "scheduled"));
    }

    /**
     * REC-028: the front desk books a waitlisted patient into a slot it chose. Same rules as
     * AppointmentService.book() (clinic holiday 400, session cap 409 session-full, the DB unique index for a taken
     * slot 409 slot-taken), duplicated here because this class cannot depend on AppointmentService (it
     * calls onSlotFreed()). On top of those: the slot must be in the future, and a slot currently offered to
     * someone else on the waitlist is refused (409 slot-on-offer) so the single-accept rule holds. If this
     * entry itself held a live offer of a different slot, that slot passes to the next waiting patient.
     */
    private WaitlistEntryResponse bookChosenSlot(UUID tenantId, UUID callerStaffId, WaitlistEntryRow entry, Instant slotStart) {
        if (!CHOSEN_SLOT_STATUSES.contains(entry.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "waitlist-entry-closed", "Waitlist entry closed",
                    "This waitlist entry was already booked or removed.");
        }
        UUID doctorId = entry.doctorId();
        ZoneId zone = clock.zone(tenantId);
        int slotMinutes = slotValidator.validate(tenantId, doctorId, slotStart, clock.now());
        slotValidator.requireNoLiveOffer(tenantId, doctorId, slotStart, entry.id());
        enforceSessionCapacity(tenantId, doctorId, slotStart, zone);

        Instant end = slotStart.plus(slotMinutes, ChronoUnit.MINUTES);
        UUID appointmentId;
        try {
            appointmentId = appointmentRepo.insert(tenantId, entry.patientId(), doctorId, slotStart, end, false, "system");
        } catch (DataIntegrityViolationException | org.springframework.dao.PessimisticLockingFailureException e) {
            log.warn("waitlist chosen-slot conflict: doctor {} already booked at {}", doctorId, slotStart);
            throw SlotValidator.slotTakenOrRethrow(e);
        }
        if (!repo.claimForChosenSlot(tenantId, entry.id(), appointmentId)) {
            appointmentRepo.cancel(tenantId, appointmentId, "waitlist-entry-closed");
            throw new ApiException(HttpStatus.CONFLICT, "waitlist-entry-closed", "Waitlist entry closed",
                    "This waitlist entry was already booked or removed.");
        }
        publishBooked(tenantId, appointmentId, doctorId, slotStart);
        if ("offered".equals(entry.status()) && entry.offeredSlotStart() != null) {
            // the slot this entry was holding is free again: offer it on, exactly as an expiry would
            Instant releasedSlot = entry.offeredSlotStart();
            repo.closeOffers(tenantId, entry.id(), "expired");
            if (offerable(releasedSlot) && !repo.hasLiveOffer(tenantId, doctorId, releasedSlot)) {
                offerSlot(tenantId, doctorId, releasedSlot);
            }
        }
        // ids and the slot only: no patient name or phone in the audit row
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", "booked");
        after.put("appointmentId", appointmentId.toString());
        after.put("doctorId", doctorId.toString());
        after.put("patientId", entry.patientId().toString());
        after.put("slotStart", slotStart.toString());
        audit(tenantId, callerStaffId, "waitlist.booked_chosen_slot", entry.id(), Map.of("status", entry.status()), after);
        log.info("waitlist entry {} booked by {} into chosen slot {}: appointment {} with doctor {}",
                entry.id(), callerStaffId, slotStart, appointmentId, doctorId);
        return toResponse(repo.findById(tenantId, entry.id()).orElseThrow());
    }

    /** Same NB-098 rule and advisory lock as AppointmentService.enforceSessionCapacity(). */
    private void enforceSessionCapacity(UUID tenantId, UUID doctorId, Instant start, ZoneId zone) {
        LocalDate date = clock.clinicDate(tenantId, start);
        Optional<WorkingHoursRow> block = scheduleRepo.blockAt(tenantId, doctorId, start);
        if (block.isEmpty() || block.get().maxPatients() == null) {
            return;
        }
        queueRepo.lockDoctorDay(tenantId, doctorId, date);
        int occupancy = scheduleRepo.countSessionOccupancy(tenantId, doctorId, date, block.get());
        if (occupancy >= block.get().maxPatients()) {
            throw new ApiException(HttpStatus.CONFLICT, "session-full", "Session is full",
                    "This session has reached its patient cap (walk-ins and bookings counted together).", Map.of("code", "SESSION_FULL"));
        }
    }

    private void audit(UUID tenantId, UUID callerStaffId, String action, UUID entityId, Object before, Object after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, callerStaffId).orElseThrow(ApiException::notFound);
        auditService.record(tenantId, "staff", callerStaffId, actor.name(), actor.role(), null,
                action, "waitlist_entry", entityId, before, after);
    }

    // ---- ACC-027: the chat side (Patient Access Edge, internal API) --------------------------------------------------

    public record ChatJoin(UUID waitlistEntryId, int position) {
    }

    public record ChatAccept(UUID appointmentId, String status) {
    }

    /** Self-join from chat: one doctor, or any doctor of a specialty, on a day, with an optional time window. A duplicate is 409 ALREADY_ON_WAITLIST. */
    @Transactional
    public ChatJoin joinFromChat(UUID tenantId, UUID patientId, UUID doctorId, String specialtyCode, LocalDate date,
                                 LocalTime windowStart, LocalTime windowEnd) {
        String specialty = specialtyCode == null || specialtyCode.isBlank() ? null : specialtyCode.trim();
        if ((doctorId == null) == (specialty == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Give either doctorId or specialtyCode.");
        }
        if (date.isBefore(clock.clinicDate(tenantId))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "in-past", "Date in the past", "The waitlist day has already passed.", Map.of("code", "IN_PAST"));
        }
        if (windowStart != null && windowEnd != null && !windowStart.isBefore(windowEnd)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "windowStart must be before windowEnd.");
        }
        if (!appointmentRepo.patientExists(tenantId, patientId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "patient-not-found", "Patient not found", "patientRef does not reference a patient in this clinic.");
        }
        if (doctorId != null && !appointmentRepo.doctorExists(tenantId, doctorId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "doctor-not-found", "Doctor not found", "doctorId does not reference a doctor in this clinic.");
        }
        try {
            UUID id = repo.insertChat(tenantId, doctorId, specialty, patientId, date, windowStart, windowEnd);
            log.info("waitlist entry {} joined from chat (scope {})", id, doctorId == null ? "day" : "doctor");
            return new ChatJoin(id, repo.position(tenantId, id));
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "already-on-waitlist", "Already on the waitlist",
                    "This patient is already on the waitlist for that doctor and day.", Map.of("code", "ALREADY_ON_WAITLIST"));
        }
    }

    /**
     * The patient taps "Take it". Exactly one accept wins per slot: the doctor-day lock serialises broadcast accepts, the open->accepted flip
     * is a compare-and-set in the offers table (check in the WHERE clause, so a lapsed offer cannot win) and a unique index allows one accepted
     * offer per doctor and slot. 410 OFFER_EXPIRED when the 15 minutes ran out, 409 OFFER_TAKEN when another patient won (the loser stays waiting).
     * Replaying a won accept returns the same booking.
     */
    @Transactional
    public ChatAccept acceptFromChat(UUID tenantId, UUID entryId, UUID expectedPatientId, Instant slotStart, String actorLabel) {
        WaitlistEntryRow entry = repo.findById(tenantId, entryId).orElseThrow(ApiException::notFound);
        if (expectedPatientId != null && !expectedPatientId.equals(entry.patientId())) {
            throw ApiException.notFound(); // another person's entry looks like a missing one
        }
        if ("booked".equals(entry.status()) && entry.bookedAppointmentId() != null && slotStart.equals(entry.offeredSlotStart())) {
            return new ChatAccept(entry.bookedAppointmentId(), "CONFIRMED"); // replay
        }
        var probe = repo.findOffer(tenantId, entryId, slotStart).orElseThrow(ApiException::notFound);
        UUID doctorId = probe.doctorId();
        queueRepo.lockDoctorDay(tenantId, doctorId, clock.clinicDate(tenantId, slotStart)); // same lock as booking and broadcast accepts
        var offer = repo.lockOffer(tenantId, entryId, slotStart).orElseThrow(ApiException::notFound); // re-read: the winner may have committed while we waited
        entry = repo.findById(tenantId, entryId).orElseThrow(ApiException::notFound);
        if ("booked".equals(entry.status()) && entry.bookedAppointmentId() != null && slotStart.equals(entry.offeredSlotStart())) {
            return new ChatAccept(entry.bookedAppointmentId(), "CONFIRMED");
        }
        if ("lost".equals(offer.status()) || "accepted".equals(offer.status())) {
            throw offerTaken();
        }
        if (!"open".equals(offer.status()) || !offer.expiresAt().isAfter(clock.now())) {
            throw new ApiException(HttpStatus.GONE, "offer-expired", "Offer expired", "This waitlist offer has expired.", Map.of("code", "OFFER_EXPIRED"));
        }
        if (!slotStart.isAfter(clock.now())) { // never book into the past
            throw new ApiException(HttpStatus.BAD_REQUEST, "in-past", "Time in the past", "The offered slot has already started.", Map.of("code", "IN_PAST"));
        }
        if (!repo.acceptOffer(tenantId, offer.id())) {
            throw offerTaken();
        }
        int slotMinutes = resolveSlotMinutes(tenantId, doctorId, slotStart);
        UUID appointmentId;
        try {
            appointmentId = appointmentRepo.insert(tenantId, entry.patientId(), doctorId, slotStart, slotStart.plus(slotMinutes, ChronoUnit.MINUTES), false, "system");
        } catch (DataIntegrityViolationException | org.springframework.dao.PessimisticLockingFailureException e) {
            throw offerTaken(); // the slot went to someone else by another route; the transaction rolls the offer flip back
        }
        if (!repo.claimOffer(tenantId, entryId, appointmentId)) {
            throw new ApiException(HttpStatus.GONE, "offer-expired", "Offer expired", "This waitlist offer has expired.", Map.of("code", "OFFER_EXPIRED"));
        }
        WaitlistEntryRow booked = new WaitlistEntryRow(entry.id(), doctorId, entry.patientId(), entry.patientName(), entry.joinedAt(), "booked", slotStart,
                entry.offerExpiresAt(), appointmentId, entry.channel(), entry.scope(), entry.preferredDate(), entry.windowStart(), entry.windowEnd());
        settleAccepted(tenantId, booked, slotStart, appointmentId);
        // ids only: no patient name or phone in the audit row
        auditService.record(tenantId, "system", null, "patient via edge", actorLabel, null, "waitlist.accepted_via_chat", "waitlist_entry", entryId,
                Map.of("status", "offered"), Map.of("status", "booked", "appointmentId", appointmentId.toString(), "doctorId", doctorId.toString(), "slotStart", slotStart.toString()));
        log.info("waitlist entry {} accepted from chat: appointment {} with doctor {}", entryId, appointmentId, doctorId);
        return new ChatAccept(appointmentId, "CONFIRMED");
    }

    /** "No thanks": the offer closes, the patient keeps waiting and the slot goes to the next in line at once. */
    @Transactional
    public void declineFromChat(UUID tenantId, UUID entryId, UUID expectedPatientId, Instant slotStart) {
        WaitlistEntryRow entry = repo.findById(tenantId, entryId).orElseThrow(ApiException::notFound);
        if (expectedPatientId != null && !expectedPatientId.equals(entry.patientId())) {
            throw ApiException.notFound();
        }
        var probe = repo.findOffer(tenantId, entryId, slotStart).orElseThrow(ApiException::notFound);
        queueRepo.lockDoctorDay(tenantId, probe.doctorId(), clock.clinicDate(tenantId, slotStart)); // advisory lock first, then the row
        var offer = repo.lockOffer(tenantId, entryId, slotStart).orElseThrow(ApiException::notFound);
        if (!"open".equals(offer.status())) {
            return; // already decided: nothing to undo
        }
        repo.declineOffer(tenantId, entryId, offer.id());
        if (offerable(slotStart) && !repo.hasLiveOffer(tenantId, offer.doctorId(), slotStart)) {
            offerSlot(tenantId, offer.doctorId(), slotStart);
        }
    }

    private static ApiException offerTaken() {
        return new ApiException(HttpStatus.CONFLICT, "offer-taken", "Offer taken", "Another patient took this slot; you are still on the waitlist.",
                Map.of("code", "OFFER_TAKEN"));
    }

    /** After an entry booked its offered slot: broadcast losers go back to waiting, and the booking and acceptance events go out. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    private void settleAccepted(UUID tenantId, WaitlistEntryRow entry, Instant slot, UUID appointmentId) {
        UUID doctorId = entry.doctorId();
        repo.lockOffer(tenantId, entry.id(), slot).ifPresent(o -> {
            if ("open".equals(o.status())) {
                repo.acceptOffer(tenantId, o.id());
            }
            events.publish(tenantId, DomainEventType.WAITLIST_OFFER_ACCEPTED, o.id(), Map.of("offerId", o.id(), "appointmentId", appointmentId));
        });
        repo.loseOtherOffers(tenantId, doctorId, slot, entry.id());
        recalls.appointmentBooked(tenantId, null, entry.patientId(), doctorId, appointmentId, slot);
        publishBooked(tenantId, appointmentId, doctorId, slot);
    }

    @Transactional
    public void cancelMembership(UUID tenantId, UUID id) {
        tenantContext.set(tenantId);
        repo.findById(tenantId, id).orElseThrow(ApiException::notFound);
        repo.cancelMembership(tenantId, id);
    }

    private int resolveSlotMinutes(UUID tenantId, UUID doctorId, Instant start) {
        return scheduleRepo.blockAt(tenantId, doctorId, start)
                .map(WorkingHoursRow::slotMinutes)
                .orElse(DEFAULT_SLOT_MINUTES);
    }

    private WaitlistEntryResponse toResponse(WaitlistEntryRow row) {
        return new WaitlistEntryResponse(row.id(), row.doctorId(), row.patientId(), row.patientName(), row.joinedAt(),
                row.status(), row.offeredSlotStart(), row.offerExpiresAt(), row.bookedAppointmentId(),
                row.channel(), row.scope(), row.preferredDate(), row.windowStart(), row.windowEnd());
    }
}
