package com.nabd.hms.exchange.reader;

import com.nabd.hms.exchange.api.ClinicalFhir.Allergy;
import com.nabd.hms.exchange.api.ClinicalFhir.Condition;
import com.nabd.hms.exchange.api.ClinicalFhir.Document;
import com.nabd.hms.exchange.api.ClinicalFhir.LabResult;
import com.nabd.hms.exchange.api.ClinicalFhir.Vitals;
import com.nabd.hms.exchange.api.ConsultFhir.Amendment;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;
import com.nabd.hms.exchange.api.ConsultFhir.RxLine;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * IDC-044: the SQL of the record adapter, over ExchangeReaderDb (nabd_exchange_reader). One tenant, one patient, the requested categories and the
 * date range only; every statement also names tenant_id so it never depends on row security alone. Rows come back with their sensitivity labels and
 * the encounter they belong to: deciding what may leave is the service's job, this only reads. Read-only by role, by transaction and by statement.
 */
@Component
public class ClinicalRecordReader {

    private static final JsonMapper JSON = new JsonMapper();

    /** A row and the visit (queue_entries.id) or lab order encounter it belongs to; both null for records tied to no encounter. */
    public record Tied<T>(UUID queueEntryId, UUID encounterId, T value) {
    }

    public record Visit(UUID queueEntryId, UUID encounterId, String status, UUID doctorId, Instant startedAt) {
    }

    public record NoteRow(UUID id, UUID authorId, Instant signedAt, String subjective, String objective, String assessment, String plan, String diagnosis,
                          List<Amendment> amendments, List<String> sensitivity) {
    }

    public record RxRow(UUID prescriberId, Instant signedAt, List<RxLine> lines, List<String> sensitivity) {
    }

    /** @param orderId the lab order the result belongs to (a report lists the results of its order) */
    public record LabRow(LabResult result, UUID orderId) {
    }

    public record ReportRow(UUID id, UUID orderId, int version, Instant releasedAt, boolean sensitive) {
    }

    public record Snapshot(String facilityName, Patient patient, Map<UUID, Visit> visits, List<Tied<NoteRow>> notes, List<Tied<RxRow>> prescriptions,
                           List<Tied<LabRow>> labResults, List<Tied<ReportRow>> labReports, List<Tied<Vitals>> vitals, List<Allergy> allergies,
                           List<Condition> conditions, List<Tied<Document>> documents, Map<UUID, String> staffNames) {
    }

