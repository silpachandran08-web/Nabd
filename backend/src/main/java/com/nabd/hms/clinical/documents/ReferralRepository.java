package com.nabd.hms.clinical.documents;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.clinical.documents.ReferralModels.PendingReferral;

@Repository
class ReferralRepository {

    record Incoming(UUID id, UUID fromQueueEntryId, UUID documentId, String reason, String urgency) {
    }

    private final JdbcTemplate jdbc;

    ReferralRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<String> departmentName(UUID tenantId, UUID departmentId) {
        return jdbc.query("SELECT name FROM departments WHERE tenant_id = ? AND id = ?", (rs, i) -> rs.getString(1), tenantId, departmentId)
                .stream().findFirst();
    }

    UUID insert(UUID tenantId, UUID patientId, UUID fromEntryId, UUID documentId, UUID toDepartmentId, UUID toDoctorId,
                String when, String urgency, String reason, UUID newEntryId, UUID createdBy) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO referrals (id, tenant_id, patient_id, from_queue_entry_id, document_id, to_department_id, to_doctor_id, " +
                        "when_kind, urgency, reason, new_queue_entry_id, created_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                id, tenantId, patientId, fromEntryId, documentId, toDepartmentId, toDoctorId, when, urgency, reason, newEntryId, createdBy);
        return id;
    }

    /** The referral whose linked queue entry is this visit, if any. */
    Optional<Incoming> incomingFor(UUID tenantId, UUID queueEntryId) {
        return jdbc.query("SELECT id, from_queue_entry_id, document_id, reason, urgency FROM referrals " +
                        "WHERE tenant_id = ? AND new_queue_entry_id = ? AND status <> 'cancelled'",
                (rs, i) -> new Incoming(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)), UUID.fromString(rs.getString(3)),
                        rs.getString(4), rs.getString(5)), tenantId, queueEntryId).stream().findFirst();
    }

    List<PendingReferral> pendingLater(UUID tenantId) {
        return jdbc.query("SELECT r.id, r.patient_id, p.name AS patient_name, r.to_department_id, d.name AS department_name, r.to_doctor_id, " +
                        "r.urgency, r.created_at FROM referrals r JOIN patients p ON p.tenant_id = r.tenant_id AND p.id = r.patient_id " +
                        "JOIN departments d ON d.tenant_id = r.tenant_id AND d.id = r.to_department_id " +
                        "WHERE r.tenant_id = ? AND r.when_kind = 'later' AND r.status = 'open' ORDER BY (r.urgency = 'urgent') DESC, r.created_at LIMIT 200",
                (rs, i) -> new PendingReferral(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("patient_id")), rs.getString("patient_name"),
                        UUID.fromString(rs.getString("to_department_id")), rs.getString("department_name"),
                        rs.getString("to_doctor_id") == null ? null : UUID.fromString(rs.getString("to_doctor_id")),
                        rs.getString("urgency"), rs.getTimestamp("created_at").toInstant()), tenantId);
    }
}
