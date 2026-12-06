package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.engagement.dto.CallOutcomeRequest;
import com.nabd.hms.engagement.dto.CallOutcomeResponse;
import com.nabd.hms.engagement.dto.CallbackItem;
import com.nabd.hms.engagement.dto.CallbackPage;
import com.nabd.hms.engagement.dto.RecallReportResponse;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.notify.CancelReason;
import com.nabd.hms.shared.notify.NotificationPort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * COM-055: the desk callback list (recalls that fell to 'callback' plus the NB-116 missed follow-ups, most overdue first), the call log
 * and the owner's recall report. A call outcome never invents a booking: 'booked' needs a real appointment of that patient.
 */
@Service
public class RecallCallbackService {

    static final int PAGE = 50;
    /** NB-116: a still-scheduled follow-up this many days past its start was never rebooked. */
    static final int STALE_DAYS = 15;
    // DECISIONS_PENDING (COM-055): the try-again gap after 'no answer' / a plain snooze (the story only fixes 7 for snooze).
    static final int NO_ANSWER_DAYS = 1;
    static final int SNOOZE_DAYS = 7;

    private final RecallCallbackRepository repo;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final NotificationPort notifications;

    RecallCallbackService(RecallCallbackRepository repo, ClinicClock clock, AuditService audit, ActorDirectory actors, NotificationPort notifications) {
        this.repo = repo;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.notifications = notifications;
    }

    @Transactional(readOnly = true)
    public CallbackPage callbacks(UUID tenantId, UUID doctorId, String cursor) {
        int offset = offset(cursor);
        LocalDate today = clock.clinicDate(tenantId);
        List<CallbackItem> all = new ArrayList<>();
        List<RecallCallbackRepository.RecallRow> recalls = repo.callbackRecalls(tenantId, doctorId, today);
        List<RecallCallbackRepository.MissedRow> missed = repo.missedFollowUps(tenantId, doctorId, clock.now().minus(STALE_DAYS, ChronoUnit.DAYS));
        Set<UUID> doctorIds = new HashSet<>();
        recalls.forEach(r -> doctorIds.add(r.doctorId()));
        missed.forEach(m -> doctorIds.add(m.doctorId()));
        doctorIds.remove(null);
        Map<UUID, ActorDirectory.Actor> names = actors.findActors(tenantId, doctorIds);
        for (var r : recalls) {
            all.add(new CallbackItem("recall", r.id(), null, new CallbackItem.Patient(r.patientId(), r.patientName(), r.phone()), doctor(names, r.doctorId()),
                    r.reason(), r.dueDate(), overdue(today, r.dueDate()), r.messagesSent(), r.attempts(), r.lastOutcome(), r.snoozeUntil()));
        }
        for (var m : missed) {
            LocalDate day = clock.clinicDate(tenantId, m.start());
            all.add(new CallbackItem("missed_follow_up", null, m.appointmentId(), new CallbackItem.Patient(m.patientId(), m.patientName(), m.phone()),
                    doctor(names, m.doctorId()), null, day, overdue(today, day), 0, 0, null, null));
        }
        all.sort(Comparator.comparingInt(CallbackItem::daysOverdue).reversed().thenComparing(CallbackItem::kind));
        int end = Math.min(all.size(), offset + PAGE);
        List<CallbackItem> page = offset >= all.size() ? List.of() : all.subList(offset, end);
        return new CallbackPage(page, end < all.size() ? Integer.toString(end) : null); // shortcut: offset cursor over a capped in-memory merge
    }

