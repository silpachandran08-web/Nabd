package com.nabd.hms.queue;

import com.nabd.hms.shared.events.consumer.EventConsumer;
import com.nabd.hms.shared.notify.NotificationPort;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ACC-032: the 'desk-exceptions' consumer group (DB ledger: exactly once in effect, inside the event's tenant transaction). Existing
 * events only. Opens: a WhatsApp hand-off. Closes: the arrival, cancellation or move of an appointment, a booking request decided,
 * a visit completed. Self check-in failures open their item in the same transaction as the attempt (SelfCheckInService), and the
 * time-based kinds come from DeskExceptionSweepJob, which also closes anything these events missed.
 * comms.handoff.requested.v1 is produced by the WhatsApp hand-off story (ACC-040); the shape read here is {conversationId}, ids only.
 */
@Component
class DeskExceptionProjector implements EventConsumer {

    static final String HANDOFF_REQUESTED = "comms.handoff.requested.v1";
    static final String MESSAGE_STATUS = "comms.message.status_changed.v1";

    private final DeskExceptions desk;
    private final DeskExceptionRepository repo;
    private final NotificationPort notifications;

    DeskExceptionProjector(DeskExceptions desk, DeskExceptionRepository repo, NotificationPort notifications) {
        this.desk = desk;
        this.repo = repo;
        this.notifications = notifications;
    }

    @Override
    public String group() {
        return "desk-exceptions";
    }

    @Override
    public Set<String> types() {
        return Set.of("scheduling.appointment.arrived.v1", "scheduling.appointment.cancelled.v1", "scheduling.appointment.rescheduled.v1",
                "scheduling.booking.routed.v1", "visit.completed.v1", HANDOFF_REQUESTED, MESSAGE_STATUS);
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.DB_LEDGER;
    }

    @Override
    public void handle(Event e) {
        switch (e.type()) {
            case HANDOFF_REQUESTED -> {
                String conv = e.data().path("conversationId").asString("");
                desk.open(e.tenantId(), DeskExceptions.HANDOFF, "warn", "conversation", conv.isEmpty() ? e.subject() : UUID.fromString(conv), Map.of());
            }
            case MESSAGE_STATUS -> reminderExpired(e);
            case "scheduling.appointment.arrived.v1", "scheduling.appointment.cancelled.v1" ->
                    desk.resolveRef(e.tenantId(), id(e, "appointmentId"), DeskExceptions.CHECKIN_FAILED, DeskExceptions.UNCONFIRMED, DeskExceptions.REMINDER_NOT_SENT);
            case "scheduling.appointment.rescheduled.v1" -> {
                String old = e.data().path("previousAppointmentId").asString("");
                if (!old.isEmpty()) desk.resolveRef(e.tenantId(), UUID.fromString(old), DeskExceptions.CHECKIN_FAILED, DeskExceptions.UNCONFIRMED, DeskExceptions.REMINDER_NOT_SENT);
            }
            case "scheduling.booking.routed.v1" -> {
                String outcome = e.data().path("outcome").asString("");
                if (outcome.equals("confirmed") || outcome.equals("declined")) desk.resolveRef(e.tenantId(), id(e, "appointmentId"), DeskExceptions.REQUEST_SLA);
            }
            default -> desk.resolveRef(e.tenantId(), id(e, "entryId"), DeskExceptions.CHECKOUT_UNPAID); // visit.completed
        }
    }

    /** COM-023 AC4: only 'expired' (the window passed, nothing was sent) raises an item; cancelled is the intended outcome of a moved or cancelled appointment, failed is a delivery matter. */
    private void reminderExpired(Event e) {
        if (!"expired".equals(e.data().path("status").asString(""))) return;
        UUID request = e.data().hasNonNull("requestId") ? UUID.fromString(e.data().path("requestId").asString())
                : e.data().hasNonNull("messageId") ? notifications.requestOfMessage(UUID.fromString(e.data().path("messageId").asString())).orElse(null) : null;
        if (request == null) return;
        repo.upcomingAppointmentOfReminder(e.tenantId(), request).ifPresent(r -> desk.open(e.tenantId(), DeskExceptions.REMINDER_NOT_SENT, "warn", "appointment",
                r.appointmentId(), Map.of("reminderKind", r.kind(), "startTime", r.startTime().toString())));
    }

    private static UUID id(Event e, String field) {
        String v = e.data().path(field).asString("");
        return v.isEmpty() ? e.subject() : UUID.fromString(v);
    }
}
