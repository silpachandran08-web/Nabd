package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.VisitCompletedListener;
import com.nabd.hms.engagement.dto.ReviewSettingsRequest;
import com.nabd.hms.engagement.dto.ReviewSettingsResponse;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.NotificationPreferences;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * COM-056 (FRD PAT-26, CEO-14): after a completed visit every patient gets the same thank-you with the clinic's Google review link,
 * once per patient per cap window (default 6 months), after the clinic's delay (default 2 h). No rating step and no filtering on
 * sentiment: the only things that stop a request are no link set, the patient's own "reviews" opt-out, no consent (the purpose is
 * MARKETING class, checked by the notification port), no approved template, and the cap. Quiet hours and prayer windows are applied
 * by the Comms Gateway (BULK lane). The gating flag is stored (off for everyone, owner-acknowledged) but changes nothing here.
 */
@Service
class ReviewService implements VisitCompletedListener {

    static final Duration SEND_WINDOW = Duration.ofHours(24); // a request quiet hours push past this is dropped, not sent days late
    // shortcut: the narrowest known review-link shapes (host -> required path prefix); google.com/url, g.co and goo.gl are open redirectors and stay out. Extend when Google adds a shape.
    static final Map<String, String> HOSTS = Map.of("g.page", "/", "search.google.com", "/local/writereview", "www.google.com", "/maps/", "maps.app.goo.gl", "/");
    private static final String SUBJECT = "review_request";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH);

    private final ReviewRepository repo;
    private final ClinicClock clock;
    private final TenantContext tenant;
    private final NotificationPort notifications;
    private final NotificationPreferences preferences;
    private final PatientDemographics patients;
    private final ActorDirectory actors;
    private final AuditService audit;

    ReviewService(ReviewRepository repo, ClinicClock clock, TenantContext tenant, NotificationPort notifications, NotificationPreferences preferences,
                  PatientDemographics patients, ActorDirectory actors, AuditService audit) {
        this.repo = repo;
        this.clock = clock;
        this.tenant = tenant;
        this.notifications = notifications;
        this.preferences = preferences;
        this.patients = patients;
        this.actors = actors;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public ReviewSettingsResponse get() {
        return view(repo.settings(tenant.current()));
    }

    @Transactional
    public ReviewSettingsResponse put(UUID staffId, ReviewSettingsRequest req) {
        UUID t = tenant.current();
        String url = req.googleReviewUrl() == null || req.googleReviewUrl().isBlank() ? null : req.googleReviewUrl().trim();
        if (url != null && !validLink(url)) {
            throw unprocessable("INVALID_REVIEW_LINK", "Invalid review link", "Use the https link Google gives you for your place (for example a g.page or Google Maps review link).");
        }
        if (req.delayMinutes() < 0 || req.delayMinutes() > 10080 || req.capMonths() < 1 || req.capMonths() > 24) {
            throw unprocessable("INVALID_REVIEW_SETTINGS", "Invalid review settings", "The delay is 0 to 10080 minutes and the cap 1 to 24 months.");
        }
        boolean gating = req.gating().enabled();
        ReviewRepository.Settings before = repo.settings(t);
        Instant ack = null;
        if (gating) {
            if (req.gating().riskAcknowledgedAt() == null) {
                throw unprocessable("RISK_NOT_ACKNOWLEDGED", "Risk not acknowledged", "Confirm the disclosed risk before turning on filtered review requests.");
            }
            ack = before.gating() && before.ackAt() != null ? before.ackAt() : clock.now(); // the server's time, never the client's
        }
        ReviewRepository.Settings next = new ReviewRepository.Settings(url, req.delayMinutes(), req.capMonths(), gating, ack);
        repo.upsert(t, staffId, next, gating ? staffId : null);
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow();
        audit.record(t, "staff", staffId, actor.name(), actor.role(), null, "review_settings.updated", "review_settings", t,
                Map.of("linkSet", before.url() != null, "delayMinutes", before.delayMin(), "capMonths", before.capMonths(), "gatingEnabled", before.gating()),
                Map.of("linkSet", url != null, "delayMinutes", next.delayMin(), "capMonths", next.capMonths(), "gatingEnabled", gating));
        if (gating && !before.gating()) {
            audit.record(t, "staff", staffId, actor.name(), actor.role(), null, "review_settings.gating_risk_acknowledged", "review_settings", t, null, Map.of("gatingEnabled", true));
        }
        return view(next);
    }

    @Override
    @Transactional
    public void onVisitCompleted(UUID entryId) {
        UUID t = tenant.current();
        ReviewRepository.Settings s = repo.settings(t);
        if (s.url() == null) return;
        Optional<UUID> found = repo.completedVisitPatient(t, entryId);
        if (found.isEmpty()) return;
        UUID patientId = found.get();
        NotificationPreferences.Prefs prefs = preferences.of(patientId);
        if (!prefs.wants("reviews")) return;
        String language = prefs.language() == null ? "en" : prefs.language();
        if (!notifications.sendable(NotificationPurpose.REVIEW_REQUEST, language)) return; // no approved template: retrying will not help
        Instant now = clock.now();
        ZoneId zone = clock.zone(t);
        if (repo.askedSince(t, patientId, now.atZone(zone).minusMonths(s.capMonths()).toInstant())) return;
        String first = patients.find(patientId).map(d -> firstName(d.name())).orElse(null);
        if (first == null) return;
        Instant sendAt = now.plus(Duration.ofMinutes(s.delayMin()));
        Optional<UUID> id = repo.insert(t, entryId, patientId, sendAt);
        if (id.isEmpty()) return; // redelivered event
        NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.REVIEW_REQUEST, SUBJECT, id.get(), patientId, null, language,
                List.of(first, now.atZone(zone).toLocalDate().format(DAY), s.url()), null, sendAt, sendAt.plus(SEND_WINDOW), "review:" + entryId));
        if (!"requested".equalsIgnoreCase(out.status())) { // e.g. no marketing consent: nothing was sent, so it must not count towards the cap
            repo.delete(id.get());
            return;
        }
        repo.setRequest(id.get(), out.requestId());
    }

    static boolean validLink(String url) {
        try {
            URI u = new URI(url);
            String prefix = u.getHost() == null ? null : HOSTS.get(u.getHost().toLowerCase(Locale.ROOT));
            String path = u.getPath() == null ? "" : u.getPath();
            String query = u.getQuery() == null ? "" : u.getQuery();
            return "https".equals(u.getScheme()) && u.getUserInfo() == null && prefix != null && url.length() <= 500
                    && path.length() > prefix.length() - (prefix.endsWith("/") ? 0 : 1) && path.startsWith(prefix) && !path.contains("..")
                    && !query.contains("://"); // a redirect target in the query
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    private static String firstName(String name) {
        if (name == null || name.isBlank()) return null;
        return name.trim().split("\\s+")[0];
    }

    private static ReviewSettingsResponse view(ReviewRepository.Settings s) {
        return new ReviewSettingsResponse(s.url(), s.delayMin(), s.capMonths(), new ReviewSettingsResponse.Gating(s.gating(), s.ackAt()));
    }

    private static ApiException unprocessable(String code, String title, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code.toLowerCase(Locale.ROOT).replace('_', '-'), title, detail, Map.of("code", code));
    }
}
