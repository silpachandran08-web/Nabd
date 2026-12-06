package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.api.PatientPhotos;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.queue.api.ReadingRequests;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-049 (FRD DERM-04/06/07): patch tests with 48 h and 72 h readings (reception gets a held booking request for each, see
 * {@link ReadingRequests}), body-map marks per visit with the previous visit's marks for the overlay, and photo follow-ups: when one
 * is due the patient gets a PHI-free reminder, with a single-use 48-hour upload link in 'send_photo' mode. A photo the patient sends
 * lands in the photo timeline as patient-submitted ({@link PatientPhotos}). No clinical vocabulary is shipped: series, allergen codes
 * and morphology labels are typed by the clinic; the grades are the ICDRG symbols of the story.
 */
@Service
public class DermService {

    /** ICDRG grades named by the story (CLN-049). */
    static final Set<String> GRADES = Set.of("-", "?+", "+", "++", "+++", "IR");
    /** A result at these grades offers 'Add to allergy register' (the doctor decides; nothing is added here). */
    static final Set<String> OFFER_REGISTER = Set.of("++", "+++");
    static final Duration LINK_TTL = Duration.ofHours(48);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final TypeReference<List<Map<String, Object>>> LIST = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Map<String, Object>>> READINGS = new TypeReference<>() {
    };

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermPatchTestAllergenView")
    public record Allergen(int position, String allergenCode) {
    }

    public record Grade(int position, String grade) {
    }

