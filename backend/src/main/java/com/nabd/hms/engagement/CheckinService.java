package com.nabd.hms.engagement;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.VisitCompletedListener;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.nursing.api.CheckinInbox;
import com.nabd.hms.patient.api.NotificationPreferences;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import com.nabd.hms.shared.notify.InboundButtonListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * COM-046: the day after a completed visit the patient is asked "How are you feeling after your visit with Dr X?" (utility template,
 * doctor name only, no advice). Skipped when the clinic switched check-ins off (or off for that visit type), the patient turned
 * feedback messages off, or another visit is booked within 48 h. Sent at 10:00 clinic time; quiet hours and consent are applied by
 * the notification port. "Not well" opens a nurse-inbox item linked to the visit in the same transaction as the button press.
 */
@Service
class CheckinService implements VisitCompletedListener, InboundButtonListener {

    static final LocalTime SEND_AT = LocalTime.of(10, 0);
    static final Duration OTHER_VISIT_WINDOW = Duration.ofHours(48);
    static final Duration SEND_WINDOW = Duration.ofHours(12); // a check-in that quiet hours push past this is dropped, not sent two days late
    static final Map<String, String> PAYLOADS = Map.of("CHECKIN_GOOD", "good", "CHECKIN_NOT_WELL", "not_well", "CHECKIN_TALK", "talk");
    private static final String SUBJECT = "engagement_checkin";

    private final CheckinRepository repo;
    private final ClinicClock clock;
    private final TenantContext tenant;
    private final NotificationPort notifications;
    private final NotificationPreferences preferences;
    private final ActorDirectory actors;
    private final CheckinInbox inbox;
    private final EventPublisher events;
    private final AuditService audit;

    CheckinService(CheckinRepository repo, ClinicClock clock, TenantContext tenant, NotificationPort notifications, NotificationPreferences preferences,
                   ActorDirectory actors, CheckinInbox inbox, EventPublisher events, AuditService audit) {
        this.repo = repo;
        this.clock = clock;
        this.tenant = tenant;
        this.notifications = notifications;
        this.preferences = preferences;
        this.actors = actors;
        this.inbox = inbox;
        this.events = events;
        this.audit = audit;
    }

    @Override
    @Transactional
    public void onVisitCompleted(UUID entryId) {
        UUID t = tenant.current();
        Optional<CheckinRepository.Visit> found = repo.visit(t, entryId);
        if (found.isEmpty()) return;
        CheckinRepository.Visit v = found.get();
        CheckinRepository.Settings s = repo.settings(t);
        if (!s.enabled() || s.disabledVisitTypes().contains(repo.vaccination(t, entryId) ? "vaccination" : "consultation")) return;
        NotificationPreferences.Prefs prefs = preferences.of(v.patientId());
        if (!prefs.wants("feedback")) return;
        Instant now = clock.now();
        if (repo.otherVisitWithin(t, v.patientId(), now, now.plus(OTHER_VISIT_WINDOW))) return;
        String doctor = v.doctorId() == null ? null : actors.findActor(t, v.doctorId()).map(ActorDirectory.Actor::name).orElse(null);
        if (doctor == null || !notifications.sendable(NotificationPurpose.CHECKIN_FEEDBACK, prefs.language() == null ? "en" : prefs.language())) return; // nothing to send, retrying will not help
        ZoneId zone = clock.zone(t);
        Instant sendAt = now.atZone(zone).toLocalDate().plusDays(1).atTime(SEND_AT).atZone(zone).toInstant();
        Optional<UUID> id = repo.insert(t, entryId, v.patientId(), v.doctorId(), sendAt);
        if (id.isEmpty()) return; // redelivered event
        NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.CHECKIN_FEEDBACK, SUBJECT, id.get(), v.patientId(), null, null,
                List.of(doctor), null, sendAt, sendAt.plus(SEND_WINDOW), "checkin:" + entryId));
        if (!"requested".equalsIgnoreCase(out.status())) { // not accepted (e.g. no consent): nothing was sent, so there is nothing for a later button press to answer
            repo.delete(id.get());
            return;
        }
        repo.setRequest(id.get(), out.requestId());
    }

    /** A button press on the check-in message. Other payloads, and presses with no sent check-in waiting, are ignored. */
    @Override
    @Transactional
    public void onButton(UUID patientId, String payload) {
        if (payload == null) return;
        String response = PAYLOADS.get(payload.trim().toUpperCase(Locale.ROOT));
        if (response == null) return;
        UUID t = tenant.current();
        String routedTo = switch (response) {
            case "not_well" -> "nurse_inbox";
            case "talk" -> "reception_thread"; // recorded only: the hand-over to reception waits on DECISIONS_PENDING (COM-046)
            default -> null;
        };
        repo.answerOpen(t, patientId, response, routedTo, clock.now()).ifPresent(r -> {
            audit.record(t, "system", null, "System", "System", null, "engagement.checkin_answered", SUBJECT, r.id(), null, Map.of("response", response));
            if ("not_well".equals(response)) {
                inbox.openForCheckin(t, patientId, r.encounterId(), r.id());
                events.publish(t, DomainEventType.ENGAGEMENT_CHECKIN_NOT_WELL, r.id(),
                        Map.of("encounterId", r.encounterId().toString(), "patientId", patientId.toString()));
            }
        });
    }
}
