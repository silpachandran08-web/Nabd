package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.Cursor;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.engagement.ComplaintRepository.Row;
import com.nabd.hms.engagement.dto.ComplaintDtos.Created;
import com.nabd.hms.engagement.dto.ComplaintDtos.Detail;
import com.nabd.hms.engagement.dto.ComplaintDtos.Item;
import com.nabd.hms.engagement.dto.ComplaintDtos.Page;
import com.nabd.hms.engagement.dto.ComplaintDtos.Step;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * COM-058: the complaints and grievance queue. A complaint starts at L1 (front desk, 24 h to acknowledge; acknowledging moves the deadline to the
 * 7-day resolve target) or at L3 when it is a privacy complaint. Missing the deadline escalates it one level (the SLA job): L2 gets 3 days, L3 gets 7.
 * The text and every note are sealed (FieldCipher); events, notifications and audit rows carry ids, levels and the public reference only. Every step
 * is an append-only complaint_events row with its actor. SLA values and the owners standing in for the "clinic manager" are decisions (see the story report).
 */
@Service
@Transactional(propagation = Propagation.SUPPORTS) // the public steps declare their own; this marks the private helpers as running inside them (TenancyRulesTest)
public class ComplaintService {

    static final Set<String> CATEGORIES = Set.of("waiting_time", "billing", "staff_behaviour", "cleanliness", "doctor_communication", "privacy", "service", "other");
    static final Set<String> DESK_CHANNELS = Set.of("desk", "phone", "email");
    static final Set<String> STATUSES = Set.of("new", "in_progress", "escalated", "resolved", "closed");
    static final int MAX_TEXT = 2000;
    static final Duration L1_ACK = Duration.ofHours(24);
    static final Duration RESOLVE_TARGET = Duration.ofDays(7);
    static final Duration L2_WINDOW = Duration.ofDays(3);
    static final Duration L3_WINDOW = Duration.ofDays(7);
    private static final int PAGE = 50;

