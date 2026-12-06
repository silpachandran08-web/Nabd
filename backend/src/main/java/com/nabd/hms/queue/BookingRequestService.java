package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.iam.api.ServiceIdentity;
import com.nabd.hms.patient.api.PatientRefs;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.nabd.hms.queue.BookingRequestRepository.Req;

/**
 * ACC-009 + ACC-010. One path for every channel: a booking from a patient channel is confirmed or held for review by
 * {@link BookingDecision}; a held request keeps its slot (the exclusion constraint covers status 'requested') until reception
 * accepts, moves, offers other slots or declines it, each through a compare-and-set on status = 'requested'. Events go through
 * the outbox (so a confirmation is only sent after commit). The patient's note is stored for the reviewer and never logged,
 * audited or put in an event; the audit rows carry ids and codes only.
 */
@Service
class BookingRequestService {

    static final Set<String> CHANNELS = Set.of("desk", "whatsapp", "web", "widget", "app", "call_centre", "aggregator");
    static final Set<String> VISIT_TYPES = Set.of("new", "follow_up", "procedure", "tele");
    private static final Duration OFFER_TTL = Duration.ofHours(1);
    /** FIN-021: patient channels that show the booking deposit link. */
    private static final Set<String> DEPOSIT_CHANNELS = Set.of("whatsapp", "web", "widget");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BookingRequestService.class);

    @Schema(name = "BookingRequestItem")
    public record Item(UUID appointmentId, Patient patient, UUID doctorId, Instant start, String channel, String reviewReason,
                       List<String> triageFlags, Instant slaDueAt, Instant suggestedAlternative, String status,
                       /* ACC-046: the group's first member stands for the whole card; groupSize 1 = a single booking */ UUID bookingGroupId, int groupSize) {
    }

    @Schema(name = "BookingRequestPatient")
    public record Patient(String displayName, boolean isNew, Integer age) {
    }

    @Schema(name = "BookingRequestStats")
    public record Stats(int autoAccepted, Double medianReplySeconds) {
    }

    @Schema(name = "BookingRequestPage")
    public record Page(List<Item> items, String nextCursor, Stats stats) {
    }

    private final TenantScope tenantScope;
    private final TenantContext tenantContext;
    private final BookingRequestRepository repo;
    private final AppointmentService appointments;
    private final AppointmentRepository appointmentRepo;
    private final QueueRepository queueRepo;
    private final ScheduleRepository scheduleRepo;
    private final SlotValidator slotValidator;
    private final SlotAlternatives alternatives;
    private final WaitlistService waitlist;
    private final PatientRefs patientRefs;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final ClinicClock clock;
    private final com.nabd.hms.shared.notify.NotificationPort notifications;
    private final com.nabd.hms.shared.booking.PackageSessionPort packageSessions;
    private final com.nabd.hms.shared.booking.BookingDepositPort deposits;
    private final com.nabd.hms.patient.api.ProxyAccess proxy;
    private final com.nabd.hms.iam.api.StaffLicenceSync staffSync;

    BookingRequestService(TenantScope tenantScope, TenantContext tenantContext, BookingRequestRepository repo, AppointmentService appointments,
                          AppointmentRepository appointmentRepo, QueueRepository queueRepo, ScheduleRepository scheduleRepo, SlotValidator slotValidator,
                          SlotAlternatives alternatives, WaitlistService waitlist, PatientRefs patientRefs, ActorDirectory actors, AuditService audit,
                          EventPublisher events, ClinicClock clock, com.nabd.hms.shared.notify.NotificationPort notifications,
                          com.nabd.hms.shared.booking.PackageSessionPort packageSessions, com.nabd.hms.shared.booking.BookingDepositPort deposits,
                          com.nabd.hms.patient.api.ProxyAccess proxy, com.nabd.hms.iam.api.StaffLicenceSync staffSync) {
        this.staffSync = staffSync;
        this.proxy = proxy;
        this.packageSessions = packageSessions;
        this.deposits = deposits;
        this.tenantScope = tenantScope;
        this.tenantContext = tenantContext;
        this.repo = repo;
        this.appointments = appointments;
        this.appointmentRepo = appointmentRepo;
        this.queueRepo = queueRepo;
        this.scheduleRepo = scheduleRepo;
        this.slotValidator = slotValidator;
        this.alternatives = alternatives;
        this.waitlist = waitlist;
        this.patientRefs = patientRefs;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
        this.notifications = notifications;
    }

    // ---- ACC-009: a booking from a patient channel ------------------------------------------------------------------------

    Map<String, Object> route(UUID tid, ServiceIdentity edge, String patientRef, UUID doctorId, Instant slotStart, String visitType, String channel,
                              List<String> triageFlags, boolean group, String note, UUID packageInstanceId, String actedByRef, String campaignTag) {
        if (!CHANNELS.contains(channel)) throw invalid("channel must be one of " + String.join(", ", CHANNELS) + ".");
        if (visitType != null && !VISIT_TYPES.contains(visitType)) throw invalid("visitType must be new, follow_up, procedure or tele.");
        List<String> flags = triageFlags == null ? List.of() : triageFlags;
        if (flags.size() > 10 || flags.stream().anyMatch(f -> f == null || !f.matches("[a-z0-9_]{1,40}"))) {
            throw invalid("triageFlags: at most 10 codes of lower-case letters, digits and _.");
        }
        if (note != null && note.length() > 280) throw invalid("note: at most 280 characters.");
        UUID[] patient = new UUID[1];
        Map<String, Object> routed = tenantScope.run(tid, () -> routeOne(tid, edge, patientRef, doctorId, slotStart, visitType, channel, flags, group, note,
                packageInstanceId, actedByRef, null, null, patient, campaignTag));
        // FIN-021: after commit (the gateway is called outside any transaction). A failure never undoes the booking.
        // shortcut: a held (REQUESTED) booking gets no deposit link, even once accepted; add one on accept if clinics ask.
        if ("CONFIRMED".equals(routed.get("status")) && DEPOSIT_CHANNELS.contains(channel)) {
            try {
                deposits.offer(tid, (UUID) routed.get("appointmentId"), patient[0]).ifPresent(d -> routed.put("deposit",
                        Map.of("intentId", d.intentId(), "url", d.url(), "amountMinor", d.amountMinor(), "currency", d.currency())));
            } catch (RuntimeException e) {
                log.warn("booking deposit link not created: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name
            }
        }
        return routed;
    }

    /** One booking of {@link #route} inside the caller's tenant transaction. preset (ACC-046): the group's single decision, so its members are all confirmed or all held. */
    @Transactional(propagation = Propagation.MANDATORY)
    private Map<String, Object> routeOne(UUID tid, ServiceIdentity edge, String patientRef, UUID doctorId, Instant slotStart, String visitType, String channel,
                                         List<String> flags, boolean group, String note, UUID packageInstanceId, String actedByRef, UUID groupId,
                                         BookingDecision.Outcome preset, UUID[] patientOut, String campaignTag) {
        UUID patientId = patientRefs.patientIdFor(patientRef).orElseThrow(BookingRequestService::notOwner);
        patientOut[0] = patientId;
        var by = actedByRef == null ? null : proxy.resolve(actedByRef, patientId); // IDC-011
        AppointmentService.requirePatientAndDoctor(appointmentRepo, tid, patientId, doctorId);
        if (staffSync.hiddenFromOnlineBooking().contains(doctorId)) { // ADM-032: lapsed licence, every patient channel (Edge, aggregator)
            throw new ApiException(HttpStatus.CONFLICT, "doctor-not-bookable", "Doctor not available online", "This doctor cannot be booked online at the moment. Please call the clinic.");
        }
        if (packageInstanceId != null) { // COM-044: 'Book session N of M': the patient's own package, a session left, an eligible doctor
            packageSessions.requireBookable(patientId, packageInstanceId, doctorId);
        }
        Instant now = clock.now();
        int minutes = slotValidator.validate(tid, doctorId, slotStart, now);
        ZoneId zone = clock.zone(tid);
        LocalDate day = clock.clinicDate(tid, slotStart);
        queueRepo.lockDoctorDay(tid, doctorId, day); // serialises the cap count against the insert below
        appointments.enforceSessionCapacity(tid, doctorId, slotStart);
        BookingDecision.Policy policy = repo.policy(tid);
        String type = visitType != null && !visitType.equals("new") && !visitType.equals("follow_up") ? visitType
                : repo.hasHistory(tid, patientId, doctorId) ? "follow_up" : "new";
        int autoToday = repo.autoConfirmed(tid, doctorId, clock.dayStart(tid, day), clock.dayStart(tid, day.plusDays(1)));
        BookingDecision.Outcome o = preset != null ? preset : BookingDecision.decide(policy, new BookingDecision.Facts(type, !flags.isEmpty(), group, autoToday));
        Instant end = slotStart.plus(minutes, ChronoUnit.MINUTES);
        UUID id;
        try {
            id = repo.insertRouted(tid, patientId, doctorId, slotStart, end, o.confirmed() ? "scheduled" : "requested", channel, type,
                    o.confirmed() ? "auto" : null, policy.version(), o.confirmed() ? now : null, groupId);
        } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
            throw SlotValidator.slotTakenOrRethrow(e);
        }
        if (packageInstanceId != null) {
            packageSessions.linkAppointment(patientId, packageInstanceId, id);
        }
        if (campaignTag != null) { // ADM-053: an unknown tag is ignored (the booking is a normal one), never refused
            repo.stampSourceTag(tid, id, campaignTag);
        }
        if (by != null) {
            appointmentRepo.stampActedBy(tid, id, by.patientId(), by.relation());
            proxy.audit(by, "booking", "appointment", id);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appointmentId", id);
        if (o.confirmed()) {
            out.put("status", "CONFIRMED");
            appointments.recallBooked(tid, patientId, doctorId, id, slotStart);
            publishBooked(tid, id, doctorId, slotStart, "scheduled", by == null ? null : by.ref());
            routed(tid, id, doctorId, slotStart, "confirmed", Map.of("channel", channel, "decisionSource", "auto"));
            record(tid, edge, "booking.auto_confirmed", id, Map.of("patientRef", patientRef, "channel", channel, "policyVersion", policy.version()));
        } else {
            Instant sla = now.plus(policy.reviewSlaMinutes(), ChronoUnit.MINUTES);
            repo.insertDetails(tid, id, o.reviewReason(), flags, note, sla);
            out.put("status", "REQUESTED");
            out.put("slaDueAt", sla);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("channel", channel);
            extra.put("reviewReason", o.reviewReason());
            extra.put("slaDueAt", sla);
            routed(tid, id, doctorId, slotStart, "requested", extra);
            record(tid, edge, "booking.requested", id, Map.of("patientRef", patientRef, "channel", channel, "reviewReason", o.reviewReason(), "policyVersion", policy.version()));
        }
        return out;
    }

    // ---- ACC-046: siblings booked back-to-back, all or none ---------------------------------------------------------------

    record GroupMember(String patientRef, Instant slotStart) {
    }

    /** shortcut: time slots only (token sessions are refused by SlotValidator); a hybrid clinic's group is accepted or declined as a whole, offers and moves stay per request. */
    Map<String, Object> routeGroup(UUID tid, ServiceIdentity edge, UUID doctorId, String channel, List<GroupMember> members, String actedByRef) {
        if (!CHANNELS.contains(channel)) throw invalid("channel must be one of " + String.join(", ", CHANNELS) + ".");
        if (members == null || members.size() < 2 || members.size() > 6) throw invalid("members: two to six children.");
        if (members.stream().anyMatch(m -> m == null || m.patientRef() == null || m.patientRef().isBlank() || m.slotStart() == null)
                || members.stream().map(GroupMember::patientRef).distinct().count() != members.size()) {
            throw invalid("members: each child once, with a slotStart.");
        }
        try {
            return tenantScope.run(tid, () -> {
                UUID groupId = UUID.randomUUID();
                Instant now = clock.now();
                Instant expected = null;
                for (GroupMember m : members) { // adjacent: each starts where the previous one ends, and every slot is valid and free
                    int minutes = slotValidator.validate(tid, doctorId, m.slotStart(), now);
                    if (expected != null && !expected.equals(m.slotStart())) throw invalid("members: the slots must follow each other with no gap.");
                    if (repo.overlaps(tid, doctorId, m.slotStart(), m.slotStart().plus(minutes, ChronoUnit.MINUTES), groupId)) throw groupSlotTaken();
                    expected = m.slotStart().plus(minutes, ChronoUnit.MINUTES);
                }
                Instant first = members.get(0).slotStart();
                LocalDate day = clock.clinicDate(tid, first);
                queueRepo.lockDoctorDay(tid, doctorId, day);
                BookingDecision.Policy policy = repo.policy(tid);
                int autoToday = repo.autoConfirmed(tid, doctorId, clock.dayStart(tid, day), clock.dayStart(tid, day.plusDays(1)));
                BookingDecision.Outcome o = BookingDecision.decide(policy, new BookingDecision.Facts("follow_up", false, true, autoToday + members.size() - 1));
                List<Map<String, Object>> booked = new ArrayList<>();
                for (GroupMember m : members) {
                    Map<String, Object> one = routeOne(tid, edge, m.patientRef(), doctorId, m.slotStart(), null, channel, List.of(), true, null, null, actedByRef,
                            groupId, o, new UUID[1], null);
                    booked.add(Map.of("appointmentId", one.get("appointmentId"), "patientRef", m.patientRef(), "startTime", m.slotStart()));
                }
                audit.record(tid, "system", null, InternalSchedulingService.ACTOR, edge.serviceId(), null, "booking.group_created", "appointment",
                        (UUID) booked.get(0).get("appointmentId"), null, Map.of("bookingGroupId", groupId, "size", members.size(), "channel", channel, "confirmed", o.confirmed()));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("bookingGroupId", groupId);
                out.put("status", o.confirmed() ? "CONFIRMED" : "REQUESTED");
                out.put("appointments", booked);
                return out;
            });
        } catch (ApiException e) {
            if (!"slot-taken".equals(e.typeSlug())) throw e;
            Map<String, Object> extra = new LinkedHashMap<>(e.extras());
            List<Instant> next = tenantScope.run(tid, () -> nextAdjacent(tid, doctorId, members.get(0).slotStart(), members.size()));
            if (next != null) extra.put("nextAdjacent", next.stream().map(Instant::toString).toList());
            throw new ApiException(e.status(), e.typeSlug(), e.title(), e.getMessage(), extra);
        }
    }

    /** The next run of n back-to-back free slots after the given start, or null within the horizon. */
    @Transactional(propagation = Propagation.MANDATORY)
    private List<Instant> nextAdjacent(UUID tid, UUID doctorId, Instant after, int n) {
        Instant now = clock.now();
        Instant cursor = after;
        for (int attempt = 0; attempt < 40; attempt++) {
            Instant c = alternatives.nearest(tid, doctorId, cursor).orElse(null);
            if (c == null) return null;
            cursor = c;
            List<Instant> run = new ArrayList<>();
            Instant s = c;
            try {
                for (int k = 0; k < n; k++) {
                    int minutes = slotValidator.validate(tid, doctorId, s, now);
                    Instant end = s.plus(minutes, ChronoUnit.MINUTES);
                    if (repo.overlaps(tid, doctorId, s, end, UUID.randomUUID())) break;
                    run.add(s);
                    s = end;
                }
            } catch (ApiException e) {
                continue; // the run leaves the session or hits leave
            }
            if (run.size() == n) return run;
        }
        return null;
    }

    private static ApiException groupSlotTaken() {
        return new ApiException(HttpStatus.CONFLICT, "slot-taken", "Slot no longer available", "That slot is not available.", Map.of("code", "SLOT_TAKEN"));
    }

    // ---- ACC-010: the reviewer's inbox ------------------------------------------------------------------------------------

    @Transactional
    public Page list(boolean open, UUID doctorId, int limit, String cursor) {
        UUID tid = tenantContext.current();
        int offset = offsetOf(cursor);
        Instant dayStart = clock.dayStart(tid, clock.clinicDate(tid));
        List<BookingRequestRepository.ListRow> rows = repo.list(tid, open, doctorId, dayStart, limit + 1, offset);
        boolean more = rows.size() > limit;
        List<Item> items = new ArrayList<>();
        LocalDate today = clock.clinicDate(tid);
        for (BookingRequestRepository.ListRow r : rows.subList(0, Math.min(limit, rows.size()))) {
            Req q = r.req();
            Instant alt = open ? alternatives.nearest(tid, q.doctorId(), q.start()).orElse(null) : null;
            items.add(new Item(q.id(), new Patient(r.patientName(), "new".equals(q.visitType()), (int) ChronoUnit.YEARS.between(r.dob(), today)),
                    q.doctorId(), q.start(), q.channel(), q.reviewReason(), q.triageFlags(), q.slaDueAt(), alt, q.status(), q.groupId(), r.groupSize()));
        }
        BookingRequestRepository.Stats s = repo.stats(tid, dayStart);
        return new Page(items, more ? String.valueOf(offset + limit) : null, new Stats(s.autoAccepted(), s.medianReplySeconds()));
    }

    @Transactional
    public Map<String, Object> accept(UUID staffId, UUID id, Instant slotStart) {
        UUID tid = tenantContext.current();
        Req r = repo.find(tid, id).orElseThrow(ApiException::notFound);
        if (!"requested".equals(r.status())) throw alreadyDecided();
        Instant now = clock.now();
        boolean moved = slotStart != null && !slotStart.equals(r.start());
        Instant start = moved ? slotStart : r.start();
        int minutes;
        try {
            minutes = slotValidator.validate(tid, r.doctorId(), start, now);
        } catch (ApiException e) {
            if (moved) throw e; // reception picked a bad time: say which rule it breaks
            throw slotTaken(tid, r); // the held slot has lapsed
        }
        Instant end = start.plus(minutes, ChronoUnit.MINUTES);
        if (repo.overlaps(tid, r.doctorId(), start, end, id)) throw slotTaken(tid, r);
        if (moved && !sameSession(tid, r.doctorId(), r.start(), start)) {
            queueRepo.lockDoctorDay(tid, r.doctorId(), clock.clinicDate(tid, start));
            appointments.enforceSessionCapacity(tid, r.doctorId(), start);
        }
        try {
            if (repo.decide(tid, id, "scheduled", start, end, staffId, now) == 0) throw alreadyDecided();
        } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
            throw SlotValidator.slotTakenOrRethrow(e); // lost a race on the new slot after the check above
        }
        finishConfirm(tid, staffId, r, start, "booking_request.accepted");
        if (r.groupId() != null) acceptMates(tid, staffId, r, now);
        return Map.of("appointmentId", id, "status", "CONFIRMED");
    }

    @Transactional
    public Map<String, Object> suggest(UUID staffId, UUID id, List<Instant> slots) {
        UUID tid = tenantContext.current();
        if (slots == null || slots.isEmpty() || slots.size() > 3 || slots.stream().anyMatch(java.util.Objects::isNull) || slots.stream().distinct().count() != slots.size()) {
            throw invalid("slots: one to three different times.");
        }
        Req r = repo.find(tid, id).orElseThrow(ApiException::notFound);
        if (!"requested".equals(r.status())) throw alreadyDecided();
        Instant now = clock.now();
        for (Instant s : slots) {
            int minutes = slotValidator.validate(tid, r.doctorId(), s, now);
            if (repo.overlaps(tid, r.doctorId(), s, s.plus(minutes, ChronoUnit.MINUTES), id)) throw slotTaken(tid, r);
        }
        Instant expires = now.plus(OFFER_TTL);
        UUID offerId = repo.insertOffer(tid, id, slots, expires, staffId);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("offerId", offerId);
        extra.put("slots", slots);
        extra.put("expiresAt", expires);
        routed(tid, id, r.doctorId(), r.start(), "suggested", extra);
        recordStaff(tid, staffId, "booking_request.suggested", id, Map.of("offerId", offerId, "slotCount", slots.size()));
        return Map.of("offerId", offerId, "expiresAt", expires);
    }

    @Transactional
    public Map<String, Object> decline(UUID staffId, UUID id, String reasonCode) {
        UUID tid = tenantContext.current();
        if (reasonCode == null || !reasonCode.matches("[a-z0-9_]{3,40}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "reason-required", "Reason required",
                    "reasonCode is required to decline (lower-case letters, digits and _, 3 to 40 characters).", Map.of("code", "REASON_REQUIRED"));
        }
        Req r = repo.find(tid, id).orElseThrow(ApiException::notFound);
        if (!"requested".equals(r.status())) throw alreadyDecided();
        declineHeld(tid, staffId, r, reasonCode);
        if (r.groupId() != null) {
            for (UUID mate : repo.heldGroupMates(tid, r.groupId(), id)) declineHeld(tid, staffId, repo.find(tid, mate).orElseThrow(), reasonCode); // ACC-046: one card, one decision
        }
        return Map.of("status", "DECLINED");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    private void declineHeld(UUID tid, UUID staffId, Req r, String reasonCode) {
        UUID id = r.id();
        if (repo.decide(tid, id, "declined", r.start(), r.end(), staffId, clock.now()) == 0) throw alreadyDecided();
        repo.recordDecline(tid, id, reasonCode);
        packageSessions.releaseAppointment(id); // COM-044: a declined 'Book session N of M' gives the session back
        notifications.cancelBySubject("appointment", id, com.nabd.hms.shared.notify.CancelReason.SUBJECT_CHANGED);
        waitlist.onSlotFreed(tid, r.doctorId(), r.start());
        routed(tid, id, r.doctorId(), r.start(), "declined", Map.of("reasonCode", reasonCode, "decisionSource", "staff", "decidedBy", staffId));
        recordStaff(tid, staffId, "booking_request.declined", id, Map.of("reasonCode", reasonCode));
    }

    /** ACC-046: accepting the group's card confirms every other held member at its own slot, or none (the caller's transaction rolls back). */
    @Transactional(propagation = Propagation.MANDATORY)
    private void acceptMates(UUID tid, UUID staffId, Req first, Instant now) {
        for (UUID mateId : repo.heldGroupMates(tid, first.groupId(), first.id())) {
            Req m = repo.find(tid, mateId).orElseThrow();
            int minutes;
            try {
                minutes = slotValidator.validate(tid, m.doctorId(), m.start(), now);
            } catch (ApiException e) {
                throw slotTaken(tid, m); // the hold lapsed
            }
            if (repo.decide(tid, mateId, "scheduled", m.start(), m.start().plus(minutes, ChronoUnit.MINUTES), staffId, now) == 0) throw alreadyDecided();
            finishConfirm(tid, staffId, m, m.start(), "booking_request.accepted");
        }
    }

    // ---- ACC-010: the patient taps one of the offered slots (or "none of these") ------------------------------------------

    /** slotStart null = "none of these": the offer is closed and the request stays open for reception. */
    Map<String, Object> choose(UUID tid, ServiceIdentity edge, UUID offerId, String patientRef, Instant slotStart) {
        return tenantScope.run(tid, () -> {
            UUID patientId = patientRefs.patientIdFor(patientRef).orElseThrow(BookingRequestService::notOwner);
            BookingRequestRepository.Offer offer = repo.findOffer(tid, offerId).orElseThrow(ApiException::notFound);
            Req r = repo.find(tid, offer.appointmentId()).orElseThrow(ApiException::notFound);
            if (!r.patientId().equals(patientId)) throw notOwner();
            Instant now = clock.now();
            if (!"open".equals(offer.status()) || !"requested".equals(r.status()) || !offer.expiresAt().isAfter(now)) throw alreadyDecided();
            if (slotStart == null) {
                repo.closeOffer(tid, offerId, "none", null);
                record(tid, edge, "booking_request.offer_declined", r.id(), Map.of("patientRef", patientRef, "offerId", offerId));
                return Map.of("appointmentId", r.id(), "status", "REQUESTED");
            }
            if (!offer.slots().contains(slotStart)) throw invalid("slotStart must be one of the offered times.");
            if (staffSync.hiddenFromOnlineBooking().contains(r.doctorId())) { // ADM-032: licence lapsed after the offer
                throw new ApiException(HttpStatus.CONFLICT, "doctor-not-bookable", "Doctor not available online", "This doctor cannot be booked online at the moment. Please call the clinic.");
            }
            int minutes = slotValidator.validate(tid, r.doctorId(), slotStart, now);
            Instant end = slotStart.plus(minutes, ChronoUnit.MINUTES);
            if (repo.overlaps(tid, r.doctorId(), slotStart, end, r.id())) throw slotTaken(tid, r);
            if (repo.closeOffer(tid, offerId, "chosen", slotStart) == 0) throw alreadyDecided();
            try {
                if (repo.decide(tid, r.id(), "scheduled", slotStart, end, offer.createdBy(), now) == 0) throw alreadyDecided();
            } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
                throw SlotValidator.slotTakenOrRethrow(e);
            }
            repo.closeOffers(tid, r.id());
            finishConfirm(tid, offer.createdBy(), r, slotStart, "booking_request.offer_chosen");
            waitlist.onSlotFreed(tid, r.doctorId(), r.start()); // the original hold is released
            return Map.of("appointmentId", r.id(), "status", "CONFIRMED");
        });
    }

    // ---- ACC-009: past its SLA ---------------------------------------------------------------------------------------------

    /** Raises one escalation per overdue request of the bound tenant (CAS on escalated_at). Returns how many. */
    @Transactional(propagation = Propagation.MANDATORY)
    int escalateDue() {
        UUID tid = tenantContext.current();
        Instant now = clock.now();
        int n = 0;
        for (Req r : repo.dueForEscalation(tid, now, 100)) {
            if (!repo.markEscalated(tid, r.id(), now)) continue;
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("reviewerRole", "receptionist");
            extra.put("notifyOwner", true);
            extra.put("slaDueAt", r.slaDueAt());
            routed(tid, r.id(), r.doctorId(), r.start(), "escalated", extra);
            audit.record(tid, "system", null, "booking sla", "scheduler", null, "booking_request.escalated", "appointment", r.id(), null, Map.of("slaDueAt", r.slaDueAt()));
            n++;
        }
        return n;
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------------

    @Transactional(propagation = Propagation.MANDATORY)
    void finishConfirm(UUID tid, UUID staffId, Req r, Instant start, String auditAction) {
        appointments.recallBooked(tid, r.patientId(), r.doctorId(), r.id(), start);
        publishBooked(tid, r.id(), r.doctorId(), start, "scheduled");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("channel", r.channel());
        extra.put("decisionSource", "staff");
        if (staffId != null) extra.put("decidedBy", staffId);
        routed(tid, r.id(), r.doctorId(), start, "confirmed", extra);
        if (staffId != null) recordStaff(tid, staffId, auditAction, r.id(), Map.of("moved", !start.equals(r.start())));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    boolean sameSession(UUID tid, UUID doctorId, Instant a, Instant b) {
        if (!clock.clinicDate(tid, a).equals(clock.clinicDate(tid, b))) return false;
        var ba = scheduleRepo.blockAt(tid, doctorId, a);
        var bb = scheduleRepo.blockAt(tid, doctorId, b);
        return ba.isPresent() && bb.isPresent() && ba.get().id().equals(bb.get().id());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    ApiException slotTaken(UUID tid, Req r) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("code", "SLOT_TAKEN");
        alternatives.nearest(tid, r.doctorId(), r.start()).ifPresent(a -> extra.put("nearestAlternative", a.toString()));
        return new ApiException(HttpStatus.CONFLICT, "slot-taken", "Slot no longer available", "That slot is not available.", extra);
    }

    private void publishBooked(UUID tid, UUID id, UUID doctorId, Instant start, String status) {
        publishBooked(tid, id, doctorId, start, status, null);
    }

    private void publishBooked(UUID tid, UUID id, UUID doctorId, Instant start, String status, String actedByRef) {
        Map<String, Object> data = new LinkedHashMap<>(Map.of("appointmentId", id, "doctorId", doctorId, "startTime", start, "status", status));
        if (actedByRef != null) data.put("actedByRef", actedByRef); // IDC-011
        events.publish(tid, DomainEventType.APPOINTMENT_BOOKED, id, data);
    }

    private void routed(UUID tid, UUID id, UUID doctorId, Instant start, String outcome, Map<String, Object> extra) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("appointmentId", id);
        data.put("doctorId", doctorId);
        data.put("startTime", start);
        data.put("outcome", outcome);
        data.putAll(extra);
        events.publish(tid, DomainEventType.BOOKING_ROUTED, id, data);
    }

    private void record(UUID tid, ServiceIdentity edge, String action, UUID id, Map<String, Object> details) {
        audit.record(tid, "system", null, InternalSchedulingService.ACTOR, edge.serviceId(), null, action, "appointment", id, null, details);
    }

    private void recordStaff(UUID tid, UUID staffId, String action, UUID id, Map<String, Object> details) {
        var actor = actors.findActor(tid, staffId).orElseThrow();
        audit.record(tid, "staff", staffId, actor.name(), actor.role(), null, action, "appointment", id, null, details);
    }

    private static int offsetOf(String cursor) {
        try {
            return cursor == null ? 0 : Math.max(0, Integer.parseInt(cursor)); // shortcut: offset cursor, upgrade to keyset if inboxes outgrow a few hundred rows
        } catch (NumberFormatException e) {
            throw invalid("cursor is not valid.");
        }
    }

    private static ApiException alreadyDecided() {
        return new ApiException(HttpStatus.CONFLICT, "already-decided", "Already decided", "This request was already decided.", Map.of("code", "ALREADY_DECIDED"));
    }

    private static ApiException notOwner() {
        return new ApiException(HttpStatus.FORBIDDEN, "not-owner", "Not the patient's appointment", "That appointment does not belong to this patient.", Map.of("code", "NOT_OWNER"));
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
