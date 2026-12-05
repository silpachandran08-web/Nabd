package com.nabd.hms.queue.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Clinic Operations → Schedule (DESIGN.md "Schedule & Appointments"): one day as a grid of
 * sessions × rows × doctors, computed server-side in the clinic's own timezone. Times are the
 * clinic's wall clock ("HH:mm"); slotStart is the exact instant a booking at that cell would use.
 */
public record ScheduleDayResponse(
        LocalDate date,
        boolean today,
        String timezone,
        String holiday,                 // clinic holiday name, or null
        List<Doctor> doctors,
        List<Session> sessions,
        Counts counts
) {
    public record Doctor(UUID id, String name, String department, boolean onLeave, String leaveReason, boolean worksToday) {
    }

    /** A contiguous band of working time (e.g. Morning 09:00–12:00); rows step by its smallest slot length. */
    public record Session(String label, String start, String end, int stepMinutes, List<Row> rows) {
    }

    public record Row(String time, List<Cell> cells) {
    }

    /**
     * kind: booked (bookings non-empty) · available (bookable, slotStart set) · past (working time
     * already gone) · occupied (inside a longer appointment or between a doctor's slot boundaries)
     * · break (outside this doctor's hours but inside the session) · off (doctor doesn't work this
     * weekday) · leave (doctor on leave).
     */
    public record Cell(UUID doctorId, String kind, Instant slotStart, List<Booking> bookings) {
    }

    /** visitType: appointment · follow_up · walk_in · transfer. status: the queue status once the
     * patient has arrived (token set), otherwise the appointment's own status. */
    public record Booking(UUID appointmentId, UUID queueEntryId, UUID patientId, String patientName, String visitType,
                          String time, Integer token, String status, String actedByRelation,
                          /** COM-043: reminder cascade state (none, nudged, confirmed, unconfirmed_flagged); null for walk-ins. */
                          String confirmationState,
                          /** COM-006: delivery state of the latest reminder (sent, delivered, read, failed, queued); null when none was requested. */
                          String reminderStatus,
                          /** ACC-011: 'token' for a numbered place in a token session (sessionToken is its number, no fixed time); else 'slot'. */
                          String bookingKind, Integer sessionToken) {
        public Booking(UUID appointmentId, UUID queueEntryId, UUID patientId, String patientName, String visitType, String time, Integer token,
                       String status, String actedByRelation, String confirmationState) {
            this(appointmentId, queueEntryId, patientId, patientName, visitType, time, token, status, actedByRelation, confirmationState, null, null, null);
        }

        public Booking(UUID appointmentId, UUID queueEntryId, UUID patientId, String patientName, String visitType, String time, Integer token,
                       String status, String actedByRelation) {
            this(appointmentId, queueEntryId, patientId, patientName, visitType, time, token, status, actedByRelation, null, null, null, null);
        }

        /** IDC-011: actedByRelation is who booked or checked in on the patient's behalf ("daughter"); null when the patient came themselves. */
        public Booking(UUID appointmentId, UUID queueEntryId, UUID patientId, String patientName, String visitType, String time, Integer token, String status) {
            this(appointmentId, queueEntryId, patientId, patientName, visitType, time, token, status, null);
        }
    }

    public record Counts(int appointments, int walkIns, int freeSlots) {
    }
}
