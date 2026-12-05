package com.nabd.hms.specialty;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import com.nabd.hms.specialty.api.VaccineDoseLink;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-052: a child's vaccine calendar. The doses come from the market's live reference version (vaccine_schedule_*; no content is
 * seeded, see V4440) and the child's date of birth; child_vaccine_doses holds the per-child state. Reading the calendar syncs it:
 * open doses are recomputed against the live version, given and skipped doses never change. Reminders: one message per child per
 * run, combined with a booked visit when one falls within {@value #VISIT_WINDOW_DAYS} days of the due date (PED-02).
 */
@Service
public class VaccineScheduleService implements VaccineDoseLink {

    /** A booked visit this close to a due dose makes the guardian's reminder one combined message. */
    static final int VISIT_WINDOW_DAYS = 3;
    /** The guardian is reminded once, this many days before the due date (or at once for an overdue dose never reminded). */
    static final int LEAD_DAYS = 2;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.ENGLISH);

    public record Dose(String code, String name, String programme, boolean optional, LocalDate dueOn, String status, UUID givenRecordId,
                       LocalDate givenOn, String skipReason) {
    }

    public record Schedule(Integer scheduleVersion, List<Dose> doses) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final NotificationPort notifications;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final PatientRefs refs;

    VaccineScheduleService(JdbcTemplate jdbc, TenantContext tenant, ClinicClock clock, NotificationPort notifications, EventPublisher events,
                           AuditService audit, ActorDirectory actors, PatientRefs refs) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.clock = clock;
        this.notifications = notifications;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.refs = refs;
    }

    /** The clinic's market for the reference data; null where no schedule exists (the calendar is then empty). */
    static String market(String regionCode) {
        if (regionCode == null) return null;
        return switch (regionCode) {
            case "IN" -> "IN";
            case "SA" -> "KSA";
            case "AE" -> "UAE";
            default -> null;
        };
    }

    @Transactional
    public Schedule schedule(UUID patientId) {
        Integer version = sync(patientId);
        return new Schedule(version, load(patientId));
    }

    /** Recomputes the child's open doses; returns the live schedule version, or null when the market has none. */
    private Integer sync(UUID patientId) {
        UUID t = tenant.current();
        LocalDate dob = jdbc.queryForList("SELECT dob FROM patients WHERE tenant_id = ? AND id = ?", LocalDate.class, t, patientId).stream().findFirst()
                .orElseThrow(ApiException::notFound);
        String market = market(clock.region(t));
        Integer version = market == null ? null : jdbc.queryForObject("SELECT max(version) FROM vaccine_schedule_versions WHERE market = ? AND activated_at <= now()",
                Integer.class, market); // max() of no rows is one null row
        if (version == null) return null;
        LocalDate today = clock.clinicDate(t);
        Map<String, Map<String, Object>> have = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT dose_code, status, given_on FROM child_vaccine_doses WHERE tenant_id = ? AND patient_id = ? FOR UPDATE", t, patientId)) {
            have.put((String) r.get("dose_code"), r);
        }
        List<String> codes = new ArrayList<>();
        for (Map<String, Object> d : jdbc.queryForList("SELECT dose_code, min_age_days, min_interval_days, after_dose_code FROM vaccine_schedule_definitions " +
                "WHERE market = ? AND version = ? ORDER BY min_age_days, dose_code", market, version)) {
            String code = (String) d.get("dose_code");
            codes.add(code);
            Map<String, Object> existing = have.get(code);
            if (existing != null && ("given".equals(existing.get("status")) || "skipped".equals(existing.get("status")))) continue;
            LocalDate due = dob.plusDays(((Number) d.get("min_age_days")).longValue());
            String after = (String) d.get("after_dose_code");
            if (after != null && have.get(after) != null && have.get(after).get("given_on") != null) {
                LocalDate fromGiven = ((java.sql.Date) have.get(after).get("given_on")).toLocalDate().plusDays(((Number) d.get("min_interval_days")).longValue());
                if (fromGiven.isAfter(due)) due = fromGiven;
            }
            jdbc.update("INSERT INTO child_vaccine_doses (tenant_id, patient_id, dose_code, schedule_version, due_on, status) VALUES (?,?,?,?,?,?) " +
                    "ON CONFLICT (tenant_id, patient_id, dose_code) DO UPDATE SET schedule_version = EXCLUDED.schedule_version, due_on = EXCLUDED.due_on, " +
                    "status = EXCLUDED.status, updated_at = now() WHERE child_vaccine_doses.status IN ('due','overdue')", t, patientId, code, version, due, due.isBefore(today) ? "overdue" : "due");
        }
        // a dose the new version dropped is no longer expected; one already given or skipped stays as history
        jdbc.update("DELETE FROM child_vaccine_doses WHERE tenant_id = ? AND patient_id = ? AND status IN ('due','overdue') AND NOT (dose_code = ANY(?))",
                t, patientId, codes.toArray(new String[0]));
        return version;
    }

    private List<Dose> load(UUID patientId) {
        UUID t = tenant.current();
        return jdbc.query("SELECT c.dose_code, d.vaccine_name, d.programme, d.optional, c.due_on, c.status, c.vaccine_record_id, c.given_on, c.skip_reason " +
                        "FROM child_vaccine_doses c JOIN vaccine_schedule_definitions d ON d.version = c.schedule_version AND d.dose_code = c.dose_code " +
                        "AND d.market = ? WHERE c.tenant_id = ? AND c.patient_id = ? ORDER BY c.due_on, c.dose_code",
                (rs, i) -> new Dose(rs.getString("dose_code"), rs.getString("vaccine_name"), rs.getString("programme"), rs.getBoolean("optional"),
                        rs.getObject("due_on", LocalDate.class), rs.getString("status"), rs.getObject("vaccine_record_id", UUID.class),
                        rs.getObject("given_on", LocalDate.class), rs.getString("skip_reason")),
                market(clock.region(t)), t, patientId);
    }

    @Override
    @Transactional
    public void claim(UUID patientId, String doseCode) {
        sync(patientId);
        String status = status(patientId, doseCode);
        if (status == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-dose", "Unknown dose", "That dose is not in this child's vaccine calendar.");
        }
        if ("given".equals(status)) throw alreadyGiven();
    }

    @Override
    @Transactional
    public void markGiven(UUID patientId, String doseCode, UUID vaccineRecordId, LocalDate givenOn) {
        jdbc.update("UPDATE child_vaccine_doses SET status = 'given', vaccine_record_id = ?, given_on = ?, skip_reason = NULL, skipped_by = NULL, updated_at = now() " +
                "WHERE tenant_id = ? AND patient_id = ? AND dose_code = ?", vaccineRecordId, givenOn, tenant.current(), patientId, doseCode);
        sync(patientId); // later doses with a minimum interval move relative to this one
    }

    /** Skips an open dose with a reason (idempotent for a dose already skipped); a given dose cannot be skipped. */
    @Transactional
    public Dose skip(UUID staffId, String ip, UUID patientId, String doseCode, String reason) {
        UUID t = tenant.current();
        sync(patientId);
        String status = status(patientId, doseCode);
        if (status == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "unknown-dose", "Unknown dose", "That dose is not in this child's vaccine calendar.");
        }
        if ("given".equals(status)) throw alreadyGiven();
        if (!"skipped".equals(status)) {
            jdbc.update("UPDATE child_vaccine_doses SET status = 'skipped', skip_reason = ?, skipped_by = ?, updated_at = now() WHERE tenant_id = ? AND patient_id = ? AND dose_code = ?",
                    reason.trim(), staffId, t, patientId, doseCode);
            var actor = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("patientId", patientId);
            after.put("doseCode", doseCode); // never the free-text reason
            audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "specialty.vaccine_dose_skipped", "child_vaccine_dose", patientId, null, after);
        }
        return load(patientId).stream().filter(d -> d.code().equals(doseCode)).findFirst().orElseThrow();
    }

    private String status(UUID patientId, String doseCode) {
        return jdbc.queryForList("SELECT status FROM child_vaccine_doses WHERE tenant_id = ? AND patient_id = ? AND dose_code = ? FOR UPDATE", String.class,
                tenant.current(), patientId, doseCode).stream().findFirst().orElse(null);
    }

    private static ApiException alreadyGiven() {
        return new ApiException(HttpStatus.CONFLICT, "dose-already-given", "DOSE_ALREADY_GIVEN", "This dose is already recorded as given.",
                Map.of("code", "DOSE_ALREADY_GIVEN"));
    }

    /**
     * The scheduled reminder pass for the bound tenant: each child with an open dose due within {@value #LEAD_DAYS} days (or overdue) that was
     * never reminded gets ONE message, combined with a booked visit within {@value #VISIT_WINDOW_DAYS} days of the due date. A doses is reminded once.
     * Returns the number of messages asked of the notification port. Needs the bound tenant (TenantScope); touches only the day's calendar rows.
     */
    @Transactional
    public int remindDue() {
        UUID t = tenant.current();
        LocalDate today = clock.clinicDate(t);
        seedUnsynced(t, today);
        Map<UUID, List<Map<String, Object>>> byChild = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT patient_id, dose_code, due_on, reminder_attempts FROM child_vaccine_doses WHERE tenant_id = ? AND status IN ('due','overdue') " +
                "AND reminded_at IS NULL AND due_on <= ? ORDER BY due_on, dose_code LIMIT 500 FOR UPDATE SKIP LOCKED", t, today.plusDays(LEAD_DAYS))) {
            byChild.computeIfAbsent((UUID) r.get("patient_id"), k -> new ArrayList<>()).add(r);
        }
        int sent = 0;
        for (Map.Entry<UUID, List<Map<String, Object>>> e : byChild.entrySet()) {
            UUID patient = e.getKey();
            LocalDate firstDue = ((java.sql.Date) e.getValue().get(0).get("due_on")).toLocalDate();
            LocalDate visit = nextVisitNear(t, patient, firstDue);
            NotificationPurpose purpose = visit == null ? NotificationPurpose.VACCINE_DUE : NotificationPurpose.VACCINE_DUE_WITH_VISIT;
            if (!notifications.sendable(purpose, null)) continue; // no approved template yet: try again on the next run
            List<String> params = visit == null ? List.of(DATE.format(firstDue)) : List.of(DATE.format(firstDue), DATE.format(visit));
            String firstCode = (String) e.getValue().get(0).get("dose_code");
            int attempts = ((Number) e.getValue().get(0).get("reminder_attempts")).intValue();
            NotificationOutcome out = notifications.request(new NotificationRequest(purpose, "child_vaccine_dose", patient, patient, null, null, params,
                    null, null, null, "vaccine-due:" + patient + ":" + firstCode + (attempts == 0 ? "" : ":" + attempts)));
            if (!out.duplicate() && "blocked".equalsIgnoreCase(out.status())) { // no consent: keep the dose unreminded, retry under a fresh key once consent exists
                jdbc.update("UPDATE child_vaccine_doses SET reminder_attempts = reminder_attempts + 1 WHERE tenant_id = ? AND patient_id = ? AND dose_code = ?", t, patient, firstCode);
                continue;
            }
            jdbc.update("UPDATE child_vaccine_doses SET reminded_at = now() WHERE tenant_id = ? AND patient_id = ? AND status IN ('due','overdue') AND reminded_at IS NULL AND due_on <= ?",
                    t, patient, today.plusDays(LEAD_DAYS));
            if (out.duplicate() || !"requested".equalsIgnoreCase(out.status())) continue; // already requested earlier: marked, nothing more to send
            events.publish(t, DomainEventType.SPECIALTY_VACCINE_DUE, UUID.randomUUID(), // opaque id: the CloudEvent subject must not be the patient id
                    Map.of("tenantId", t, "patientRef", refs.refFor(patient),
                    "doseCount", e.getValue().size(), "combinedWithVisit", visit != null));
            sent++;
        }
        return sent;
    }

    /** AC4: a child whose calendar nobody has opened has no dose rows yet; seed the under-18s (the house age of majority) so they are reminded too; sync() is a no-op when the market has no live version. */
    private void seedUnsynced(UUID t, LocalDate today) {
        if (market(clock.region(t)) == null) return;
        // shortcut: 200 new children per run, the job runs often; raise if a clinic onboards a large backlog of children at once
        for (UUID p : jdbc.queryForList("SELECT p.id FROM patients p WHERE p.tenant_id = ? AND p.dob IS NOT NULL AND p.dob >= ? " +
                "AND NOT EXISTS (SELECT 1 FROM child_vaccine_doses c WHERE c.tenant_id = p.tenant_id AND c.patient_id = p.id) ORDER BY p.dob DESC LIMIT 200",
                UUID.class, t, today.minusYears(18))) {
            sync(p);
        }
    }

    /** The clinic date of the child's booked, still-upcoming visit nearest to the due date and within the window; null if none. */
    private LocalDate nextVisitNear(UUID t, UUID patient, LocalDate due) {
        LocalDate best = null;
        for (java.sql.Timestamp ts : jdbc.queryForList("SELECT start_time FROM appointments WHERE tenant_id = ? AND patient_id = ? AND status = 'scheduled' AND start_time >= now() " +
                "ORDER BY start_time LIMIT 20", java.sql.Timestamp.class, t, patient)) {
            LocalDate d = clock.clinicDate(t, ts.toInstant());
            long gap = Math.abs(java.time.temporal.ChronoUnit.DAYS.between(due, d));
            if (gap <= VISIT_WINDOW_DAYS && (best == null || gap < Math.abs(java.time.temporal.ChronoUnit.DAYS.between(due, best)))) best = d;
        }
        return best;
    }
}
