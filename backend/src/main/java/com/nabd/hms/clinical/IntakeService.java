package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.AllergyResponse;
import com.nabd.hms.clinical.dto.AllergyWriteRequest;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.NotificationPreferences;
import com.nabd.hms.patient.api.PatientDemographics;
import com.nabd.hms.shared.UuidV7;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-047: the optional pre-visit form. After a booking (a sweep, no change to the booking path) a clinic that switched intake on
 * sends the patient one WhatsApp message with a Flow button; the button carries a random single-use token bound to that appointment.
 * The Edge hands the answers over with the token; Core stores them sealed as PATIENT-REPORTED and unreviewed. Nothing reaches the
 * allergy register until a clinician confirms an entry (and chooses its severity: it is never guessed). Consent and quiet hours are
 * applied by the notification port; answers, names and tokens are never logged or put in events.
 */
@Service
class IntakeService {

    static final Duration MIN_LEAD = Duration.ofMinutes(30); // nothing is offered for a visit that starts sooner
    static final int BATCH = 100;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SUBJECT = "visit_intake";

    /** One answer as the doctor sees it; status is 'unconfirmed' until the same substance is on the register. */
    @io.swagger.v3.oas.annotations.media.Schema(name = "VisitIntakeAllergy")
    public record AllergyView(int index, String substance, String status) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "VisitIntakeView")
    public record View(UUID id, UUID appointmentId, Instant submittedAt, boolean patientReported, List<String> reasonChips, String reasonText,
                       boolean hasAllergies, List<AllergyView> allergies, String medicines, int cardPhotos, Instant reviewedAt) {
    }

    private final IntakeRepository repo;
    private final ClinicClock clock;
    private final TenantContext tenant;
    private final NotificationPort notifications;
    private final NotificationPreferences preferences;
    private final ActorDirectory actors;
    private final FieldCipher cipher;
    private final ObjectMapper json;
    private final EventPublisher events;
    private final AuditService audit;
    private final AllergyService allergies;
    private final PatientDemographics demographics;

    IntakeService(IntakeRepository repo, ClinicClock clock, TenantContext tenant, NotificationPort notifications, NotificationPreferences preferences,
                  ActorDirectory actors, FieldCipher cipher, ObjectMapper json, EventPublisher events, AuditService audit, AllergyService allergies, PatientDemographics demographics) {
        this.repo = repo;
        this.clock = clock;
        this.tenant = tenant;
        this.notifications = notifications;
        this.preferences = preferences;
        this.actors = actors;
        this.cipher = cipher;
        this.json = json;
        this.events = events;
        this.audit = audit;
        this.allergies = allergies;
        this.demographics = demographics;
    }

    @Transactional(readOnly = true)
    public boolean enabled() {
        return repo.enabled(tenant.current());
    }

    @Transactional
    public boolean setEnabled(boolean enabled, UUID staffId, String ip) {
        UUID t = tenant.current();
        repo.setEnabled(t, enabled, staffId, clock.now());
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        audit.record(t, "staff", staffId, a.name(), a.role(), ip, "intake.settings_changed", "visit_intake_settings", t, null, Map.of("enabled", enabled));
        return enabled;
    }

    /** One pass for the bound clinic: offers the form for booked visits that have none yet. @return offers requested */
    @Transactional
    public int sweep() {
        UUID t = tenant.current();
        if (!repo.enabled(t)) {
            return 0;
        }
        Instant now = clock.now();
        int n = 0;
        for (IntakeRepository.Due d : repo.due(t, now.plus(MIN_LEAD), BATCH)) {
            n += offer(t, d);
        }
        return n;
    }

    @Transactional(propagation = Propagation.MANDATORY) // only called inside sweep()'s transaction
    private int offer(UUID t, IntakeRepository.Due d) {
        NotificationPreferences.Prefs prefs = preferences.of(d.patientId());
        String lang = prefs.language() == null ? "en" : prefs.language();
        String doctor = d.doctorId() == null ? null : actors.findActor(t, d.doctorId()).map(ActorDirectory.Actor::name).orElse(null);
        if (doctor == null || !notifications.sendable(NotificationPurpose.VISIT_INTAKE_OFFER, lang)) {
            return 0; // nothing to send yet: the next sweep asks again
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = t + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant now = clock.now();
        var offerId = repo.insertOffer(t, d.appointmentId(), d.patientId(), sha256(token), d.start());
        if (offerId.isEmpty()) {
            return 0;
        }
        String name = demographics.find(d.patientId()).map(PatientDemographics.Demographics::name).orElse("");
        String first = name.isBlank() ? "there" : name.trim().split("\\s+")[0];
        NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.VISIT_INTAKE_OFFER, SUBJECT, d.appointmentId(), d.patientId(), null,
                lang, List.of(first, doctor, token), null, null, d.start(), "intake-offer:" + d.appointmentId()));
        if (!"requested".equalsIgnoreCase(out.status())) { // e.g. no consent: nothing was sent, so no later tap may use the token
            repo.spend(offerId.get(), now);
            return 0;
        }
        repo.setOfferRequest(offerId.get(), out.requestId());
        return 1;
    }

    /** Whether the token opens a form right now (used by the Flow's first call). Unknown, expired and used tokens answer the same. */
    @Transactional(readOnly = true)
    public boolean valid(String token) {
        return repo.openOffer(tenant.current(), sha256(token), clock.now()).isPresent();
    }

    /** Stores the answers once per token; the token is spent in the same transaction. @return the submission id */
    @Transactional
    public UUID submit(String token, IntakeAnswers answers, List<UUID> mediaRefs) {
        UUID t = tenant.current();
        Instant now = clock.now();
        IntakeRepository.Offer o = repo.openOffer(t, sha256(token), now).orElseThrow(IntakeService::invalidLink);
        if (!repo.consume(o.id(), now)) {
            throw invalidLink();
        }
        UUID id = UuidV7.next();
        byte[] sealed = cipher.encrypt(json.writeValueAsBytes(answers), FieldCipher.Aad.of(t, "visit_intake_submissions", "answers_enc", id));
        repo.insertSubmission(id, t, o.appointmentId(), o.patientId(), sealed, mediaRefs == null ? List.of() : mediaRefs, now);
        audit.record(t, "system", null, "System", "System", null, "intake.submitted", "visit_intake_submission", id, null,
                Map.of("appointmentId", o.appointmentId().toString(), "photos", mediaRefs == null ? 0 : mediaRefs.size()));
        events.publish(t, DomainEventType.ENGAGEMENT_INTAKE_SUBMITTED, id,
                Map.of("appointmentId", o.appointmentId().toString(), "submissionId", id.toString()));
        return id;
    }

    /** The patient's latest submissions, newest first, each labelled patient-reported. The caller has passed the clinical read gate. */
    @Transactional(readOnly = true)
    public List<View> forPatient(UUID patientId) {
        UUID t = tenant.current();
        List<IntakeRepository.Submission> rows = repo.forPatient(t, patientId, 5);
        if (rows.isEmpty()) {
            return List.of();
        }
        List<String> onRegister = allergies.list(t, patientId, false).stream().map(a -> a.substance().trim().toLowerCase()).toList();
        List<View> out = new ArrayList<>();
        for (IntakeRepository.Submission s : rows) {
            IntakeAnswers a = open(t, s);
            List<AllergyView> al = new ArrayList<>();
            for (int i = 0; i < a.allergies().size(); i++) {
                String name = a.allergies().get(i);
                al.add(new AllergyView(i, name, onRegister.contains(name.trim().toLowerCase()) ? "confirmed" : "unconfirmed"));
            }
            out.add(new View(s.id(), s.appointmentId(), s.submittedAt(), true, a.reasonChips(), a.reasonText(), a.hasAllergies(), al, a.medicines(),
                    s.mediaRefs().size(), s.reviewedAt()));
        }
        return out;
    }

    /** One tap by a clinician: the patient-reported allergy becomes a register entry (source patient_reported) with the severity the clinician chose. */
    @Transactional
    public AllergyResponse confirmAllergy(UUID submissionId, int index, String category, String severity, String reaction, UUID staffId, String ip) {
        UUID t = tenant.current();
        IntakeRepository.Submission s = repo.find(t, submissionId).orElseThrow(ApiException::notFound);
        IntakeAnswers a = open(t, s);
        if (index < 0 || index >= a.allergies().size()) {
            throw ApiException.notFound();
        }
        AllergyResponse made = allergies.add(t, s.patientId(), staffId, ip, new AllergyWriteRequest(a.allergies().get(index), category, severity, reaction, "patient_reported"));
        repo.markReviewed(s.id(), staffId, clock.now());
        ActorDirectory.Actor actor = actors.findActor(t, staffId).orElseThrow(ApiException::notFound);
        audit.record(t, "staff", staffId, actor.name(), actor.role(), ip, "intake.allergy_confirmed", "visit_intake_submission", s.id(), null, Map.of("index", index));
        return made;
    }

    private IntakeAnswers open(UUID t, IntakeRepository.Submission s) {
        return json.readValue(cipher.decrypt(s.answersEnc(), FieldCipher.Aad.of(t, "visit_intake_submissions", "answers_enc", s.id())), IntakeAnswers.class);
    }

    private static ApiException invalidLink() {
        return new ApiException(HttpStatus.CONFLICT, "intake-link-invalid", "Form no longer available", "This form can no longer be filled in.",
                Map.of("code", "INTAKE_LINK_INVALID"));
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