    /** The short reference the patient is given and the clinic sees (first 8 hex of the id, like the privacy cases' DSR-xxxxxxxx). */
    public static String ref(UUID id) {
        return "CMP-" + id.toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private final ComplaintRepository repo;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final FieldCipher cipher;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;
    private final NotificationPort notifications;
    private final PatientRefs refs;
    private final FeedbackRepository visits;
    private final RegionRules regions;

    ComplaintService(ComplaintRepository repo, TenantContext tenant, ClinicClock clock, FieldCipher cipher, AuditService audit, EventPublisher events,
                     ActorDirectory actors, NotificationPort notifications, PatientRefs refs, FeedbackRepository visits, RegionRules regions) {
        this.repo = repo;
        this.tenant = tenant;
        this.clock = clock;
        this.cipher = cipher;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
        this.notifications = notifications;
        this.refs = refs;
        this.visits = visits;
        this.regions = regions;
    }

    // ---------------------------------------------------------------- intake

    /** The desk (or a call or an email) lodges a complaint; patientId is optional (an anonymous or unidentified complainant). */
    @Transactional
    public Created createAtDesk(UUID staffId, String ip, UUID patientId, String category, String channel, String description) {
        UUID t = tenant.current();
        if (channel == null || !DESK_CHANNELS.contains(channel)) {
            throw bad("channel must be desk, phone or email.");
        }
        if (patientId != null && !repo.patientExists(t, patientId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "patient-not-found", "Patient not found", "The patient was not found.");
        }
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        return open(t, patientId, null, category, channel, description, "staff:" + staffId, "staff", staffId, a.name(), a.role(), ip);
    }

    /** From the chat edge (service identity checked by the controller). The person is named by the Edge's opaque patientRef. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Created createFromChat(String serviceId, String patientRef, String category, String description, UUID encounterId) {
        UUID t = tenant.current();
        UUID patient = refs.patientIdFor(patientRef).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The patient was not found.",
                Map.of("code", "PATIENT_NOT_FOUND")));
        if (encounterId != null && !visits.completedVisit(t, encounterId).map(v -> patient.equals(v.patientId())).orElse(false)) { // Opus #9: the visit must be this patient's
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "No completed visit to complain about.");
        }
        return open(t, patient, encounterId, category, "whatsapp", description, "patient", "system", null, "patient via edge", serviceId, null);
    }

    private Created open(UUID t, UUID patientId, UUID encounterId, String category, String channel, String description, String actorRef, String actorType,
                         UUID actorId, String actorName, String actorRole, String ip) {
        if (category == null || !CATEGORIES.contains(category)) {
            throw bad("category is not one of the listed choices.");
        }
        String text = description == null || description.isBlank() ? null : description.strip();
        if (text != null && text.length() > MAX_TEXT) {
            throw bad("description is at most " + MAX_TEXT + " characters.");
        }
        UUID id = UUID.randomUUID();
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        boolean privacy = "privacy".equals(category);
        int level = privacy ? 3 : 1;
        Instant due = now.plus(privacy ? L3_WINDOW : L1_ACK);
        Instant statutory = null;
        if (privacy) {
            Integer days = regions.region(clock.region(t)).grievanceResolveDays();
            statutory = days == null ? null : now.plus(Duration.ofDays(days));
        }
        repo.insert(id, t, ref(id), patientId, encounterId, category, channel, text == null ? null : seal(t, id, text), level, due, statutory, privacy, now);
        repo.event(t, id, "opened", actorRef, null, now);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("ref", ref(id));
        after.put("level", level);
        after.put("channel", channel);
        after.put("category", category);
        after.put("privacy", privacy);
        audit.record(t, actorType, actorId, actorName, actorRole, ip, "engagement.complaint_opened", "complaint", id, null, after);
        events.publish(t, DomainEventType.ENGAGEMENT_COMPLAINT_OPENED, id, Map.of("caseId", id.toString(), "level", level, "privacy", privacy));
        if ("whatsapp".equals(channel)) {
            acknowledgeToPatient(t, id, patientId, now);
        }
        if (privacy) {
            tellOwners(t, id, 3, now);
        }
        return new Created(id, ref(id), level, due);
    }

    /** The automatic acknowledgement: reference only. Best effort: no mobile or no approved template means no message, and the complaint stands (the timeline says why). */
    private void acknowledgeToPatient(UUID t, UUID id, UUID patientId, Instant now) {
        var contact = repo.contact(t, patientId);
        if (contact.isEmpty() || contact.get().phone().isBlank()) {
            repo.event(t, id, "patient_ack_skipped", "system", null, now);
            return;
        }
        String lang = notifications.sendable(NotificationPurpose.COMPLAINT_ACK, contact.get().language()) ? contact.get().language() : "en";
        if (!notifications.sendable(NotificationPurpose.COMPLAINT_ACK, lang)) {
            repo.event(t, id, "patient_ack_skipped", "system", null, now);
            return;
        }
        notifications.request(new NotificationRequest(NotificationPurpose.COMPLAINT_ACK, "complaint", id, null, contact.get().phone(), lang,
                List.of(firstName(contact.get().name()), ref(id)), null, null, null, "complaint-ack:" + id));
        repo.event(t, id, "patient_acked", "system", null, now);
    }

    private void tellOwners(UUID t, UUID id, int level, Instant now) {
        if (!notifications.sendable(NotificationPurpose.COMPLAINT_ESCALATED, "en")) {
            repo.event(t, id, "staff_notify_skipped", "system", null, now);
            return;
        }
        int sent = 0;
        for (ActorDirectory.OwnerContact o : actors.activeOwners(t)) {
            if (o.mobilePhone() != null && !o.mobilePhone().isBlank()) {
                notifications.request(new NotificationRequest(NotificationPurpose.COMPLAINT_ESCALATED, "complaint", id, null, o.mobilePhone(), "en",
                        List.of(ref(id), "L" + level), null, null, null, "complaint-l" + level + ":" + id + ":" + o.id()));
                sent++;
            }
        }
        repo.event(t, id, sent > 0 ? "staff_notified" : "staff_notify_skipped", "system", null, now);
    }

    // ---------------------------------------------------------------- the queue

    @Transactional(readOnly = true)
    public Page list(String status, Integer level, String cursor) {
        UUID t = tenant.current();
        if ((status != null && !"open".equals(status) && !STATUSES.contains(status)) || (level != null && (level < 1 || level > 3))) {
            throw bad("Unknown status or level filter.");
        }
        Cursor after = cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor);
        List<Row> rows = repo.page(t, status, level, after == null ? null : after.createdAt(), after == null ? null : after.id(), PAGE + 1);
        boolean more = rows.size() > PAGE;
        List<Row> page = more ? rows.subList(0, PAGE) : rows;
        Map<UUID, ActorDirectory.Actor> names = staff(t, page.stream().map(Row::assignedStaffId).toList());
        Instant now = clock.now();
        List<Item> items = page.stream().map(r -> item(r, names, now)).toList();
        return new Page(items, more ? new Cursor(page.get(page.size() - 1).createdAt(), page.get(page.size() - 1).id()).encode() : null);
    }

