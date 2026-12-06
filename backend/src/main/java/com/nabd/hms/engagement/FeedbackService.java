package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantScope;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * COM-057: post-visit feedback from the chat (score 0-10, optional patient-tapped category, optional comment kept encrypted) and the
 * NPS rollup. Independence from COM-056: this class and the review-request code share no state; the score is never an input to who is
 * asked for a review (a test pins that the review-request logic does not touch feedback_responses). NPS = promoters (9-10) minus detractors (0-6).
 */
@Service
public class FeedbackService {

    static final Set<String> CATEGORIES = Set.of("waiting_time", "billing", "staff_behaviour", "cleanliness", "doctor_communication", "privacy");
    static final int MAX_COMMENT = 500;
    static final int MAX_DAYS = 366;

    public record Recorded(UUID feedbackId) {
    }

    public record Row(UUID key, int n, int promoters, int passives, int detractors, Integer nps) {
    }

    public record Nps(Integer nps, int promoters, int passives, int detractors, int n, List<Map<String, Object>> categories, List<Row> rows) {
    }

    private final FeedbackRepository repo;
    private final TenantScope scope;
    private final FieldCipher cipher;
    private final EventPublisher events;
    private final AuditService audit;
    private final ClinicClock clock;

    FeedbackService(FeedbackRepository repo, TenantScope scope, FieldCipher cipher, EventPublisher events, AuditService audit, ClinicClock clock) {
        this.repo = repo;
        this.scope = scope;
        this.cipher = cipher;
        this.events = events;
        this.audit = audit;
        this.clock = clock;
    }

    /** From the chat edge (internal caller). The visit must be completed in this clinic; the patient and doctor come from the visit. */
    public Recorded record(UUID tenantId, UUID encounterId, int score, String category, String comment, boolean wantsCallback) {
        if (score < 0 || score > 10) throw bad("score must be 0 to 10.");
        if (category != null && !CATEGORIES.contains(category)) throw bad("category is not one of the listed choices.");
        String text = comment == null || comment.isBlank() ? null : comment.strip();
        if (text != null && text.length() > MAX_COMMENT) throw bad("comment is at most " + MAX_COMMENT + " characters.");
        return scope.run(tenantId, () -> {
            FeedbackRepository.Visit v = repo.completedVisit(tenantId, encounterId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "No completed visit to give feedback on."));
            UUID id = UUID.randomUUID();
            byte[] enc = text == null ? null : cipher.encrypt(text.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(tenantId, "feedback_responses", "comment_enc", id));
            if (!repo.insert(id, tenantId, encounterId, v, score, category, enc, wantsCallback && score <= 6)) {
                throw new ApiException(HttpStatus.CONFLICT, "ALREADY_ANSWERED", "Already answered", "This visit's feedback was already recorded.");
            }
            audit.record(tenantId, "system", null, "System", "System", null, "engagement.feedback_received", "feedback_response", id, null, Map.of("score", score));
            Map<String, Object> data = new java.util.HashMap<>();
            data.put("feedbackId", id.toString());
            data.put("score", score);
            if (v.doctorId() != null) data.put("doctorId", v.doctorId().toString());
            events.publish(tenantId, DomainEventType.ENGAGEMENT_FEEDBACK_RECEIVED, id, data);
            return new Recorded(id);
        });
    }

    /** The owner dashboard rollup. doctorOnly (a doctor's own view) narrows every number to that doctor. */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Nps nps(UUID tenantId, LocalDate from, LocalDate to, boolean byDoctor, UUID doctorOnly) {
        LocalDate end = to != null ? to : clock.clinicDate(tenantId);
        LocalDate start = from != null ? from : end.minusDays(29);
        if (start.isAfter(end) || start.plusDays(MAX_DAYS).isBefore(end)) throw bad("from must not be after to, and the range is at most " + MAX_DAYS + " days.");
        Instant a = clock.dayStart(tenantId, start);
        Instant b = clock.dayStart(tenantId, end.plusDays(1));
        List<Row> rows = new ArrayList<>();
        int p = 0, pa = 0, d = 0;
        for (FeedbackRepository.Group g : repo.groups(byDoctor, a, b, doctorOnly)) {
            rows.add(new Row(g.key(), g.promoters() + g.passives() + g.detractors(), g.promoters(), g.passives(), g.detractors(), nps(g.promoters(), g.passives(), g.detractors())));
            p += g.promoters();
            pa += g.passives();
            d += g.detractors();
        }
        List<Map<String, Object>> cats = repo.categories(a, b, doctorOnly).stream().map(e -> Map.<String, Object>of("key", e.getKey(), "count", e.getValue())).toList();
        return new Nps(nps(p, pa, d), p, pa, d, p + pa + d, cats, rows);
    }

    /** Whole-number NPS, null when there are no answers. */
    static Integer nps(int promoters, int passives, int detractors) {
        int n = promoters + passives + detractors;
        return n == 0 ? null : (int) Math.round(100.0 * (promoters - detractors) / n);
    }

    private static ApiException bad(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
