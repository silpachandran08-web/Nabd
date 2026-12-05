package com.nabd.hms.clinical;

import com.nabd.hms.clinical.api.SensitivityLabels;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * IDC-028: the one place clinical rows get their sensitivity labels. On write a row gains the floor labels its facts call for
 * (department specialty_code, ICD-10 codes in its diagnosis or condition text: {@link SensitivityRules}) and keeps every label
 * it had; the author's mark replaces only the labels above the floor. Each change publishes
 * clinical.record.sensitivity_changed.v1 (ids and categories only). One facts query plus at most one update per write.
 */
@Component
public class SensitivityLabeler implements SensitivityLabels {

    private static final String DEPT = " LEFT JOIN departments d ON d.tenant_id = q.tenant_id AND d.id = q.department_id ";

    /** A labelled table; path is the {resourceType} of the API and of the event. Every facts query returns the same five columns. */
    enum Resource {
        NOTES("notes", "clinical_notes", "SELECT n.patient_id, n.doctor_id AS author_id, n.sensitivity, d.specialty_code AS specialty, "
                + "concat_ws(' ', n.diagnosis, "
                + "(SELECT string_agg(a.diagnosis, ' ') FROM note_amendments a WHERE a.tenant_id = n.tenant_id AND a.note_id = n.id), "
                // the encounter's conditions: recorded between the visit's check-in and the note's signing (AC2)
                + "(SELECT string_agg(coalesce(c.icd10_code, c.condition), ' ') FROM chronic_conditions c WHERE c.tenant_id = n.tenant_id AND c.patient_id = n.patient_id "
                + "AND c.recorded_at >= q.created_at AND (n.signed_at IS NULL OR c.recorded_at <= n.signed_at))) AS icd "
                + "FROM clinical_notes n JOIN queue_entries q ON q.tenant_id = n.tenant_id AND q.id = n.queue_entry_id" + DEPT
                + "WHERE n.tenant_id = ? AND n.id = ?"),
        PRESCRIPTIONS("prescriptions", "prescriptions", "SELECT p.patient_id, p.doctor_id AS author_id, p.sensitivity, d.specialty_code AS specialty, "
                // the visit's coded diagnoses: its note (and amendments) and the conditions recorded during the visit (IDC-028-D1)
                + "concat_ws(' ', (SELECT string_agg(n.diagnosis, ' ') FROM clinical_notes n WHERE n.tenant_id = p.tenant_id "
                + "AND n.queue_entry_id = p.queue_entry_id), "
                + "(SELECT string_agg(a.diagnosis, ' ') FROM note_amendments a JOIN clinical_notes n ON n.tenant_id = a.tenant_id AND n.id = a.note_id "
                + "WHERE a.tenant_id = p.tenant_id AND n.queue_entry_id = p.queue_entry_id), "
                + "(SELECT string_agg(coalesce(c.icd10_code, c.condition), ' ') FROM chronic_conditions c WHERE c.tenant_id = p.tenant_id AND c.patient_id = p.patient_id "
                + "AND c.recorded_at >= q.created_at AND (p.signed_at IS NULL OR c.recorded_at <= p.signed_at))) AS icd "
                + "FROM prescriptions p LEFT JOIN queue_entries q ON q.tenant_id = p.tenant_id AND q.id = p.queue_entry_id" + DEPT
                + "WHERE p.tenant_id = ? AND p.id = ?"),
        CONDITIONS("conditions", "chronic_conditions", "SELECT c.patient_id, c.recorded_by AS author_id, c.sensitivity, NULL::text AS specialty, "
                + "coalesce(c.icd10_code, c.condition) AS icd FROM chronic_conditions c WHERE c.tenant_id = ? AND c.id = ?"),
        DOCUMENTS("documents", "clinical_documents", "SELECT x.patient_id, x.created_by AS author_id, x.sensitivity, d.specialty_code AS specialty, "
                + "NULL::text AS icd FROM clinical_documents x LEFT JOIN queue_entries q ON q.tenant_id = x.tenant_id AND q.id = x.queue_entry_id" + DEPT
                + "WHERE x.tenant_id = ? AND x.id = ?"),
        ALLERGIES("allergies", "patient_allergies", "SELECT a.patient_id, a.recorded_by AS author_id, a.sensitivity, NULL::text AS specialty, "
                + "NULL::text AS icd FROM patient_allergies a WHERE a.tenant_id = ? AND a.id = ?"),
        LAB_RESULTS("lab-results", "lab_results", "SELECT r.patient_id, o.ordering_doctor_id AS author_id, r.sensitivity, d.specialty_code AS specialty, "
                + "NULL::text AS icd FROM lab_results r JOIN lab_order_items i ON i.tenant_id = r.tenant_id AND i.id = r.order_item_id "
                + "JOIN lab_orders o ON o.tenant_id = i.tenant_id AND o.id = i.order_id "
                + "LEFT JOIN queue_entries q ON q.tenant_id = o.tenant_id AND q.id = o.queue_entry_id" + DEPT
                + "WHERE r.tenant_id = ? AND r.id = ?");

