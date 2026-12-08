package com.nabd.hms.queue;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.nabd.hms.queue.api.VisitQueries;

import static com.nabd.hms.queue.QueueModels.QueueEntryRow;

@Repository
class QueueRepository {

    // NUR-012: one joined read (patients, staff, appointments) so the worklist rows need no N+1.
    private static final String COLUMNS =
            "q.id, q.appointment_id, q.patient_id, q.doctor_id, q.department_id, q.parent_queue_entry_id, q.encounter_id, q.class, " +
                    "q.current_stage, q.workflow_definition_id, q.queue_date, q.token_number, " +
                    "q.status, q.priority, q.priority_reason, q.priority_flagged_by, q.priority_flagged_at, q.priority_acknowledged_by, " +
                    "q.priority_acknowledged_at, q.source, q.presenting_complaint, q.payment_mode, q.created_at, " +
                    "q.transfer_reason, q.transfer_reason_note, a.status AS appointment_status, q.order_reason, " +
                    "date_part('year', age(q.queue_date, p.dob))::int AS age_years, p.gender, d.name AS doctor_name, " +
                    "GREATEST(0, floor(extract(epoch FROM (now() - q.created_at)) / 60))::int AS wait_minutes, " +
                    "CASE WHEN a.is_follow_up THEN 'follow_up' WHEN q.appointment_id IS NOT NULL THEN 'appointment' " +
                    "WHEN q.source = 'internal_transfer' THEN 'transfer' ELSE 'walk_in' END AS visit_type ";
    private static final String FROM =
            "FROM queue_entries q JOIN patients p ON p.id = q.patient_id JOIN staff d ON d.id = q.doctor_id " +
                    "LEFT JOIN appointments a ON a.id = q.appointment_id ";

    private final JdbcTemplate jdbc;

    int insertDemoQueue(UUID tenantId, List<UUID> patients, List<UUID> doctors, UUID departmentId, java.time.LocalDate day, List<String> statuses) {
        int[] token = new int[doctors.size()];
        for (int i = 0; i < patients.size(); i++) {
            int d = i % doctors.size();
            jdbc.update("INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, source, status) " +
                            "VALUES (?,?,?,?,?,?,?,'walk_in',?)",
                    com.nabd.hms.shared.UuidV7.next(), tenantId, patients.get(i), doctors.get(d), departmentId, day, ++token[d], statuses.get(i % statuses.size()));
        }
        return patients.size();
    }

    QueueRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes token assignment for one doctor+day so two concurrent check-ins can't compute the
     * same "next token number" — held for the rest of the transaction, released at commit/rollback.
     * The UNIQUE(tenant_id, doctor_id, queue_date, token_number) constraint is the backstop if this
     * were ever skipped, but the lock means it should never actually fire.
     */
    void lockDoctorDay(UUID tenantId, UUID doctorId, LocalDate date) {
        // T-201: two-key lock (hash(tenant:doctor), clinic epoch day) instead of one 32-bit hash of the whole string
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?), ?)", Object.class, tenantId + ":" + doctorId, (int) date.toEpochDay());
    }

    /** ACC-012: a booked patient later than the grace is queued as a walk-in, and the entry says why. */
    void markLateArrival(UUID tenantId, UUID entryId) {
        jdbc.update("UPDATE queue_entries SET placed_as_walkin_late = true, order_reason = ? WHERE tenant_id = ? AND id = ?",
                CallOrderPolicy.LATE_TEXT, tenantId, entryId);
    }

    /** Records the call: why this entry was called and its place in the day's calls (caller holds the doctor-day lock). */
    void markCalled(UUID tenantId, UUID doctorId, LocalDate day, UUID entryId, String reason) {
        jdbc.update("UPDATE queue_entries SET order_reason = ?, called_seq = (SELECT COALESCE(max(called_seq), 0) + 1 FROM queue_entries " +
                        "WHERE tenant_id = ? AND doctor_id = ? AND queue_date = ?) WHERE tenant_id = ? AND id = ?",
                reason, tenantId, doctorId, Date.valueOf(day), tenantId, entryId);
    }

    /** Booked calls since the last walk-in call, newest first; priority calls do not count either way. */
    int bookedSinceWalkin(UUID tenantId, UUID doctorId, LocalDate day) {
        List<String> reasons = jdbc.queryForList("SELECT order_reason FROM queue_entries WHERE tenant_id = ? AND doctor_id = ? " +
                "AND queue_date = ? AND called_seq IS NOT NULL ORDER BY called_seq DESC", String.class, tenantId, doctorId, Date.valueOf(day));
        int n = 0;
        for (String r : reasons) {
            if ("priority".equals(r)) continue;
            if (!"booked_on_time".equals(r)) break;
            n++;
        }
        return n;
    }

    /** ACC-012: the entries still to be called (checked in or waiting) with what the policy needs. */
    List<CallOrderPolicy.Candidate> openCandidates(UUID tenantId, UUID doctorId, LocalDate day) {
        return jdbc.query("SELECT q.id, q.created_at, a.start_time, q.priority, q.priority_flagged_at, q.placed_as_walkin_late " +
                        "FROM queue_entries q LEFT JOIN appointments a ON a.id = q.appointment_id " +
                        "WHERE q.tenant_id = ? AND q.doctor_id = ? AND q.queue_date = ? AND q.status IN ('checked_in','waiting')",
                (rs, i) -> new CallOrderPolicy.Candidate(rs.getObject("id", UUID.class), rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("start_time") == null ? null : rs.getTimestamp("start_time").toInstant(), rs.getBoolean("priority"),
                        rs.getTimestamp("priority_flagged_at") == null ? null : rs.getTimestamp("priority_flagged_at").toInstant(),
                        rs.getBoolean("placed_as_walkin_late")),
                tenantId, doctorId, Date.valueOf(day));
    }

    boolean tokenTaken(UUID tenantId, UUID doctorId, LocalDate date, int token) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM queue_entries WHERE tenant_id = ? AND doctor_id = ? AND queue_date = ? AND token_number = ?)",
                Boolean.class, tenantId, doctorId, Date.valueOf(date), token));
    }

    int nextTokenNumber(UUID tenantId, UUID doctorId, LocalDate date) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(token_number), 0) FROM queue_entries WHERE tenant_id = ? AND doctor_id = ? AND queue_date = ?",
                Integer.class, tenantId, doctorId, Date.valueOf(date));
        return (max == null ? 0 : max) + 1;
    }

    /** encounterId is null for a fresh check-in (the row's own id becomes its encounter_id via
     * queue_entries_default_encounter, see V43) and the parent leg's encounterId when opened by
     * transfer() — propagating one visit's identity across however many department legs it takes. */
    UUID insert(UUID tenantId, UUID appointmentId, UUID patientId, UUID doctorId, UUID departmentId,
                UUID parentQueueEntryId, UUID encounterId, LocalDate queueDate, int tokenNumber, String source, String status,
                String presentingComplaint, String paymentMode, String transferReason, String transferReasonNote, Instant createdAt) {
        UUID id = com.nabd.hms.shared.UuidV7.next();
        jdbc.update("INSERT INTO queue_entries (id, tenant_id, appointment_id, patient_id, doctor_id, department_id, " +
                        "parent_queue_entry_id, encounter_id, queue_date, token_number, source, status, presenting_complaint, payment_mode, transfer_reason, transfer_reason_note, created_at, class) " +
                        // PLT-028: created_at from the injected clock, so session-time checks see the same "now". CLN-058: a video appointment's visit is class teleconsult
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, COALESCE((SELECT a.class FROM appointments a WHERE a.tenant_id = ? AND a.id = ?), 'ambulatory'))",
                id, tenantId, appointmentId, patientId, doctorId, departmentId, parentQueueEntryId, encounterId,
                Date.valueOf(queueDate), tokenNumber, source, status, presentingComplaint, paymentMode, transferReason, transferReasonNote, Timestamp.from(createdAt),
                tenantId, appointmentId);
        return id;
    }

    /** ADM-053: the campaign tag the appointment was booked through, null for a normal booking. */
    String appointmentSourceTag(UUID tenantId, UUID appointmentId) {
        return jdbc.queryForList("SELECT source_tag FROM appointments WHERE tenant_id = ? AND id = ?", String.class, tenantId, appointmentId)
                .stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** ADM-053: the visit's source is 'campaign' (set on insert) and carries the link's tag. */
    void stampSourceTag(UUID tenantId, UUID id, String tag) {
        jdbc.update("UPDATE queue_entries SET source_tag = ? WHERE tenant_id = ? AND id = ?", tag, tenantId, id);
    }

    /** ACC-034: the offline desk's device and provisional token (unique per device) on the entry its check-in replay made. */
    void stampOffline(UUID tenantId, UUID id, String deviceId, String provisionalToken, String opId, Instant clientTime) {
        jdbc.update("UPDATE queue_entries SET offline_device_id = ?, provisional_token = ?, offline_op_id = ?, offline_created_at = ? WHERE tenant_id = ? AND id = ?",
                deviceId, provisionalToken, opId, clientTime == null ? null : Timestamp.from(clientTime), tenantId, id);
    }

    /** ACC-034: the entry a device made for this exact op (device, provisional token, op id) -- a replay of it is a duplicate. */
    java.util.Optional<java.util.Map<String, Object>> findOfflineEntry(UUID tenantId, String deviceId, String provisionalToken, String opId) {
        return jdbc.queryForList("SELECT id, token_number FROM queue_entries WHERE tenant_id = ? AND offline_device_id = ? AND provisional_token = ? AND offline_op_id = ?",
                tenantId, deviceId, provisionalToken, opId).stream().findFirst();
    }

    /** ACC-034: the newest entry a device made for a provisional token (the counter restarts daily, so a status op means the latest). */
    java.util.Optional<java.util.Map<String, Object>> findLatestOfflineEntry(UUID tenantId, String deviceId, String provisionalToken) {
        return jdbc.queryForList("SELECT id, token_number FROM queue_entries WHERE tenant_id = ? AND offline_device_id = ? AND provisional_token = ? " +
                "ORDER BY created_at DESC, id LIMIT 1", tenantId, deviceId, provisionalToken).stream().findFirst();
    }

    /** IDC-011: who checked the patient in on their behalf. */
    void stampActedBy(UUID tenantId, UUID id, UUID actorPatientId, String relation) {
        jdbc.update("UPDATE queue_entries SET acted_by_patient_id = ?, acted_by_relation = ? WHERE tenant_id = ? AND id = ?", actorPatientId, relation, tenantId, id);
    }

    boolean patientExists(UUID tenantId, UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, patientId));
    }

    /** OPS-020: patient-exists, doctor-exists and the doctor's check-in department in one statement (was two). */
    record CheckInLookup(boolean patientExists, boolean doctorExists, UUID departmentId) {
    }

    CheckInLookup checkInLookup(UUID tenantId, UUID patientId, UUID doctorId) {
        return jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?), " +
                        "EXISTS(SELECT 1 FROM staff WHERE tenant_id = ? AND id = ?), " +
                        "(SELECT COALESCE(s.department_id, (SELECT id FROM departments WHERE tenant_id = ? AND is_default)) " +
                        "FROM staff s WHERE s.tenant_id = ? AND s.id = ?)",
                (rs, i) -> new CheckInLookup(rs.getBoolean(1), rs.getBoolean(2), rs.getObject(3, UUID.class)),
                tenantId, patientId, tenantId, doctorId, tenantId, tenantId, doctorId);
    }

    /** The live check-in of an appointment: {tokenNumber, queueEntryId, checkedInAt}; empty if none. */
    Optional<java.util.Map<String, Object>> findCheckInOf(UUID tenantId, UUID appointmentId) {
        return jdbc.query("SELECT id, token_number, created_at FROM queue_entries " +
                        "WHERE tenant_id = ? AND appointment_id = ? AND NOT legacy_duplicate",
                (rs, i) -> java.util.Map.<String, Object>of("queueEntryId", rs.getString("id"),
                        "tokenNumber", rs.getInt("token_number"), "checkedInAt", rs.getTimestamp("created_at").toInstant().toString()),
                tenantId, appointmentId).stream().findFirst();
    }

    /** Encounter-wide lookup: a transferred leg has no appointment of its own, its first leg does. */
    Optional<UUID> appointmentOfEncounter(UUID tenantId, UUID encounterId) {
        return jdbc.query("SELECT appointment_id FROM queue_entries WHERE tenant_id = ? AND encounter_id = ? AND appointment_id IS NOT NULL LIMIT 1",
                (rs, i) -> UUID.fromString(rs.getString(1)), tenantId, encounterId).stream().findFirst();
    }

    boolean staffExists(UUID tenantId, UUID staffId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM staff WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, staffId));
    }

    /** Server-derived, never client-supplied — a doctor's own assigned department, falling back to
     * the tenant's single default department if nobody has assigned one yet (so check-in never
     * breaks for a doctor no one has gotten around to configuring). */
    /** Empty list = no such staff row (one round trip also answers "does the doctor exist"); the element may be null. */
    List<UUID> findCheckInDepartment(UUID tenantId, UUID doctorId) {
        return jdbc.query(
                "SELECT COALESCE(s.department_id, (SELECT id FROM departments WHERE tenant_id = ? AND is_default)) " +
                        "FROM staff s WHERE s.tenant_id = ? AND s.id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, tenantId, doctorId);
    }

    /** CLN-013: active clinicians of a department whose session today is in or paused (not out), shortest open queue first. */
    List<UUID> onDutyDoctors(UUID tenantId, UUID departmentId, LocalDate date) {
        return jdbc.query("SELECT s.id FROM staff s WHERE s.tenant_id = ? AND s.department_id = ? AND s.status = 'active' AND s.is_clinician " +
                        "AND EXISTS (SELECT 1 FROM doctor_sessions d WHERE d.tenant_id = s.tenant_id AND d.doctor_id = s.id AND d.clinic_date = ? AND d.state <> 'out') " +
                        "ORDER BY (SELECT count(*) FROM queue_entries q WHERE q.tenant_id = s.tenant_id AND q.doctor_id = s.id AND q.queue_date = ? " +
                        "AND q.status NOT IN ('completed','no_show','transferred_out')), s.name, s.id",
                (rs, i) -> UUID.fromString(rs.getString(1)), tenantId, departmentId, Date.valueOf(date), Date.valueOf(date));
    }

    /** The owner-designed transfer graph, read narrowly here rather than injecting DepartmentRepository. */
    boolean transferAllowed(UUID tenantId, UUID fromDepartmentId, UUID toDepartmentId) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM department_transfers WHERE tenant_id = ? AND from_department_id = ? AND to_department_id = ?)",
                Boolean.class, tenantId, fromDepartmentId, toDepartmentId);
        return Boolean.TRUE.equals(exists);
    }

    Optional<QueueEntryRow> findById(UUID tenantId, UUID id) {
        return jdbc.query("SELECT " + COLUMNS + FROM + "WHERE q.tenant_id = ? AND q.id = ?",
                mapper(), tenantId, id).stream().findFirst();
    }

    List<QueueEntryRow> listForDay(UUID tenantId, UUID doctorId, UUID departmentId, LocalDate date, boolean priorityOnly) {
        String priorityGate = priorityOnly ? "AND q.priority = true " : "";
        if (doctorId != null) {
            return jdbc.query("SELECT " + COLUMNS + FROM +
                            "WHERE q.tenant_id = ? AND q.doctor_id = ? AND q.queue_date = ? AND q.class = 'ambulatory' " + priorityGate +
                            "ORDER BY q.priority DESC, q.token_number",
                    mapper(), tenantId, doctorId, Date.valueOf(date));
        }
        if (departmentId != null) {
            return jdbc.query("SELECT " + COLUMNS + FROM +
                            "WHERE q.tenant_id = ? AND q.department_id = ? AND q.queue_date = ? AND q.class = 'ambulatory' " + priorityGate +
                            "ORDER BY q.doctor_id, q.priority DESC, q.token_number",
                    mapper(), tenantId, departmentId, Date.valueOf(date));
        }
        return jdbc.query("SELECT " + COLUMNS + FROM +
                        "WHERE q.tenant_id = ? AND q.queue_date = ? AND q.class = 'ambulatory' " + priorityGate +
                        "ORDER BY q.doctor_id, q.priority DESC, q.token_number",
                mapper(), tenantId, Date.valueOf(date));
    }

    /** Compare-and-set (ACC-002): returns 0 when the row is no longer in {@code expected}. */
    int updateStatus(UUID tenantId, UUID id, String expected, String status) {
        return jdbc.update("UPDATE queue_entries SET status = ? WHERE tenant_id = ? AND id = ? AND status = ?", status, tenantId, id, expected);
    }

    /** NB-143: (re-)flagging resets any earlier acknowledgement — a fresh flag needs a fresh
     * doctor ack; un-flagging (priority=false) clears the whole flag/ack history for a clean slate. */
    void updatePriority(UUID tenantId, UUID id, boolean priority, String reason, UUID flaggedBy) {
        if (priority) {
            jdbc.update("UPDATE queue_entries SET priority = true, priority_reason = ?, priority_flagged_by = ?, " +
                            "priority_flagged_at = now(), priority_acknowledged_by = NULL, priority_acknowledged_at = NULL " +
                            "WHERE tenant_id = ? AND id = ?",
                    reason, flaggedBy, tenantId, id);
        } else {
            jdbc.update("UPDATE queue_entries SET priority = false, priority_reason = NULL, priority_flagged_by = NULL, " +
                            "priority_flagged_at = NULL, priority_acknowledged_by = NULL, priority_acknowledged_at = NULL " +
                            "WHERE tenant_id = ? AND id = ?",
                    tenantId, id);
        }
    }

    void acknowledgePriority(UUID tenantId, UUID id, UUID acknowledgedBy) {
        jdbc.update("UPDATE queue_entries SET priority_acknowledged_by = ?, priority_acknowledged_at = now() " +
                "WHERE tenant_id = ? AND id = ?", acknowledgedBy, tenantId, id);
    }

    /**
     * NB-101: mean minutes from check-in to the end of the visit over this doctor's most recent completed visits. PLT-035: the end
     * is the visit's own 'completed' transition (written in the checkout transaction), not billing's invoice row. Empty when this
     * doctor has no completed visits yet.
     */
    Optional<Double> averageRecentVisitMinutes(UUID tenantId, UUID doctorId, int sampleSize) {
        return jdbc.query(
                "SELECT AVG(minutes) AS avg_minutes FROM (" +
                        "  SELECT EXTRACT(EPOCH FROM (e.occurred_at - q.created_at)) / 60.0 AS minutes " +
                        "  FROM queue_entry_events e JOIN queue_entries q ON q.id = e.queue_entry_id " +
                        "  WHERE e.tenant_id = ? AND e.doctor_id = ? AND e.kind = 'transition' AND e.to_status = 'completed' " +
                        "  ORDER BY e.clinic_date DESC, e.occurred_at DESC LIMIT ?" +
                        ") recent",
                (rs, i) -> {
                    double v = rs.getDouble("avg_minutes");
                    return rs.wasNull() ? null : v;
                },
                tenantId, doctorId, sampleSize
        ).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    /** Still-in-the-pipeline entries for a doctor today — what a newly-arriving patient is actually behind. */
    int countActiveAhead(UUID tenantId, UUID doctorId, LocalDate date) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM queue_entries WHERE tenant_id = ? AND doctor_id = ? AND queue_date = ? AND class = 'ambulatory' " +
                        "AND status NOT IN ('completed', 'no_show', 'transferred_out')",
                Integer.class, tenantId, doctorId, Date.valueOf(date));
        return count == null ? 0 : count;
    }

    // ── PLT-035: VisitQueries (what billing reads about visits; moved here from CheckoutRepository and DayCloseRepository) ──

    Optional<VisitQueries.Visit> visit(UUID tenantId, UUID id) {
        return jdbc.query("SELECT patient_id, doctor_id, department_id, status, appointment_id, COALESCE(priority, false) AS urgent " +
                        "FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> new VisitQueries.Visit(rs.getObject("patient_id", UUID.class), rs.getObject("doctor_id", UUID.class),
                        rs.getObject("department_id", UUID.class), rs.getString("status"), rs.getObject("appointment_id") != null,
                        rs.getBoolean("urgent")),
                tenantId, id).stream().findFirst();
    }

    Optional<VisitQueries.Teleconsult> teleconsult(UUID tenantId, UUID id) {
        return jdbc.query("SELECT v.appointment_id, v.starts_at FROM queue_entries q JOIN teleconsult_visits v ON v.tenant_id = q.tenant_id AND v.appointment_id = q.appointment_id " +
                        "WHERE q.tenant_id = ? AND q.id = ? AND v.state = 'paid'",
                (rs, i) -> new VisitQueries.Teleconsult(rs.getObject("appointment_id", UUID.class), rs.getTimestamp("starts_at").toInstant()),
                tenantId, id).stream().findFirst();
    }

    Optional<java.time.LocalDate> visitDate(UUID tenantId, UUID id) {
        return jdbc.query("SELECT queue_date FROM queue_entries WHERE tenant_id = ? AND id = ?",
                (rs, i) -> rs.getDate(1).toLocalDate(), tenantId, id).stream().findFirst();
    }

    List<VisitQueries.VisitDay> completedVisits(UUID tenantId, UUID patientId, UUID doctorId) {
        return jdbc.query("SELECT id, queue_date FROM queue_entries WHERE tenant_id = ? AND patient_id = ? AND doctor_id = ? " +
                        "AND status = 'completed' ORDER BY queue_date DESC",
                (rs, i) -> new VisitQueries.VisitDay(rs.getObject("id", UUID.class), rs.getDate("queue_date").toLocalDate()),
                tenantId, patientId, doctorId);
    }

    List<VisitQueries.VisitDay> completedInPersonVisits(UUID tenantId, UUID patientId, UUID doctorId) {
        return jdbc.query("SELECT id, queue_date FROM queue_entries WHERE tenant_id = ? AND patient_id = ? AND doctor_id = ? " +
                        "AND status = 'completed' AND class <> 'teleconsult' ORDER BY queue_date DESC",
                (rs, i) -> new VisitQueries.VisitDay(rs.getObject("id", UUID.class), rs.getDate("queue_date").toLocalDate()),
                tenantId, patientId, doctorId);
    }

    int atBillingStop(UUID tenantId, LocalDate day) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND queue_date = ? " +
                "AND status IN ('checkout_pending', 'billing_pending')", Integer.class, tenantId, Date.valueOf(day));
        return n == null ? 0 : n;
    }

    List<VisitQueries.AwaitingCheckout> awaitingCheckout(UUID tenantId, LocalDate day) {
        return jdbc.query("""
                SELECT q.id, q.token_number, p.name AS patient_name, s.name AS doctor_name, q.updated_at
                FROM queue_entries q
                JOIN patients p ON p.id = q.patient_id
                LEFT JOIN staff s ON s.id = q.doctor_id
                WHERE q.tenant_id = ? AND q.queue_date = ? AND q.status = 'checkout_pending'
                ORDER BY q.updated_at
                """, (rs, i) -> new VisitQueries.AwaitingCheckout(rs.getObject("id", UUID.class), rs.getInt("token_number"),
                        rs.getString("patient_name"), rs.getString("doctor_name"), rs.getTimestamp("updated_at").toInstant()),
                tenantId, Date.valueOf(day));
    }

    VisitQueries.DayCounts dayCounts(UUID tenantId, LocalDate day) {
        return jdbc.queryForObject("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE status = 'completed') AS completed,
                       count(*) FILTER (WHERE status NOT IN ('completed', 'no_show')) AS in_flow
                FROM queue_entries WHERE tenant_id = ? AND queue_date = ?
                """, (rs, i) -> new VisitQueries.DayCounts(rs.getInt("total"), rs.getInt("completed"), rs.getInt("in_flow")),
                tenantId, Date.valueOf(day));
    }

    /** The owner reports' no-show rule, minus bookings checked in later through late arrival (ACC-025: that token has no appointment_id). */
    List<VisitQueries.NoShow> noShows(UUID tenantId, Instant from, Instant to, Instant now) {
        return jdbc.query("""
                SELECT a.id, p.name AS patient_name, a.doctor_id, a.start_time
                FROM appointments a
                JOIN patients p ON p.id = a.patient_id
                WHERE a.tenant_id = ? AND a.status <> 'cancelled' AND a.start_time >= ? AND a.start_time < ? AND a.start_time < ?
                  AND a.late_arrival_queue_entry_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM queue_entries q WHERE q.tenant_id = a.tenant_id AND q.appointment_id = a.id)
                ORDER BY a.start_time, a.id
                """, (rs, i) -> new VisitQueries.NoShow(rs.getObject("id", UUID.class), rs.getString("patient_name"),
                        rs.getObject("doctor_id", UUID.class), rs.getTimestamp("start_time").toInstant()),
                tenantId, Timestamp.from(from), Timestamp.from(to), Timestamp.from(now));
    }

    private RowMapper<QueueEntryRow> mapper() {
        return (rs, i) -> {
            String appointmentId = rs.getString("appointment_id");
            String parentQueueEntryId = rs.getString("parent_queue_entry_id");
            String workflowDefinitionId = rs.getString("workflow_definition_id");
            String flaggedBy = rs.getString("priority_flagged_by");
            String acknowledgedBy = rs.getString("priority_acknowledged_by");
            java.sql.Timestamp flaggedAt = rs.getTimestamp("priority_flagged_at");
            java.sql.Timestamp acknowledgedAt = rs.getTimestamp("priority_acknowledged_at");
            return new QueueEntryRow(
                    UUID.fromString(rs.getString("id")),
                    appointmentId == null ? null : UUID.fromString(appointmentId),
                    UUID.fromString(rs.getString("patient_id")),
                    UUID.fromString(rs.getString("doctor_id")),
                    UUID.fromString(rs.getString("department_id")),
                    parentQueueEntryId == null ? null : UUID.fromString(parentQueueEntryId),
                    UUID.fromString(rs.getString("encounter_id")),
                    rs.getString("class"),
                    rs.getString("current_stage"),
                    workflowDefinitionId == null ? null : UUID.fromString(workflowDefinitionId),
                    rs.getDate("queue_date").toLocalDate(),
                    rs.getInt("token_number"),
                    rs.getString("status"),
                    rs.getBoolean("priority"),
                    rs.getString("priority_reason"),
                    flaggedBy == null ? null : UUID.fromString(flaggedBy),
                    flaggedAt == null ? null : flaggedAt.toInstant(),
                    acknowledgedBy == null ? null : UUID.fromString(acknowledgedBy),
                    acknowledgedAt == null ? null : acknowledgedAt.toInstant(),
                    rs.getString("source"),
                    rs.getString("presenting_complaint"),
                    rs.getString("payment_mode"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getString("transfer_reason"), rs.getString("transfer_reason_note"),
                    (Integer) rs.getObject("age_years"), rs.getString("gender"), rs.getString("doctor_name"),
                    rs.getInt("wait_minutes"), rs.getString("visit_type"), rs.getString("appointment_status"), rs.getString("order_reason"));
        };
    }
}
