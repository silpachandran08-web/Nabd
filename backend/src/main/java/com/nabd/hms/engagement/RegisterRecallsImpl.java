package com.nabd.hms.engagement;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.engagement.api.RegisterRecalls;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/** CLN-046: the recall for an overdue chronic-register review. One per enrolment while the earlier one is still open. */
@Service
class RegisterRecallsImpl implements RegisterRecalls {

    private final JdbcTemplate jdbc;
    private final EventPublisher events;

    RegisterRecallsImpl(JdbcTemplate jdbc, EventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Override
    public boolean reviewOverdue(UUID tenantId, UUID patientId, UUID enrolmentId, LocalDate dueOn) {
        UUID id = jdbc.query("INSERT INTO recall_orders (tenant_id, patient_id, source, source_ref, reason_code, due_date) "
                + "SELECT ?, ?, 'register', ?, 'register_review', ? WHERE NOT EXISTS (SELECT 1 FROM recall_orders WHERE tenant_id = ? AND source = 'register' "
                + "AND source_ref = ? AND status IN ('pending', 'messaged', 'callback')) RETURNING id",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, patientId, enrolmentId.toString(), Date.valueOf(dueOn), tenantId, enrolmentId.toString())
                .stream().findFirst().orElse(null);
        if (id == null) {
            return false;
        }
        events.publish(tenantId, DomainEventType.RECALL_CREATED, id,
                Map.of("recallId", id.toString(), "patientId", patientId.toString(), "dueDate", dueOn.toString()));
        return true;
    }
}
