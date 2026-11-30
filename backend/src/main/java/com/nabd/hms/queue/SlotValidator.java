package com.nabd.hms.queue;

import com.nabd.hms.shared.persistence.PrimaryOnly;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;

import static com.nabd.hms.queue.QueueModels.WorkingHoursRow;

/**
 * The one place that decides whether a time may be booked, used by staff booking, reschedule and the waitlist
 * chosen slot. Same rules as ScheduleGrid/availability: inside a working-hours block, on that block's slot
 * grid (anchored to the block start, slot must end by the block end), not a holiday, not on leave, in the future.
 * Reads the database every call (ADR-04: no cached slots at booking).
 */
@PrimaryOnly // OPS-011: safety read, never from the replica
@Component
class SlotValidator {

    private final ScheduleRepository scheduleRepo;
    private final ClinicClock clock;
    private final WaitlistRepository waitlistRepo;
    private final QueueRepository queueRepo;

    SlotValidator(ScheduleRepository scheduleRepo, ClinicClock clock, WaitlistRepository waitlistRepo, QueueRepository queueRepo) {
        this.scheduleRepo = scheduleRepo;
        this.clock = clock;
        this.waitlistRepo = waitlistRepo;
        this.queueRepo = queueRepo;
    }

    /**
     * ACC-026: every booking path (desk book, Edge booking, reschedule, waitlist chosen slot) refuses a slot that is on a live
     * waitlist offer to someone else: 409 SLOT_ON_OFFER with the offer's expiry. Takes the doctor-day lock first, the same one
     * offers and walk-in tokens use, so the check and the insert that follows cannot interleave with a new offer.
     */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void requireNoLiveOffer(UUID tenantId, UUID doctorId, Instant start, UUID exceptEntryId) {
        queueRepo.lockDoctorDay(tenantId, doctorId, clock.clinicDate(tenantId, start));
        waitlistRepo.liveOfferExpiry(tenantId, doctorId, start, exceptEntryId).ifPresent(expiresAt -> {
            throw new ApiException(HttpStatus.CONFLICT, "slot-on-offer", "Slot is on offer",
                    "This slot is currently offered to a patient on the waitlist.",
                    java.util.Map.of("code", "SLOT_ON_OFFER", "expiresAt", expiresAt.toString()));
        });
    }

    /** Returns the slot length in minutes, or throws the Problem naming the first broken rule. */
    int validate(UUID tenantId, UUID doctorId, Instant start, Instant now) {
        LocalDate date = clock.clinicDate(tenantId, start); // ACC-005: 00:30 after an evening session is still the session's day
        if (scheduleRepo.isOnLeave(doctorId, date)) {
            throw refuse("doctor-on-leave", "DOCTOR_ON_LEAVE", "Doctor on leave", "The doctor is on leave on " + date + ".");
        }
        WorkingHoursRow block = scheduleRepo.blockAt(tenantId, doctorId, start)
                .orElseThrow(() -> refuse("outside-hours", "OUTSIDE_HOURS", "Outside working hours",
                        "The doctor does not work at that time."));
        if (SessionModes.TOKEN.equals(SessionModes.modeOn(block, date))) { // ACC-011: token sessions are booked by place (AppointmentService.bookToken)
            throw refuse("token-session", "TOKEN_SESSION", "Token session", "This session sells numbered places, not times.");
        }
        int second = clock.secondOfClinicDay(tenantId, date, start);
        int offset = second - block.startSecond();
        boolean onGrid = start.getNano() == 0 && offset % (block.slotMinutes() * 60) == 0;
        if (!onGrid) {
            throw refuse("off-grid", "OFF_GRID", "Not on the slot grid",
                    "Slots start every " + block.slotMinutes() + " minutes from " + block.startTime() + ".");
        }
        if (second + block.slotMinutes() * 60 > block.endSecond()) {
            throw refuse("outside-hours", "OUTSIDE_HOURS", "Outside working hours",
                    "A full slot does not fit before the session ends at " + block.endTime() + ".");
        }
        if (ScheduleRepository.overlapsLeave(scheduleRepo.partialLeaves(tenantId, doctorId, date), second, block.slotMinutes() * 60)) { // ACC-005
            throw refuse("doctor-on-leave", "DOCTOR_ON_LEAVE", "Doctor on leave", "The doctor is on leave at that time on " + date + ".");
        }
        if (scheduleRepo.isClinicHoliday(tenantId, date)) {
            throw refuse("clinic-closed", "CLINIC_CLOSED", "Clinic closed", "The clinic is closed on " + date + ".");
        }
        var time = start.atZone(clock.zone(tenantId)).toLocalTime();
        if (!ScheduleRepository.inWindows(scheduleRepo.shortWindows(tenantId, date), time, time.plusMinutes(block.slotMinutes()))) { // ADM-028
            throw refuse("clinic-closed", "CLINIC_CLOSED", "Clinic closed", "The clinic has short hours on " + date + " and is closed at that time.");
        }
        if (scheduleRepo.reservedMinutes(block.id()).contains(ScheduleGrid.minuteOf(time))) { // ACC-012
            throw refuse("reserved-for-walkin", "RESERVED_FOR_WALKIN", "Reserved for walk-ins",
                    "This slot is kept for walk-in patients; check the patient in at the desk instead.");
        }
        if (!start.isAfter(now)) {
            throw refuse("in-past", "IN_PAST", "Time in the past", "The chosen time has already passed.");
        }
        return block.slotMinutes();
    }

    /** ACC-011: a token booking needs a working day (not leave, not a holiday) and a session that has not ended. */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY) // marker: always called inside the caller's tx
    void validateToken(UUID tenantId, UUID doctorId, WorkingHoursRow block, LocalDate date, Instant sessionEnd, Instant now) {
        if (scheduleRepo.isOnLeave(doctorId, date)) {
            throw refuse("doctor-on-leave", "DOCTOR_ON_LEAVE", "Doctor on leave", "The doctor is on leave on " + date + ".");
        }
        if (scheduleRepo.isClinicHoliday(tenantId, date)) {
            throw refuse("clinic-closed", "CLINIC_CLOSED", "Clinic closed", "The clinic is closed on " + date + ".");
        }
        if (!sessionEnd.isAfter(now)) {
            throw refuse("in-past", "IN_PAST", "Time in the past", "The session has already ended.");
        }
    }

    /** The exclusion constraint is the only integrity failure here that means "slot taken"; anything else stays a 500. */
    static ApiException slotTakenOrRethrow(org.springframework.dao.DataAccessException e) {
        String msg = String.valueOf(e.getMostSpecificCause().getMessage());
        // two concurrent overlapping inserts can deadlock inside the exclusion check; the loser is a slot-taken too
        boolean exclusionDeadlock = e instanceof org.springframework.dao.PessimisticLockingFailureException
                && msg.contains("exclusion constraint") && msg.contains("\"appointments\"");
        if (!msg.contains("ex_appointments_doctor_overlap") && !exclusionDeadlock) {
            throw e;
        }
        return new ApiException(HttpStatus.CONFLICT, "slot-taken", "Slot no longer available",
                "This doctor already has an appointment at that time.", java.util.Map.of("code", "SLOT_TAKEN"));
    }

    private static ApiException refuse(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, slug, title, detail, java.util.Map.of("code", code));
    }
}
