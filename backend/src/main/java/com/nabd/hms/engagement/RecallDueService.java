package com.nabd.hms.engagement;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.patient.api.NotificationPreferences;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.shared.notify.CancelReason;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-054: the daily pass that messages patients whose recall is due within {@code leadDays} (default 3), for the bound clinic.
 * One recall_due request per recall in the BULK lane (the Comms Gateway applies quiet hours, prayer windows and the quality
 * throttle); its send window is {@value #WINDOW_DAYS} days, so a paused lane lets it expire instead of going out late. States:
 * pending -> messaged (first request) -> a second request after {@value #REPEAT_DAYS} days with no booking -> after the rule's
 * max_messages (default 2) and one more gap: callback, with callback_after = today + the rule's callback_after_days (default 7).
 * No consent, a "recalls" opt-out or a recall whose window has gone by without a message go straight to callback (callback_after =
 * today). Before every step the patient's bookings are checked: any booking with the recall's doctor within +-7 days of the due
 * date (desk, WhatsApp or web) makes it 'booked' and stops the messages. Idempotent: the dedupe key is recall + message number.
 * shortcut: the template has no booking button yet: the Edge half is built (RecallBookIntent, signed action rb:<doctor>:<due date>) but the
 * Comms Gateway does not send a Meta quick-reply button and Core passes no action, so the message still invites the patient to reply (COM-054 report).
 */
@Service
@Transactional
public class RecallDueService {

    static final int WINDOW_DAYS = 3;
    static final int REPEAT_DAYS = 3;
    static final int BATCH = 500;
    private static final String SUBJECT = RecallService.SUBJECT;

    private final RecallRepository repo;
    private final ClinicClock clock;
    private final NotificationPort notifications;
    private final NotificationPreferences preferences;
    private final PatientDemographics patients;
    private final EventPublisher events;
    private final AuditService audit;
    private final int leadDays;

    RecallDueService(RecallRepository repo, ClinicClock clock, NotificationPort notifications, NotificationPreferences preferences,
                     PatientDemographics patients, EventPublisher events, AuditService audit,
                     @Value("${app.engagement.recall-lead-days:3}") int leadDays) {
        this.repo = repo;
        this.clock = clock;
        this.notifications = notifications;
        this.preferences = preferences;
        this.patients = patients;
        this.events = events;
        this.audit = audit;
        this.leadDays = Math.max(0, leadDays);
    }

    /** Returns the number of messages requested. */
    public int run(UUID tenantId) {
        LocalDate today = clock.clinicDate(tenantId);
        Instant now = clock.now();
        int sent = 0;
        for (RecallRepository.Due d : repo.due(tenantId, today.plusDays(leadDays), BATCH)) {
            var booking = repo.bookingBetween(tenantId, d.patientId(), d.doctorId(), clock.dayStart(tenantId, d.dueDate().minusDays(RecallService.WINDOW_DAYS)),
                    clock.dayStart(tenantId, d.dueDate().plusDays(RecallService.WINDOW_DAYS + 1)));
            if (booking.isPresent()) { // booked by any route: stop, and void a reminder still waiting to go
                repo.markBookedById(tenantId, d.id(), booking.get());
                notifications.cancelBySubject(SUBJECT, d.id(), CancelReason.SUBJECT_CHANGED);
                record(tenantId, "recall_order.booked", d.id(), Map.of("status", "booked", "appointmentId", booking.get().toString()));
                continue;
            }
            if (d.messagesSent() == 0) {
                sent += first(tenantId, d, today, now);
            } else if (d.lastMessagedAt() != null && !now.isBefore(d.lastMessagedAt().plus(Duration.ofDays(REPEAT_DAYS)))) {
                if (d.messagesSent() >= d.maxMessages()) {
                    callback(tenantId, d, today.plusDays(d.callbackAfterDays()), "no_booking_after_messages");
                } else {
                    sent += request(tenantId, d, today, now, d.messagesSent() + 1) ? 1 : 0;
                }
            }
        }
        return sent;
    }

    private int first(UUID tenantId, RecallRepository.Due d, LocalDate today, Instant now) {
        if (today.isAfter(d.dueDate().plusDays(WINDOW_DAYS))) { // never sent in its window: a late message would mislead
            callback(tenantId, d, today, "window_passed");
            return 0;
        }
        if (!preferences.of(d.patientId()).wants("recalls")) {
            callback(tenantId, d, today, "opted_out");
            return 0;
        }
        return request(tenantId, d, today, now, 1) ? 1 : 0;
    }

    /** True when a request was made. A blocked request (no consent) sends the order to the desk's callback list. */
    private boolean request(UUID tenantId, RecallRepository.Due d, LocalDate today, Instant now, int number) {
        NotificationPreferences.Prefs prefs = preferences.of(d.patientId());
        if (!prefs.wants("recalls")) {
            callback(tenantId, d, today, "opted_out");
            return false;
        }
        String language = prefs.language() == null ? "en" : prefs.language();
        if (!notifications.sendable(NotificationPurpose.RECALL_DUE, language)) return false; // no approved template yet: the next pass retries
        String first = patients.find(d.patientId()).map(p -> p.name() == null ? "" : p.name().trim().split("\\s+")[0]).filter(n -> !n.isEmpty()).orElse(null);
        if (first == null) {
            callback(tenantId, d, today, "no_name");
            return false;
        }
        NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.RECALL_DUE, SUBJECT, d.id(), d.patientId(), null, language,
                List.of(first), null, now, now.plus(Duration.ofDays(WINDOW_DAYS)), "recall:" + d.id() + ":" + number));
        if (!"requested".equalsIgnoreCase(out.status())) { // blocked: no messaging consent
            callback(tenantId, d, today, "not_messageable");
            return false;
        }
        repo.markMessaged(tenantId, d.id(), now);
        record(tenantId, "recall_order.messaged", d.id(), Map.of("messageNumber", number));
        if (number == 1) {
            events.publish(tenantId, DomainEventType.RECALL_DUE, d.id(),
                    Map.of("recallId", d.id().toString(), "patientId", d.patientId().toString(), "dueDate", d.dueDate().toString()));
        }
        return true;
    }

    private void callback(UUID tenantId, RecallRepository.Due d, LocalDate after, String reason) {
        repo.markCallback(tenantId, d.id(), after);
        record(tenantId, "recall_order.callback", d.id(), Map.of("reason", reason, "callbackAfter", after.toString()));
    }

    private void record(UUID tenantId, String action, UUID id, Map<String, Object> after) {
        audit.record(tenantId, "system", null, "System", "System", null, action, SUBJECT, id, null, after);
    }
}
