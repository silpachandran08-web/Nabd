package com.nabd.hms.queue;

import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-023 AC4: an expired reminder shows on the desk's exceptions inbox as 'Reminder not sent' (comms.message.status_changed consumed by Core). */
class Com023ReminderNotSentApiTest extends DeskFixtures {

    @Autowired DeskExceptionProjector projector;

    private void deliver(Clinic c, String type, UUID subject, Map<String, Object> data) {
        var node = objectMapper.valueToTree(data);
        inTenantTx(c.id(), () -> projector.handle(new EventConsumer.Event("ev:in:x", "1-0", UUID.randomUUID().toString(), type, c.id(), subject, 1, node)));
    }

    private Map<String, Object> status(UUID request, String status) {
        return Map.of("tenantId", UUID.randomUUID().toString(), "messageId", UUID.randomUUID().toString(), "requestId", request.toString(), "channel", "whatsapp", "status", status);
    }

    private UUID reminder(Clinic c, UUID appointment, String kind) {
        UUID request = UUID.randomUUID();
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO appointment_reminders (tenant_id, appointment_id, kind, request_id) VALUES (?,?,?,?)", c.id(), appointment, kind, request));
        return request;
    }

    @Test
    void anExpiredReminderOpensOneItemOnTheAppointment_andReplaysOrOtherStatusesAddNothing() {
        Clinic c = clinic("com023-exp");
        String patient = registerPatient(c, "Asha Rao", phone("com023-exp", 1));
        UUID appt = insertAppointment(c, patient, Instant.now().plus(5, ChronoUnit.HOURS), Instant.now().minus(1, ChronoUnit.DAYS));
        UUID request = reminder(c, appt, "t2h");

        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(request, "failed"));
        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(request, "cancelled"));
        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(request, "delivered"));
        assertThat(itemsFor(c, appt)).as("only an expired window raises an item").isEmpty();

        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(request, "expired"));
        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(request, "expired"));
        List<Map<String, Object>> items = itemsFor(c, appt);
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("kind", "reminder_not_sent").containsEntry("severity", "warn").containsEntry("refType", "appointment");
        assertThat((Map<String, Object>) items.get(0).get("params")).containsEntry("reminderKind", "t2h").doesNotContainKeys("patientId", "name", "phone");
        assertThat((List<String>) items.get(0).get("actions")).contains("call", "message", "resolve");
    }

    @Test
    void theItemClosesWhenTheAppointmentIsCancelled_andNoItemForARequestThatIsNotAReminderOrAPastAppointment() {
        Clinic c = clinic("com023-close");
        String patient = registerPatient(c, "Asha Rao", phone("com023-close", 1));
        UUID appt = insertAppointment(c, patient, Instant.now().plus(5, ChronoUnit.HOURS), Instant.now().minus(1, ChronoUnit.DAYS));
        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(reminder(c, appt, "t24h"), "expired"));
        assertThat(itemsFor(c, appt)).hasSize(1);
        deliver(c, "scheduling.appointment.cancelled.v1", appt, Map.of("appointmentId", appt.toString()));
        assertThat(itemsFor(c, appt)).as("closed by the cancellation").isEmpty();

        UUID past = insertAppointment(c, registerPatient(c, "Bina Rao", phone("com023-close", 2)), Instant.now().minus(1, ChronoUnit.HOURS), Instant.now().minus(2, ChronoUnit.DAYS));
        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(reminder(c, past, "t2h"), "expired"));
        assertThat(itemsFor(c, past)).as("the visit time has passed: nothing to chase").isEmpty();
        deliver(c, "comms.message.status_changed.v1", UUID.randomUUID(), status(UUID.randomUUID(), "expired")); // another module's request: no appointment behind it
        assertThat(su().queryForObject("SELECT count(*) FROM desk_exceptions WHERE tenant_id = ? AND kind = 'reminder_not_sent' AND resolved_at IS NULL", Integer.class, c.id())).isZero();
    }
}