    public record PatchTestCreated(UUID patchTestId, List<UUID> readingRequests) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermReadingResult")
    public record ReadingResult(int hours, Instant recordedAt, List<GradeRow> grades, boolean complete) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermReadingGradeRow")
    public record GradeRow(int position, String allergenCode, String grade, boolean offerAllergyRegister) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermPatchTest")
    public record PatchTest(UUID id, UUID queueEntryId, String seriesCode, Instant appliedAt, String status, List<Allergen> allergens,
                            List<ReadingResult> readings, Instant due48, Instant due72) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermBodyMarkView")
    public record Mark(int n, String view, double x, double y, String morphology, String note) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermVisitMarks")
    public record VisitMarks(UUID queueEntryId, LocalDate visitDate, List<Mark> marks) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermBodyMap")
    public record BodyMap(VisitMarks current, VisitMarks previous) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermDayReading")
    public record DayReading(UUID patchTestId, UUID patientId, String patientName, int hours, Instant dueAt, UUID requestId, String label) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermPhotoDue")
    public record PhotoDue(UUID followupId, UUID patientId, String patientName, String mode, LocalDate dueOn, long daysOverdue) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "DermMyDay")
    public record MyDay(List<DayReading> patchTestReadings, List<PhotoDue> photosDue) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenant;
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final ClinicalReadScope scopes;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final PatientRefs refs;
    private final ReadingRequests readingRequests;
    private final PatientPhotos patientPhotos;
    private final NotificationPort notifications;
    private final ObjectMapper json;
    private final String baseUrl;

    DermService(JdbcTemplate jdbc, TenantContext tenant, TenantScope tenantScope, ClinicClock clock, ClinicalReadScope scopes, AuditService audit,
                ActorDirectory actors, EventPublisher events, PatientRefs refs, ReadingRequests readingRequests, PatientPhotos patientPhotos,
                NotificationPort notifications, ObjectMapper json, @Value("${app.secure-links.base-url:http://localhost:3810}") String baseUrl) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.scopes = scopes;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.refs = refs;
        this.readingRequests = readingRequests;
        this.patientPhotos = patientPhotos;
        this.notifications = notifications;
        this.json = json;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    // ---- patch tests ------------------------------------------------------------------------------------------------------

    @Transactional
    public PatchTestCreated applyPatchTest(ReadScope scope, String ip, UUID patientId, UUID queueEntryId, String seriesCode, List<Allergen> allergens, Instant appliedAt) {
        scopes.requirePatient(scope, patientId);
        UUID t = scope.tenantId();
        requireVisit(t, queueEntryId, patientId);
        Set<Integer> positions = new LinkedHashSet<>();
        for (Allergen a : allergens) {
            if (!positions.add(a.position())) throw invalid("allergens: each position once.");
        }
        Instant now = clock.now();
        Instant applied = appliedAt == null ? now : appliedAt;
        if (applied.isAfter(now.plus(Duration.ofMinutes(5)))) throw invalid("appliedAt cannot be in the future.");
        ZonedDateTime local = applied.atZone(clock.zone(t));
        Instant due48 = local.plusDays(2).toInstant(); // Monday 10:00 -> Wednesday 10:00 on the clinic's wall clock
        Instant due72 = local.plusDays(3).toInstant();
        List<Map<String, Object>> stored = allergens.stream().map(a -> Map.<String, Object>of("position", a.position(), "allergenCode", a.allergenCode())).toList();
        UUID id = jdbc.queryForObject("INSERT INTO patch_tests (tenant_id, patient_id, queue_entry_id, series_code, allergens, applied_at, created_by) "
                + "VALUES (?,?,?,?,?::jsonb,?,?) RETURNING id", UUID.class, t, patientId, queueEntryId, seriesCode, json.writeValueAsString(stored),
                Timestamp.from(applied), scope.staffId());
        UUID r48 = readingRequests.requestReading(patientId, scope.staffId(), due48);
        UUID r72 = readingRequests.requestReading(patientId, scope.staffId(), due72);
        jdbc.update("UPDATE patch_tests SET reading_requests = ?::jsonb WHERE tenant_id = ? AND id = ?",
                json.writeValueAsString(Map.of("48", r48.toString(), "72", r72.toString())), t, id);
        record(t, scope.staffId(), ip, "derm_patch_test.applied", "patch_tests", id, null,
                Map.of("patientId", patientId.toString(), "queueEntryId", queueEntryId.toString(), "allergenCount", allergens.size()));
        events.publish(t, DomainEventType.SPECIALTY_PATCH_TEST_APPLIED, id,
                Map.of("tenantId", t, "patchTestId", id, "readingsDueAt", List.of(due48.toString(), due72.toString())));
        return new PatchTestCreated(id, List.of(r48, r72));
    }

    /** Records (replaces) the 48 h or 72 h reading. 422 GRADE_INVALID for a grade outside the ICDRG set or a position the test does not have. */
    @Transactional
    public ReadingResult recordReading(ReadScope scope, String ip, UUID patchTestId, int hours, List<Grade> grades) {
        UUID t = scope.tenantId();
        Map<String, Object> row = jdbc.queryForList("SELECT patient_id, allergens::text AS allergens, readings::text AS readings FROM patch_tests WHERE tenant_id = ? AND id = ? FOR UPDATE",
                t, patchTestId).stream().findFirst().orElseThrow(ApiException::notFound);
        UUID patientId = (UUID) row.get("patient_id");
        scopes.requirePatient(scope, patientId);
        Map<Integer, String> codes = new LinkedHashMap<>();
        for (Map<String, Object> a : json.readValue((String) row.get("allergens"), LIST)) codes.put(((Number) a.get("position")).intValue(), (String) a.get("allergenCode"));
        Map<String, Object> byPosition = new LinkedHashMap<>();
        for (Grade g : grades) {
            if (!GRADES.contains(g.grade()) || !codes.containsKey(g.position()) || byPosition.put(String.valueOf(g.position()), g.grade()) != null) throw gradeInvalid();
        }
        Instant now = clock.now();
        Map<String, Map<String, Object>> readings = new LinkedHashMap<>(json.readValue((String) row.get("readings"), READINGS));
        readings.put(String.valueOf(hours), Map.of("recordedAt", now.toString(), "recordedBy", scope.staffId().toString(), "grades", byPosition));
        boolean complete = readings.containsKey("48") && readings.containsKey("72");
        jdbc.update("UPDATE patch_tests SET readings = ?::jsonb, status = ? WHERE tenant_id = ? AND id = ?", json.writeValueAsString(readings),
                complete ? "complete" : "applied", t, patchTestId);
        record(t, scope.staffId(), ip, "derm_patch_test.reading_recorded", "patch_tests", patchTestId, null,
                Map.of("patientId", patientId.toString(), "hours", hours, "gradeCount", grades.size())); // never the grades or allergens
        return result(hours, now, byPosition, codes, complete);
    }

    @Transactional(readOnly = true)
    public List<PatchTest> patchTests(ReadScope scope, UUID patientId) {
        scopes.requirePatient(scope, patientId);
        List<PatchTest> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, queue_entry_id, series_code, applied_at, status, allergens::text AS allergens, readings::text AS readings " +
                "FROM patch_tests WHERE tenant_id = ? AND patient_id = ? ORDER BY applied_at DESC, id LIMIT 50", scope.tenantId(), patientId)) {
            List<Allergen> allergens = new ArrayList<>();
            Map<Integer, String> codes = new LinkedHashMap<>();
            for (Map<String, Object> a : json.readValue((String) r.get("allergens"), LIST)) {
                int pos = ((Number) a.get("position")).intValue();
                codes.put(pos, (String) a.get("allergenCode"));
                allergens.add(new Allergen(pos, (String) a.get("allergenCode")));
            }
            List<ReadingResult> readings = new ArrayList<>();
            json.readValue((String) r.get("readings"), READINGS).forEach((h, v) -> {
                @SuppressWarnings("unchecked") Map<String, Object> g = (Map<String, Object>) v.get("grades");
                readings.add(result(Integer.parseInt(h), Instant.parse((String) v.get("recordedAt")), g, codes, false));
            });
            Instant applied = ((Timestamp) r.get("applied_at")).toInstant();
            ZonedDateTime local = applied.atZone(clock.zone(scope.tenantId()));
            out.add(new PatchTest((UUID) r.get("id"), (UUID) r.get("queue_entry_id"), (String) r.get("series_code"), applied, (String) r.get("status"), allergens,
                    readings, local.plusDays(2).toInstant(), local.plusDays(3).toInstant()));
        }
        return out;
    }

    private static ReadingResult result(int hours, Instant at, Map<String, Object> byPosition, Map<Integer, String> codes, boolean complete) {
        List<GradeRow> rows = new ArrayList<>();
        byPosition.forEach((p, g) -> rows.add(new GradeRow(Integer.parseInt(p), codes.get(Integer.parseInt(p)), (String) g, OFFER_REGISTER.contains(g))));
        return new ReadingResult(hours, at, rows, complete);
    }

    // ---- body map ---------------------------------------------------------------------------------------------------------

    /** Replaces the visit's marks (idempotent: the same list again leaves the same rows). */
    @Transactional
    public BodyMap saveBodyMap(ReadScope scope, String ip, UUID queueEntryId, List<Mark> marks) {
        UUID t = scope.tenantId();
        UUID patientId = visitPatient(t, queueEntryId);
        scopes.requirePatient(scope, patientId);
        Set<Integer> seen = new LinkedHashSet<>();
        for (Mark m : marks) {
            if (!seen.add(m.n())) throw invalid("marks: each number once.");
        }
        jdbc.update("DELETE FROM body_map_marks WHERE tenant_id = ? AND queue_entry_id = ?", t, queueEntryId);
        for (Mark m : marks) {
            jdbc.update("INSERT INTO body_map_marks (tenant_id, patient_id, queue_entry_id, n, view, x, y, morphology, note, recorded_by) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    t, patientId, queueEntryId, m.n(), m.view(), m.x(), m.y(), m.morphology().strip(), blankToNull(m.note()), scope.staffId());
        }
        record(t, scope.staffId(), ip, "derm_body_map.saved", "body_map_marks", queueEntryId, null,
                Map.of("patientId", patientId.toString(), "queueEntryId", queueEntryId.toString(), "markCount", marks.size())); // never morphology or notes
        return bodyMap(scope, queueEntryId);
    }

    /** The visit's marks and the most recent earlier visit of the same patient that has marks (the overlay). */
    @Transactional(readOnly = true)
    public BodyMap bodyMap(ReadScope scope, UUID queueEntryId) {
        UUID t = scope.tenantId();
        UUID patientId = visitPatient(t, queueEntryId);
        scopes.requirePatient(scope, patientId);
        VisitMarks current = marks(t, queueEntryId);
        UUID prev = jdbc.queryForList("SELECT m.queue_entry_id FROM body_map_marks m JOIN queue_entries q ON q.tenant_id = m.tenant_id AND q.id = m.queue_entry_id " +
                "JOIN queue_entries cur ON cur.tenant_id = m.tenant_id AND cur.id = ? WHERE m.tenant_id = ? AND m.patient_id = ? AND m.queue_entry_id <> ? " +
                "AND (q.queue_date < cur.queue_date OR (q.queue_date = cur.queue_date AND q.created_at < cur.created_at)) " +
                "ORDER BY q.queue_date DESC, q.created_at DESC LIMIT 1", UUID.class, queueEntryId, t, patientId, queueEntryId).stream().findFirst().orElse(null);
        return new BodyMap(current, prev == null ? null : marks(t, prev));
    }

    private VisitMarks marks(UUID t, UUID queueEntryId) {
        List<Mark> marks = jdbc.query("SELECT n, view, x, y, morphology, note FROM body_map_marks WHERE tenant_id = ? AND queue_entry_id = ? ORDER BY n",
                (rs, i) -> new Mark(rs.getInt(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), rs.getString(5), rs.getString(6)), t, queueEntryId);
        LocalDate date = jdbc.queryForList("SELECT queue_date FROM queue_entries WHERE tenant_id = ? AND id = ?", LocalDate.class, t, queueEntryId).stream().findFirst().orElse(null);
        return new VisitMarks(queueEntryId, date, marks);
    }

    // ---- photo follow-ups -------------------------------------------------------------------------------------------------

    /** Schedules the patient's photo follow-up; a patient has one open follow-up, so asking again changes its interval and mode (same id). */
    @Transactional
    public UUID scheduleFollowup(ReadScope scope, String ip, UUID patientId, int intervalDays, String mode) {
        scopes.requirePatient(scope, patientId);
        UUID t = scope.tenantId();
        LocalDate due = clock.clinicDate(t).plusDays(intervalDays);
        UUID id = jdbc.queryForList("SELECT id FROM photo_followups WHERE tenant_id = ? AND patient_id = ? AND status IN ('active','due') FOR UPDATE", UUID.class, t, patientId)
                .stream().findFirst().orElse(null);
        if (id == null) {
            id = jdbc.queryForObject("INSERT INTO photo_followups (tenant_id, patient_id, interval_days, mode, next_due_on, created_by) VALUES (?,?,?,?,?,?) RETURNING id",
                    UUID.class, t, patientId, intervalDays, mode, due, scope.staffId());
        } else {
            jdbc.update("UPDATE photo_followups SET interval_days = ?, mode = ?, next_due_on = ?, status = 'active', reminded_at = NULL, reminder_attempts = 0, updated_at = now() " +
                    "WHERE tenant_id = ? AND id = ?", intervalDays, mode, due, t, id);
        }
        record(t, scope.staffId(), ip, "derm_photo_followup.scheduled", "photo_followups", id, null,
                Map.of("patientId", patientId.toString(), "intervalDays", intervalDays, "mode", mode));
        return id;
    }

    @Transactional(readOnly = true)
    public MyDay myDay(ReadScope scope) {
        UUID t = scope.tenantId();
        LocalDate today = clock.clinicDate(t);
        List<DayReading> readings = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT p.id, p.patient_id, pt.name, p.applied_at, p.readings::text AS readings, p.reading_requests::text AS requests " +
                "FROM patch_tests p JOIN patients pt ON pt.tenant_id = p.tenant_id AND pt.id = p.patient_id WHERE p.tenant_id = ? AND p.status = 'applied' AND p.created_by = ? " +
                "ORDER BY p.applied_at LIMIT 200", t, scope.staffId())) {
            Instant applied = ((Timestamp) r.get("applied_at")).toInstant();
            ZonedDateTime local = applied.atZone(clock.zone(t));
            Map<String, Map<String, Object>> done = json.readValue((String) r.get("readings"), READINGS);
            @SuppressWarnings("rawtypes") Map requests = json.readValue((String) r.get("requests"), Map.class);
            for (int h : new int[]{48, 72}) {
                Instant due = local.plusDays(h / 24).toInstant();
                if (done.containsKey(String.valueOf(h)) || clock.clinicDate(t, due).isAfter(today)) continue;
                Object req = requests.get(String.valueOf(h));
                readings.add(new DayReading((UUID) r.get("id"), (UUID) r.get("patient_id"), (String) r.get("name"), h, due, req == null ? null : UUID.fromString((String) req), "patch-test reading"));
            }
        }
        List<PhotoDue> photos = jdbc.query("SELECT f.id, f.patient_id, pt.name, f.mode, f.next_due_on FROM photo_followups f JOIN patients pt ON pt.tenant_id = f.tenant_id AND pt.id = f.patient_id " +
                        "WHERE f.tenant_id = ? AND f.created_by = ? AND f.status IN ('active','due') AND f.next_due_on <= ? ORDER BY f.next_due_on, f.id LIMIT 200",
                (rs, i) -> new PhotoDue(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getObject(5, LocalDate.class),
                        java.time.temporal.ChronoUnit.DAYS.between(rs.getObject(5, LocalDate.class), today)), t, scope.staffId(), today);
        return new MyDay(readings, photos);
    }

    /**
     * The scheduled pass for the bound tenant: each follow-up due today or earlier that was not yet reminded gets ONE message. 'send_photo'
     * carries a fresh single-use upload link; a blocked request (no messaging consent) is tried again under a new key after 24 h, at most 5 times.
     * Returns the number of reminders asked for. Needs the bound tenant (TenantScope).
     */
    @Transactional
    public int remindDue() {
        UUID t = tenant.current();
        LocalDate today = clock.clinicDate(t);
        int sent = 0;
        for (Map<String, Object> f : jdbc.queryForList("SELECT id, patient_id, mode, next_due_on, reminder_attempts FROM photo_followups WHERE tenant_id = ? AND status = 'active' " +
                "AND next_due_on <= ? AND (reminder_attempts = 0 OR (reminder_attempts < 5 AND updated_at < now() - interval '24 hours')) " +
                "ORDER BY next_due_on, id LIMIT 200 FOR UPDATE SKIP LOCKED", t, today)) {
            UUID id = (UUID) f.get("id");
            UUID patient = (UUID) f.get("patient_id");
            boolean photo = "send_photo".equals(f.get("mode"));
            NotificationPurpose purpose = photo ? NotificationPurpose.PHOTO_FOLLOWUP_DUE : NotificationPurpose.PHOTO_FOLLOWUP_VISIT_DUE;
            if (!notifications.sendable(purpose, null)) continue; // no approved template yet: try again on the next run
            int attempts = ((Number) f.get("reminder_attempts")).intValue();
            String token = photo ? newLink(t, id) : null;
            NotificationOutcome out = notifications.request(new NotificationRequest(purpose, "photo_followup", id, patient, null, null, photo ? List.of(baseUrl + "/u/" + token) : List.of(),
                    null, null, null, "photo-followup:" + id + ":" + f.get("next_due_on") + (attempts == 0 ? "" : ":" + attempts)));
            if (!out.duplicate() && "blocked".equalsIgnoreCase(out.status())) { // no consent: keep it waiting, retry under a fresh key; the unused link is spent
                jdbc.update("UPDATE photo_followups SET reminder_attempts = reminder_attempts + 1, updated_at = now() WHERE tenant_id = ? AND id = ?", t, id);
                if (token != null) jdbc.update("UPDATE photo_upload_links SET used_at = now() WHERE token_hash = ?", sha256(token));
                continue;
            }
            jdbc.update("UPDATE photo_followups SET status = 'due', reminded_at = now(), updated_at = now() WHERE tenant_id = ? AND id = ?", t, id);
            if (out.duplicate() || !"requested".equalsIgnoreCase(out.status())) continue;
            events.publish(t, DomainEventType.SPECIALTY_PHOTO_FOLLOWUP_DUE, id, Map.of("tenantId", t, "followupId", id, "patientRef", refs.refFor(patient)));
            sent++;
        }
        return sent;
    }

    // ---- the patient's upload link -----------------------------------------------------------------------------------------

    /** A new link for the follow-up: the token is shown once (it goes into the message) and only its SHA-256 is stored. */
    private String newLink(UUID t, UUID followupId) {
        byte[] r = new byte[32];
        RANDOM.nextBytes(r);
        ByteBuffer b = ByteBuffer.allocate(48).putLong(t.getMostSignificantBits()).putLong(t.getLeastSignificantBits()).put(r);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b.array());
        jdbc.update("INSERT INTO photo_upload_links (tenant_id, followup_id, token_hash, expires_at) VALUES (?,?,?,?)", t, followupId, sha256(token), Timestamp.from(clock.now().plus(LINK_TTL)));
        return token;
    }

    /**
     * The Edge (service identity) hands in the patient's clean upload for a link. Single use and bound to its follow-up: an unknown, used or expired
     * link, or a follow-up that is no longer open, is the same 410 LINK_INVALID. The link is spent only when the photo is filed (one transaction), so a
     * refused photo (no consent, not clean) leaves the link usable until it expires. The follow-up then waits for the next interval.
     */
    public UUID acceptUpload(UUID tenantId, String token, UUID uploadId) {
        return tenantScope.run(tenantId, () -> accept(tenantId, token, uploadId));
    }

    private UUID accept(UUID t, String token, UUID uploadId) {
        UUID followup = jdbc.queryForList("UPDATE photo_upload_links SET used_at = now() WHERE tenant_id = ? AND token_hash = ? AND used_at IS NULL AND expires_at > now() RETURNING followup_id",
                UUID.class, t, sha256(token)).stream().findFirst().orElseThrow(DermService::linkInvalid);
        Map<String, Object> f = jdbc.queryForList("SELECT patient_id, interval_days FROM photo_followups WHERE tenant_id = ? AND id = ? AND status IN ('active','due') FOR UPDATE", t, followup)
                .stream().findFirst().orElseThrow(DermService::linkInvalid);
        UUID patient = (UUID) f.get("patient_id");
        UUID photo = patientPhotos.addPatientSubmitted(patient, uploadId);
        LocalDate today = clock.clinicDate(t);
        jdbc.update("UPDATE photo_followups SET status = 'active', next_due_on = ?, last_received_on = ?, reminded_at = NULL, reminder_attempts = 0, updated_at = now() WHERE tenant_id = ? AND id = ?",
                today.plusDays(((Number) f.get("interval_days")).longValue()), today, t, followup);
        audit.record(t, "system", null, "patient upload link", "patient", null, "derm_photo_followup.received", "photo_followups", followup, null,
                Map.of("patientId", patient.toString(), "photoId", photo.toString()));
        return photo;
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------------

    private void requireVisit(UUID t, UUID queueEntryId, UUID patientId) {
        if (!patientId.equals(visitPatient(t, queueEntryId))) throw ApiException.notFound("This visit is not one of this patient's visits.");
    }

    private UUID visitPatient(UUID t, UUID queueEntryId) {
        return jdbc.queryForList("SELECT patient_id FROM queue_entries WHERE tenant_id = ? AND id = ?", UUID.class, t, queueEntryId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("That visit was not found."));
    }

    private void record(UUID t, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> before, Map<String, Object> after) {
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, action, entity, id, before, after);
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", detail);
    }

    private static ApiException gradeInvalid() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "grade-invalid", "Grade not accepted",
                "Each position must be one of this test's positions, once, with a grade of -, ?+, +, ++, +++ or IR.", Map.of("code", "GRADE_INVALID"));
    }

    private static ApiException linkInvalid() {
        return new ApiException(HttpStatus.GONE, "link-invalid", "Link no longer works", "This upload link was already used, has expired or is not valid.", Map.of("code", "LINK_INVALID"));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