    /** The patient, or empty when this tenant has no such patient. {@code categories} are the supported tokens only. */
    public Optional<Snapshot> read(JdbcTemplate j, UUID tenant, UUID patientId, Set<String> categories, Instant from, Instant to) {
        List<Patient> patient = j.query("SELECT id, mrn, name, gender, dob FROM patients WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new Patient(rs.getObject("id", UUID.class), rs.getString("mrn"), rs.getString("name"), rs.getString("gender"),
                        rs.getDate("dob").toLocalDate(), null, null), tenant, patientId);
        if (patient.isEmpty()) return Optional.empty();
        Window w = new Window(from, to);
        String facility = j.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenant);
        Map<UUID, Visit> visits = new LinkedHashMap<>();
        j.query("SELECT q.id, COALESCE(q.encounter_id, q.id) AS encounter_id, q.doctor_id, q.status, COALESCE(e.created_at, q.created_at) AS started_at "
                        + "FROM queue_entries q LEFT JOIN queue_entries e ON e.tenant_id = q.tenant_id AND e.id = q.encounter_id WHERE q.tenant_id = ? AND q.patient_id = ?",
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    visits.put(id, new Visit(id, rs.getObject("encounter_id", UUID.class), rs.getString("status"), rs.getObject("doctor_id", UUID.class), at(rs, "started_at")));
                }, tenant, patientId);
        boolean notes = categories.contains("notes");
        boolean rx = categories.contains("prescriptions");
        boolean labs = categories.contains("labs");
        List<Tied<NoteRow>> noteRows = notes ? notes(j, tenant, patientId, w) : List.of();
        List<Tied<RxRow>> rxRows = rx ? prescriptions(j, tenant, patientId, w) : List.of();
        List<Tied<LabRow>> labRows = labs ? labResults(j, tenant, patientId, w) : List.of();
        List<Tied<ReportRow>> reportRows = labs ? labReports(j, tenant, patientId, w) : List.of();
        List<Tied<Vitals>> vitals = categories.contains("vitals") ? vitals(j, tenant, patientId, w) : List.of();
        List<Allergy> allergies = categories.contains("allergies") ? allergies(j, tenant, patientId, w) : List.of();
        List<Condition> conditions = categories.contains("conditions") ? conditions(j, tenant, patientId, w) : List.of();
        List<Tied<Document>> docs = categories.contains("documents") ? documents(j, tenant, patientId, w) : List.of();
        Set<UUID> staff = new java.util.LinkedHashSet<>();
        noteRows.forEach(n -> {
            staff.add(n.value().authorId());
            n.value().amendments().forEach(a -> staff.add(a.authorId()));
        });
        rxRows.forEach(r -> staff.add(r.value().prescriberId()));
        visits.values().forEach(v -> staff.add(v.doctorId()));
        staff.remove(null);
        return Optional.of(new Snapshot(facility, patient.get(0), visits, noteRows, rxRows, labRows, reportRows, vitals, allergies, conditions, docs,
                notes || rx ? staffNames(j, tenant, staff) : Map.of()));
    }

    /** The optional half-open record-time window; the same two bound parameters follow every statement's own arguments. */
    private record Window(Instant from, Instant to) {
        String sql(String column) {
            return " AND (?::timestamptz IS NULL OR " + column + " >= ?::timestamptz) AND (?::timestamptz IS NULL OR " + column + " < ?::timestamptz)";
        }

        Object[] args(Object... base) {
            Timestamp f = from == null ? null : Timestamp.from(from);
            Timestamp t = to == null ? null : Timestamp.from(to);
            Object[] out = new Object[base.length + 4];
            System.arraycopy(base, 0, out, 0, base.length);
            out[base.length] = f;
            out[base.length + 1] = f;
            out[base.length + 2] = t;
            out[base.length + 3] = t;
            return out;
        }
    }

    private List<Tied<NoteRow>> notes(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        Map<UUID, List<Amendment>> amendments = new LinkedHashMap<>();
        j.query("SELECT a.note_id, a.created_at, a.amended_by, a.reason, a.subjective, a.objective, a.assessment, a.plan, a.diagnosis FROM note_amendments a "
                        + "JOIN clinical_notes n ON n.tenant_id = a.tenant_id AND n.id = a.note_id WHERE n.tenant_id = ? AND n.patient_id = ? AND n.status = 'signed'"
                        + w.sql("n.signed_at") + " ORDER BY a.created_at, a.id",
                rs -> {
                    amendments.computeIfAbsent(rs.getObject("note_id", UUID.class), k -> new ArrayList<>()).add(new Amendment(at(rs, "created_at"),
                            rs.getObject("amended_by", UUID.class), rs.getString("reason"), rs.getString("subjective"), rs.getString("objective"),
                            rs.getString("assessment"), rs.getString("plan"), rs.getString("diagnosis")));
                }, w.args(tenant, patient));
        return j.query("SELECT id, queue_entry_id, COALESCE(signed_by, doctor_id) AS author_id, signed_at, subjective, objective, assessment, plan, diagnosis, sensitivity "
                        + "FROM clinical_notes WHERE tenant_id = ? AND patient_id = ? AND status = 'signed'" + w.sql("signed_at") + " ORDER BY signed_at, id",
                (rs, i) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return new Tied<>(rs.getObject("queue_entry_id", UUID.class), null, new NoteRow(id, rs.getObject("author_id", UUID.class), at(rs, "signed_at"),
                            rs.getString("subjective"), rs.getString("objective"), rs.getString("assessment"), rs.getString("plan"), rs.getString("diagnosis"),
                            amendments.getOrDefault(id, List.of()), labels(rs)));
                }, w.args(tenant, patient));
    }

    private List<Tied<RxRow>> prescriptions(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        Map<UUID, List<RxLine>> lines = new LinkedHashMap<>();
        j.query("SELECT pi.prescription_id, pi.id, pi.drug_name, pi.brand_name, pi.dosage, pi.sig_pattern, pi.frequency, pi.duration, pi.route, pi.instructions, "
                        + "pi.quantity, pi.quantity_unit FROM prescription_items pi JOIN prescriptions p ON p.tenant_id = pi.tenant_id AND p.id = pi.prescription_id "
                        + "WHERE p.tenant_id = ? AND p.patient_id = ? AND p.status = 'signed'" + w.sql("p.signed_at") + " ORDER BY pi.display_order, pi.id",
                rs -> {
                    lines.computeIfAbsent(rs.getObject("prescription_id", UUID.class), k -> new ArrayList<>()).add(new RxLine(rs.getObject("id", UUID.class),
                            rs.getString("drug_name"), rs.getString("brand_name"), rs.getString("dosage"), rs.getString("sig_pattern"), rs.getString("frequency"),
                            rs.getString("duration"), rs.getString("route"), rs.getString("instructions"), rs.getBigDecimal("quantity"), rs.getString("quantity_unit")));
                }, w.args(tenant, patient));
        return j.query("SELECT id, queue_entry_id, COALESCE(signed_by, doctor_id) AS prescriber_id, signed_at, sensitivity FROM prescriptions "
                        + "WHERE tenant_id = ? AND patient_id = ? AND status = 'signed'" + w.sql("signed_at") + " ORDER BY signed_at, id",
                (rs, i) -> new Tied<>(rs.getObject("queue_entry_id", UUID.class), null, new RxRow(rs.getObject("prescriber_id", UUID.class), at(rs, "signed_at"),
                        lines.getOrDefault(rs.getObject("id", UUID.class), List.of()), labels(rs))), w.args(tenant, patient));
    }

    private List<Tied<LabRow>> labResults(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        return j.query("SELECT r.id, t.name, r.value_numeric, r.value_text, r.unit, r.flag, r.comment, r.status, COALESCE(r.released_at, r.entered_at) AS at, r.sensitivity, "
                        + "i.order_id, o.queue_entry_id, COALESCE(o.encounter_id, o.id) AS encounter_id, t.loinc FROM lab_results r "
                        + "JOIN lab_tests t ON t.tenant_id = r.tenant_id AND t.id = r.test_id "
                        + "JOIN lab_order_items i ON i.tenant_id = r.tenant_id AND i.id = r.order_item_id "
                        + "JOIN lab_orders o ON o.tenant_id = r.tenant_id AND o.id = i.order_id "
                        + "WHERE r.tenant_id = ? AND r.patient_id = ? AND r.status IN ('released', 'amended')" + w.sql("COALESCE(r.released_at, r.entered_at)")
                        + " ORDER BY at, r.id",
                (rs, n) -> new Tied<>(rs.getObject("queue_entry_id", UUID.class), rs.getObject("encounter_id", UUID.class), new LabRow(
                        new LabResult(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBigDecimal("value_numeric"), rs.getString("value_text"),
                                rs.getString("unit"), rs.getString("flag"), rs.getString("comment"), rs.getString("status"), at(rs, "at"), labels(rs), rs.getString("loinc")),
                        rs.getObject("order_id", UUID.class))), w.args(tenant, patient));
    }

    private List<Tied<ReportRow>> labReports(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        return j.query("SELECT r.id, r.order_id, r.version, r.released_at, r.sensitive, o.queue_entry_id, COALESCE(o.encounter_id, o.id) AS encounter_id FROM lab_reports r "
                        + "JOIN lab_orders o ON o.tenant_id = r.tenant_id AND o.id = r.order_id "
                        + "WHERE r.tenant_id = ? AND r.patient_id = ? AND r.status = 'released'" + w.sql("r.released_at") + " ORDER BY r.released_at, r.id",
                (rs, i) -> new Tied<>(rs.getObject("queue_entry_id", UUID.class), rs.getObject("encounter_id", UUID.class), new ReportRow(rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class), rs.getInt("version"), at(rs, "released_at"), rs.getBoolean("sensitive"))), w.args(tenant, patient));
    }

    private List<Tied<Vitals>> vitals(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        return j.query("SELECT id, queue_entry_id, recorded_at, height_cm, weight_kg, bp_systolic, bp_diastolic, pulse_bpm, temp_celsius, spo2_percent FROM vitals "
                        + "WHERE tenant_id = ? AND patient_id = ?" + w.sql("recorded_at") + " ORDER BY recorded_at, id",
                (rs, i) -> new Tied<>(rs.getObject("queue_entry_id", UUID.class), null, new Vitals(rs.getObject("id", UUID.class), at(rs, "recorded_at"),
                        rs.getBigDecimal("height_cm"), rs.getBigDecimal("weight_kg"), (Integer) rs.getObject("bp_systolic"), (Integer) rs.getObject("bp_diastolic"),
                        (Integer) rs.getObject("pulse_bpm"), rs.getBigDecimal("temp_celsius"), (Integer) rs.getObject("spo2_percent"))), w.args(tenant, patient));
    }

    private List<Allergy> allergies(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        return j.query("SELECT id, substance, severity, reaction, active, recorded_at, sensitivity FROM patient_allergies WHERE tenant_id = ? AND patient_id = ?"
                        + w.sql("recorded_at") + " ORDER BY recorded_at, id",
                (rs, i) -> new Allergy(rs.getObject("id", UUID.class), rs.getString("substance"), rs.getString("severity"), rs.getString("reaction"),
                        rs.getBoolean("active"), at(rs, "recorded_at"), labels(rs)), w.args(tenant, patient));
    }

    private List<Condition> conditions(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        return j.query("SELECT id, condition, status, recorded_at, sensitivity FROM chronic_conditions WHERE tenant_id = ? AND patient_id = ?"
                        + w.sql("recorded_at") + " ORDER BY recorded_at, id",
                (rs, i) -> new Condition(rs.getObject("id", UUID.class), rs.getString("condition"), rs.getString("status"), at(rs, "recorded_at"), labels(rs)),
                w.args(tenant, patient));
    }

    private List<Tied<Document>> documents(JdbcTemplate j, UUID tenant, UUID patient, Window w) {
        return j.query("SELECT id, queue_entry_id, doc_type, status, issued_at, body::text AS body, sensitivity FROM clinical_documents "
                        + "WHERE tenant_id = ? AND patient_id = ? AND status = 'issued'" + w.sql("issued_at") + " ORDER BY issued_at, id",
                (rs, i) -> new Tied<>(rs.getObject("queue_entry_id", UUID.class), null, new Document(rs.getObject("id", UUID.class), rs.getString("doc_type"),
                        rs.getString("status"), at(rs, "issued_at"), plainText(rs.getString("body")), labels(rs))), w.args(tenant, patient));
    }

    private Map<UUID, String> staffNames(JdbcTemplate j, UUID tenant, Collection<UUID> ids) {
        Map<UUID, String> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        String in = String.join(",", ids.stream().map(x -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(tenant);
        args.addAll(ids);
        j.query("SELECT id, name FROM staff WHERE tenant_id = ? AND id IN (" + in + ")", rs -> {
            out.put(rs.getObject("id", UUID.class), rs.getString("name"));
        }, args.toArray());
        return out;
    }

    private static Instant at(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static List<String> labels(ResultSet rs) throws SQLException {
        Array a = rs.getArray("sensitivity");
        return a == null ? List.of() : List.of((String[]) a.getArray());
    }

    /** shortcut: the document body is free-form JSON today, so every text leaf is joined in order, one per line; upgrade when documents get a rendered text form. */
    static String plainText(String json) {
        StringBuilder sb = new StringBuilder();
        try {
            leaves(JSON.readTree(json), sb);
        } catch (RuntimeException e) {
            return null; // an unreadable body discloses nothing
        }
        return sb.isEmpty() ? null : sb.toString().stripTrailing();
    }

    private static void leaves(JsonNode n, StringBuilder sb) {
        if (n == null || n.isNull()) return;
        if (n.isContainer()) {
            n.forEach(c -> leaves(c, sb));
        } else if (!n.asString("").isBlank()) {
            sb.append(n.asString("")).append('\n');
        }
    }
}
