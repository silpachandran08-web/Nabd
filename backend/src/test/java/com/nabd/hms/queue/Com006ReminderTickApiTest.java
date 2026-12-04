package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-006: the calendar booking carries the delivery state of the latest reminder sent about it. */
class Com006ReminderTickApiTest extends ApiTestBase {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> bookingOf(Map<String, Object> day, String appointmentId) {
        for (Map<String, Object> s : (List<Map<String, Object>>) day.get("sessions"))
            for (Map<String, Object> r : (List<Map<String, Object>>) s.get("rows"))
                for (Map<String, Object> c : (List<Map<String, Object>>) r.get("cells"))
                    for (Map<String, Object> b : (List<Map<String, Object>>) c.get("bookings"))
                        if (appointmentId.equals(b.get("appointmentId"))) return b;
        throw new AssertionError("booking not on the day board");
    }

    @Test
    void theBookingShowsItsLatestReminderStatusAndNoneWhenNoReminderWasRequested() {
        SeededTenant tenant = seedTenant();
        new JdbcTemplate(superuserDataSource()).update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", tenant.id());
        SeededStaff doctor = seedStaff(tenant, seedFullAccessRole(tenant.id()), "c6@a.com", "+919611223344", false);
        String token = loginAndGetAccessToken(doctor);
        LocalDate day = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(1);
        exchange("/v1/doctors/" + doctor.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                "dayOfWeek", day.getDayOfWeek().getValue() % 7, "startTime", "08:00:00", "endTime", "18:00:00", "slotMinutes", 15)), Map.class);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Asha Rao",
                "phone", "+919771234560", "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            Instant start = day.atTime(10 + i, 0).atZone(ZoneId.of("Asia/Kolkata")).toInstant();
            ids[i] = (String) exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(token, Map.of("doctorId", doctor.id().toString(),
                    "patientId", patient, "startTime", start.toString())), Map.class).getBody().get("id");
        }
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        UUID msg = UUID.randomUUID();
        su.update("INSERT INTO whatsapp_messages (id, tenant_id, patient_id, to_phone, template_name, language, status) VALUES (?,?,?::uuid,'x','appt_reminder_24h','en','read')",
                msg, tenant.id(), patient);
        su.update("INSERT INTO notification_requests (id, tenant_id, purpose, subject_type, subject_id, recipient_patient_id, priority, channel_policy, dedupe_key, status, message_id) "
                + "VALUES (?,?,'appt_reminder_24h','appointment',?::uuid,?::uuid,'REMINDER','WHATSAPP_THEN_SMS',?,'dispatched',?)",
                UUID.randomUUID(), tenant.id(), ids[0], patient, "t24h:" + ids[0], msg);

        ResponseEntity<Map> r = exchange("/v1/schedule/day?date=" + day, HttpMethod.GET, authed(token), Map.class);
        assertThat(bookingOf(r.getBody(), ids[0])).containsEntry("reminderStatus", "read");
        assertThat(bookingOf(r.getBody(), ids[1]).get("reminderStatus")).isNull();
    }
}