    @Transactional
    public CallOutcomeResponse logOutcome(UUID tenantId, UUID staffId, UUID recallId, CallOutcomeRequest req) {
        RecallCallbackRepository.Open recall = repo.lock(tenantId, recallId).orElseThrow(ApiException::notFound);
        if (!List.of("pending", "messaged", "callback").contains(recall.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "recall-closed", "Recall closed", "This recall is already booked or closed.", Map.of("code", "RECALL_CLOSED"));
        }
        String outcome = req.outcome();
        UUID appointmentId = null;
        if ("booked".equals(outcome)) {
            appointmentId = req.appointmentId() != null ? req.appointmentId() : repo.nextAppointment(tenantId, recall.patientId(), recall.doctorId(), clock.now()).orElse(null);
            if (appointmentId == null) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "appointment-required", "Book the visit first",
                        "No scheduled appointment was found for this patient. Book it, then log the call.", Map.of("code", "APPOINTMENT_REQUIRED"));
            }
            if (!repo.appointmentOfPatient(tenantId, appointmentId, recall.patientId())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "appointment-not-patients", "Appointment not found for this patient",
                        "Pick one of this patient's appointments.", Map.of("code", "APPOINTMENT_NOT_FOUND"));
            }
        }
        LocalDate snoozeUntil = null;
        if (outcome.equals("no_answer") || outcome.equals("snoozed")) {
            int days = req.snoozeDays() != null ? req.snoozeDays() : outcome.equals("no_answer") ? NO_ANSWER_DAYS : SNOOZE_DAYS;
            snoozeUntil = clock.clinicDate(tenantId).plusDays(days);
        }
        repo.insertOutcome(tenantId, recallId, staffId, outcome, snoozeUntil, appointmentId);
        String status = switch (outcome) {
            case "booked" -> "booked";
            case "declined", "closed" -> "cancelled";
            default -> recall.status();
        };
        if (!status.equals(recall.status())) {
            repo.setStatus(tenantId, recallId, status, appointmentId);
        }
        if (!status.equals("callback") && !status.equals("pending") && !status.equals("messaged")) {
            notifications.cancelBySubject(RecallService.SUBJECT, recallId, CancelReason.SUBJECT_CHANGED);
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("outcome", outcome);
        after.put("status", status);
        if (snoozeUntil != null) after.put("snoozeUntil", snoozeUntil.toString());
        if (appointmentId != null) after.put("appointmentId", appointmentId.toString());
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElse(null);
        audit.record(tenantId, "staff", staffId, actor == null ? "Staff" : actor.name(), actor == null ? "Staff" : actor.role(), null,
                "recall_order.call_logged", RecallService.SUBJECT, recallId, Map.of("status", recall.status()), after);
        return new CallOutcomeResponse(status, repo.attempts(tenantId, recallId), snoozeUntil);
    }

    @Transactional(readOnly = true)
    public RecallReportResponse report(UUID tenantId, String month, String groupBy) {
        YearMonth ym;
        try {
            ym = month == null ? YearMonth.from(clock.clinicDate(tenantId)) : YearMonth.parse(month);
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-month", "Invalid month", "The month must look like 2026-12.");
        }
        boolean byRule = groupBy == null || groupBy.equals("rule");
        if (!byRule && !groupBy.equals("doctor")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-group-by", "Invalid grouping", "Group by rule or doctor.");
        }
        var rows = repo.report(tenantId, ym.atDay(1), ym.atEndOfMonth(), byRule);
        Map<UUID, ActorDirectory.Actor> names = byRule ? Map.of() : actors.findActors(tenantId, rows.stream().map(r -> uuid(r.key())).filter(java.util.Objects::nonNull).toList());
        return new RecallReportResponse(ym.toString(), byRule ? "rule" : "doctor", repo.currency(tenantId), rows.stream().map(r -> {
            UUID id = byRule ? null : uuid(r.key());
            String label = byRule ? r.label() : id != null && names.containsKey(id) ? names.get(id).name() : "";
            BigDecimal pct = r.due() == 0 ? BigDecimal.ZERO : BigDecimal.valueOf(r.booked() * 100L).divide(BigDecimal.valueOf(r.due()), 1, RoundingMode.HALF_UP);
            return new RecallReportResponse.Row(r.key(), label, r.due(), r.messaged(), r.booked(), pct, r.revenueMinor());
        }).toList());
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int offset(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(cursor));
        } catch (NumberFormatException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-cursor", "Invalid cursor", "The cursor is not valid.");
        }
    }

    private static int overdue(LocalDate today, LocalDate due) {
        return (int) Math.max(0, ChronoUnit.DAYS.between(due, today));
    }

    private static CallbackItem.Doctor doctor(Map<UUID, ActorDirectory.Actor> names, UUID id) {
        return id == null ? null : new CallbackItem.Doctor(id, names.containsKey(id) ? names.get(id).name() : null);
    }
}
