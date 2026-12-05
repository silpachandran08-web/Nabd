package com.nabd.hms.engagement.api;

import java.util.UUID;

/** COM-052: called by scheduling inside its booking transaction when a follow-up appointment is booked. */
public interface RecallBookings {

    /** Marks the patient's open recall with this doctor (or with no doctor) 'booked' and cancels any reminder about it. */
    void followUpBooked(UUID tenantId, UUID callerStaffId, UUID patientId, UUID doctorId, UUID appointmentId);

    /** COM-054: any booking route (desk, token, WhatsApp, web, waitlist): an open recall of the patient whose +-7 day window holds the slot becomes 'booked'. */
    void appointmentBooked(UUID tenantId, UUID callerStaffId, UUID patientId, UUID doctorId, UUID appointmentId, java.time.Instant start);

    /** COM-052: a cancelled follow-up reopens the recall it had closed, so the patient is not lost. */
    void appointmentCancelled(UUID tenantId, UUID callerStaffId, UUID appointmentId);

    /** A reschedule (or an accepted alternative) replaced the appointment: a recall booked on the old one follows to the new one. */
    void appointmentMoved(UUID tenantId, UUID oldAppointmentId, UUID newAppointmentId);
}
