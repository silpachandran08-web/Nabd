package com.nabd.hms.clinical;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-025: where a prescription is filled (prescriptions.routing_*, prescription_items.dispense_here). */
@Repository
class PrescriptionRoutingRepository {

    record Rx(UUID id, String status, String choice, Instant recordedAt) {
    }

    /** dispenseHere null = never routed (external mode, or signed before CLN-025): the line is dispensable here as before. */
    record Line(UUID id, String drugId, String drugName, Boolean dispenseHere) {
    }

    private final JdbcTemplate jdbc;

    PrescriptionRoutingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Rx> lockByQueueEntry(UUID tenantId, UUID queueEntryId) {
        return find(tenantId, queueEntryId, " FOR UPDATE");
    }

    Optional<Rx> findByQueueEntry(UUID tenantId, UUID queueEntryId) {
        return find(tenantId, queueEntryId, "");
    }

    private Optional<Rx> find(UUID tenantId, UUID queueEntryId, String lock) {
        return jdbc.query("SELECT id, status, routing_choice, routing_recorded_at FROM prescriptions WHERE tenant_id = ? AND queue_entry_id = ?" + lock,
                (rs, i) -> new Rx(rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("routing_choice"),
                        rs.getTimestamp("routing_recorded_at") == null ? null : rs.getTimestamp("routing_recorded_at").toInstant()), tenantId, queueEntryId)
                .stream().findFirst();
    }

    List<Line> lines(UUID tenantId, UUID prescriptionId) {
        return jdbc.query("SELECT id, drug_id, drug_name, dispense_here FROM prescription_items WHERE tenant_id = ? AND prescription_id = ? ORDER BY display_order",
                (rs, i) -> new Line(rs.getObject("id", UUID.class), rs.getString("drug_id"), rs.getString("drug_name"), rs.getObject("dispense_here", Boolean.class)), tenantId, prescriptionId);
    }

    /** Only while the prescription is still a draft (V51 locks the items at sign). */
    void setDispenseHere(UUID tenantId, UUID itemId, boolean here) {
        jdbc.update("UPDATE prescription_items SET dispense_here = ? WHERE tenant_id = ? AND id = ?", here, tenantId, itemId);
    }

    void saveChoice(UUID tenantId, UUID prescriptionId, String choice, UUID staffId) {
        jdbc.update("UPDATE prescriptions SET routing_choice = ?, routing_recorded_by = ?, routing_recorded_at = now() WHERE tenant_id = ? AND id = ?",
                choice, staffId, tenantId, prescriptionId);
    }
}
