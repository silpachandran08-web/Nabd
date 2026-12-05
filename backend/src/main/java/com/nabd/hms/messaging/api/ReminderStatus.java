package com.nabd.hms.messaging.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** COM-006: the delivery state of the latest reminder (T-24 h, T-2 h or nudge) sent about each appointment, for the calendar tick.
 * Runs in the caller's tenant transaction (RLS). Appointments with no reminder requested are absent from the map. */
public interface ReminderStatus {

    /** Values are whatsapp_messages statuses (sent, delivered, read, failed, blocked...), or queued while the send is pending. */
    Map<UUID, String> latestByAppointment(Collection<UUID> appointmentIds);
}