    @Transactional(readOnly = true)
    public Detail detail(UUID id) {
        UUID t = tenant.current();
        Row r = repo.find(t, id).orElseThrow(ApiException::notFound);
        Set<UUID> staffIds = new HashSet<>();
        staffIds.add(r.assignedStaffId());
        List<ComplaintRepository.EventRow> evs = repo.events(t, id);
        for (var e : evs) {
            if (e.actorRef().startsWith("staff:")) {
                staffIds.add(UUID.fromString(e.actorRef().substring(6)));
            }
        }
        Map<UUID, ActorDirectory.Actor> names = staff(t, staffIds);
        List<Step> steps = new ArrayList<>();
        for (var e : evs) {
            String type = e.actorRef().startsWith("staff:") ? "staff" : e.actorRef();
            String name = "staff".equals(type) ? nameOf(names, UUID.fromString(e.actorRef().substring(6))) : null;
            steps.add(new Step(e.kind(), type, name, e.noteEnc() == null ? null : openNote(t, id, e.noteEnc()), e.at()));
        }
        return new Detail(item(r, names, clock.now()), r.descriptionEnc() == null ? null : open(t, id, r.descriptionEnc()), steps);
    }

    // ---------------------------------------------------------------- steps by staff

    /** A member of staff takes the complaint: it gets an owner, and at L1 the deadline moves from the 24 h acknowledgement to the 7-day resolve target. */
    @Transactional
    public Item acknowledge(UUID staffId, String ip, UUID id) {
        UUID t = tenant.current();
        Row r = lockOpen(t, id);
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        Instant due = r.level() == 1 && r.acknowledgedAt() == null ? r.createdAt().plus(RESOLVE_TARGET) : r.slaDueAt();
        repo.acknowledge(t, id, staffId, now, due);
        repo.event(t, id, "acknowledged", "staff:" + staffId, null, now);
        auditStep(t, staffId, ip, "engagement.complaint_acknowledged", id, Map.of("ref", ref(id), "level", r.level()));
        return itemOf(t, id);
    }

    /** A manual escalation to a higher level, with the reason (sealed). 409 ALREADY_AT_LEVEL when the complaint is already there or beyond. */
    @Transactional
    public Item escalate(UUID staffId, String ip, UUID id, int toLevel, String reason) {
        UUID t = tenant.current();
        if (toLevel < 2 || toLevel > 3) {
            throw bad("toLevel must be 2 or 3.");
        }
        if (reason == null || reason.isBlank() || reason.strip().length() > 500) {
            throw bad("reason is required, at most 500 characters.");
        }
        Row r = lockOpen(t, id);
        if (toLevel <= r.level()) {
            throw new ApiException(HttpStatus.CONFLICT, "ALREADY_AT_LEVEL", "Already at that level", "This complaint is already at level L" + r.level() + ".");
        }
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        repo.escalate(t, id, toLevel, now.plus(toLevel == 2 ? L2_WINDOW : L3_WINDOW));
        repo.event(t, id, "escalated_manual", "staff:" + staffId, sealNote(t, id, reason.strip()), now);
        auditStep(t, staffId, ip, "engagement.complaint_escalated", id, Map.of("ref", ref(id), "from", r.level(), "to", toLevel, "auto", false));
        tellOwners(t, id, toLevel, now);
        return itemOf(t, id);
    }

    /** Closes the complaint with a resolution note (sealed). notifyPatient sends one status message: reference only, never the note. 409 ALREADY_CLOSED. */
    @Transactional
    public Item resolve(UUID staffId, String ip, UUID id, String note, boolean notifyPatient) {
        UUID t = tenant.current();
        if (note == null || note.isBlank() || note.strip().length() > MAX_TEXT) {
            throw bad("resolutionNote is required, at most " + MAX_TEXT + " characters.");
        }
        Row r = lockOpen(t, id);
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        repo.resolve(t, id, now);
        repo.event(t, id, "resolved", "staff:" + staffId, sealNote(t, id, note.strip()), now);
        auditStep(t, staffId, ip, "engagement.complaint_resolved", id, Map.of("ref", ref(id), "level", r.level(), "notifyPatient", notifyPatient));
        if (notifyPatient) {
            tellPatientClosed(t, id, r.patientId(), now);
        }
        return itemOf(t, id);
    }

    private void tellPatientClosed(UUID t, UUID id, UUID patientId, Instant now) {
        var contact = repo.contact(t, patientId);
        if (contact.isEmpty() || contact.get().phone().isBlank()) {
            repo.event(t, id, "patient_notify_skipped", "system", null, now);
            return;
        }
        String lang = notifications.sendable(NotificationPurpose.COMPLAINT_STATUS, contact.get().language()) ? contact.get().language() : "en";
        if (!notifications.sendable(NotificationPurpose.COMPLAINT_STATUS, lang)) {
            repo.event(t, id, "patient_notify_skipped", "system", null, now);
            return;
        }
        notifications.request(new NotificationRequest(NotificationPurpose.COMPLAINT_STATUS, "complaint", id, null, contact.get().phone(), lang,
                List.of(firstName(contact.get().name()), ref(id)), null, null, null, "complaint-closed:" + id));
        repo.event(t, id, "patient_notified", "system", null, now);
    }