        final String path;
        final String table;
        final String factsSql;

        Resource(String path, String table, String factsSql) {
            this.path = path;
            this.table = table;
            this.factsSql = factsSql;
        }

        static Optional<Resource> of(String path) {
            return Arrays.stream(values()).filter(r -> r.path.equals(path)).findFirst();
        }
    }

    /** current = the stored labels; floor = what the rules require now (never removable). */
    record Facts(UUID patientId, UUID authorId, Set<String> current, Set<String> floor) {
    }

    private final JdbcTemplate jdbc;
    private final EventPublisher events;

    SensitivityLabeler(JdbcTemplate jdbc, EventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Override
    public void label(UUID tenantId, String resourceType, UUID id) {
        label(tenantId, Resource.of(resourceType).orElseThrow(() -> new IllegalArgumentException("unknown resource " + resourceType)), id);
    }

    Set<String> label(UUID tenantId, Resource r, UUID id) {
        return facts(tenantId, r, id).map(f -> {
            Set<String> next = new TreeSet<>(f.current());
            next.addAll(f.floor());
            return apply(tenantId, r, id, f.current(), next);
        }).orElse(Set.of());
    }

    /** AC2: a condition recorded during a visit labels that visit's notes and prescriptions too; the open visits are the drafts. */
    void labelDraftNotes(UUID tenantId, UUID patientId) {
        jdbc.queryForList("SELECT id FROM clinical_notes WHERE tenant_id = ? AND patient_id = ? AND status = 'draft'", UUID.class, tenantId, patientId)
                .forEach(id -> label(tenantId, Resource.NOTES, id));
        jdbc.queryForList("SELECT id FROM prescriptions WHERE tenant_id = ? AND patient_id = ? AND status = 'draft'", UUID.class, tenantId, patientId)
                .forEach(id -> label(tenantId, Resource.PRESCRIPTIONS, id));
    }

    /** IDC-028-D1: a diagnosis written on the visit's note raises the floor of that visit's prescriptions. */
    void labelVisitPrescriptions(UUID tenantId, UUID queueEntryId) {
        jdbc.queryForList("SELECT id FROM prescriptions WHERE tenant_id = ? AND queue_entry_id = ?", UUID.class, tenantId, queueEntryId)
                .forEach(id -> label(tenantId, Resource.PRESCRIPTIONS, id));
    }

    Optional<Facts> facts(UUID tenantId, Resource r, UUID id) {
        return jdbc.query(r.factsSql, (rs, i) -> new Facts(rs.getObject("patient_id", UUID.class), rs.getObject("author_id", UUID.class),
                labels(rs), SensitivityRules.floor(rs.getString("specialty"), rs.getString("icd"))), tenantId, id).stream().findFirst();
    }

    /**
     * The author's mark: the stored labels become the floor plus the requested categories, so a mark can add any category
     * and an unmark can remove only what was marked. Returns the stored set; unchanged when nothing changes (idempotent).
     */
    Set<String> mark(UUID tenantId, Resource r, UUID id, Facts f, Set<String> requested) {
        Set<String> next = new TreeSet<>(f.floor());
        next.addAll(requested);
        return apply(tenantId, r, id, f.current(), next);
    }

    static Set<String> validCategories(List<String> requested) {
        if (requested == null || !SensitivityRules.CATEGORIES.containsAll(requested)) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "invalid-category", "Unknown sensitivity category",
                    "categories must be a list of: " + String.join(", ", SensitivityRules.CATEGORIES) + ".");
        }
        return new TreeSet<>(requested);
    }

    private Set<String> apply(UUID tenantId, Resource r, UUID id, Set<String> current, Set<String> next) {
        if (next.equals(current)) {
            return current;
        }
        // categories are fixed codes without commas, so a joined string is a safe way to bind text[]
        jdbc.update("UPDATE " + r.table + " SET sensitivity = string_to_array(?, ',') WHERE tenant_id = ? AND id = ?",
                String.join(",", next), tenantId, id);
        events.publish(tenantId, DomainEventType.CLINICAL_RECORD_SENSITIVITY_CHANGED, id,
                Map.of("resourceType", r.path, "resourceId", id.toString(), "categories", List.copyOf(next)));
        return next;
    }

    static Set<String> labels(ResultSet rs) throws SQLException {
        java.sql.Array a = rs.getArray("sensitivity");
        return a == null ? new TreeSet<>() : new TreeSet<>(Arrays.asList((String[]) a.getArray()));
    }
}
