package com.nabd.hms.messaging;

import com.nabd.hms.messaging.api.ReminderStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Repository
class ReminderStatusRepository implements ReminderStatus {

    private final JdbcTemplate jdbc;

    ReminderStatusRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, String> latestByAppointment(Collection<UUID> appointmentIds) {
        Map<UUID, String> out = new HashMap<>();
        if (appointmentIds.isEmpty()) {
            return out;
        }
        jdbc.query("""
                SELECT DISTINCT ON (n.subject_id) n.subject_id,
                       CASE WHEN m.status IS NOT NULL THEN m.status
                            WHEN n.status IN ('cancelled', 'blocked') THEN 'failed' ELSE 'queued' END AS state
                FROM notification_requests n LEFT JOIN whatsapp_messages m ON m.tenant_id = n.tenant_id AND m.id = n.message_id
                WHERE n.subject_type = 'appointment' AND n.subject_id = ANY (?::uuid[])
                  AND n.purpose IN ('appt_reminder_24h', 'appt_reminder_2h', 'appt_nudge')
                ORDER BY n.subject_id, n.created_at DESC
                """, rs -> {
            out.put(rs.getObject(1, UUID.class), rs.getString(2));
        }, (Object) appointmentIds.toArray(new UUID[0]));
        return out;
    }
}