    // ---------------------------------------------------------------- the SLA job

    /**
     * Escalates every open complaint of the bound clinic whose current level's deadline has passed, one level, once per deadline (the new deadline is in the
     * future, so the next pass skips it). Owners are told. @return the complaints escalated
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int escalateOverdue(Instant now) {
        UUID t = tenant.current();
        int n = 0;
        for (Row r : repo.dueForEscalation(t, now)) {
            int to = r.level() + 1;
            Instant at = now.truncatedTo(ChronoUnit.MICROS);
            repo.escalate(t, r.id(), to, at.plus(to == 2 ? L2_WINDOW : L3_WINDOW));
            repo.event(t, r.id(), "escalated_auto", "system", null, at);
            audit.record(t, "system", null, "complaint SLA", "system", null, "engagement.complaint_escalated", "complaint", r.id(), null,
                    Map.of("ref", ref(r.id()), "from", r.level(), "to", to, "auto", true));
            tellOwners(t, r.id(), to, at);
            n++;
        }
        return n;
    }

    // ---------------------------------------------------------------- ADM-033

    /**
     * @param open complaints not yet resolved; @param pastSla open and past the deadline of their current level (the SLA job escalates these on its next pass);
     * @param escalated open at level 2 or 3; @param exhausted open at level 3 and past its deadline (nobody is left to escalate to);
     * @param pastStatutory open privacy complaints past the market's statutory limit
     */
    record Health(int open, int pastSla, int escalated, int exhausted, int pastStatutory) {
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Health health() {
        int[] h = repo.health(tenant.current(), clock.now());
        return new Health(h[0], h[1], h[2], h[3], h[4]);
    }

    // ---------------------------------------------------------------- helpers

    private Row lockOpen(UUID t, UUID id) {
        Row r = repo.lock(t, id).orElseThrow(ApiException::notFound);
        if (!r.open()) {
            throw new ApiException(HttpStatus.CONFLICT, "ALREADY_CLOSED", "Already closed", "This complaint is already closed.");
        }
        return r;
    }

    private Item itemOf(UUID t, UUID id) {
        Row r = repo.find(t, id).orElseThrow(ApiException::notFound);
        return item(r, staff(t, java.util.Collections.singletonList(r.assignedStaffId())), clock.now());
    }

    private void auditStep(UUID t, UUID staffId, String ip, String action, UUID id, Map<String, Object> after) {
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElse(null);
        audit.record(t, "staff", staffId, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), ip, action, "complaint", id, null, after);
    }

    private Map<UUID, ActorDirectory.Actor> staff(UUID t, Collection<UUID> ids) {
        Set<UUID> real = new HashSet<>(ids);
        real.remove(null);
        return real.isEmpty() ? Map.of() : actors.findActors(t, real);
    }

    private static String nameOf(Map<UUID, ActorDirectory.Actor> names, UUID id) {
        ActorDirectory.Actor a = id == null ? null : names.get(id);
        return a == null ? null : a.name();
    }

    private static Item item(Row r, Map<UUID, ActorDirectory.Actor> names, Instant now) {
        return new Item(r.id(), ref(r.id()), r.category(), r.channel(), r.level(), r.status(), r.privacy(), r.patientId(), r.patientName(), r.assignedStaffId(),
                nameOf(names, r.assignedStaffId()), r.slaDueAt(), r.statutoryDueAt(), r.acknowledgedAt(), r.resolvedAt(), r.createdAt(), r.open() && now.isAfter(r.slaDueAt()));
    }

    private byte[] seal(UUID t, UUID id, String text) {
        return cipher.encrypt(text.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(t, "complaints", "description_enc", id));
    }

    private String open(UUID t, UUID id, byte[] sealed) {
        return new String(cipher.decrypt(sealed, FieldCipher.Aad.of(t, "complaints", "description_enc", id)), StandardCharsets.UTF_8);
    }

    /** A step's note (escalation reason, resolution note) is bound to its complaint, with the column of complaint_events. */
    private byte[] sealNote(UUID t, UUID id, String text) {
        return cipher.encrypt(text.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(t, "complaint_events", "note_enc", id));
    }

    private String openNote(UUID t, UUID id, byte[] sealed) {
        return new String(cipher.decrypt(sealed, FieldCipher.Aad.of(t, "complaint_events", "note_enc", id)), StandardCharsets.UTF_8);
    }

    private static String firstName(String name) {
        String n = name == null ? "" : name.strip();
        int sp = n.indexOf(' ');
        return sp > 0 ? n.substring(0, sp) : n.isEmpty() ? "there" : n;
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
