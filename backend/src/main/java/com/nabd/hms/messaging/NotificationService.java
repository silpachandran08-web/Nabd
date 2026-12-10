package com.nabd.hms.messaging;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.OutboxRetryLaterException;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.patient.api.NotificationPreferences;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.nabd.hms.shared.notify.CancelReason;
import com.nabd.hms.shared.notify.ConsentClass;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-004: the notification contract's implementation and its in-process consumer (S4; in S5 the Comms Gateway takes the
 * consumer side and calls {@link #claim} over HTTP). Render params live encrypted in notification_requests; events carry ids.
 * request() and cancelBySubject() run in the caller's transaction.
 */
@Service
public class NotificationService implements NotificationPort {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(NotificationService.class);

    private static final String NOT_FOUND = "No such notification request.";

    static final String COLUMN = "params";
    private static final long MAX_DEFER_SECONDS = 3600;

    private final NotificationRequestRepository repo;
    private final WhatsAppTemplateRepository templates;
    private final WhatsAppMessageService whatsApp;
    private final EventPublisher publisher;
    private final TenantContext tenantContext;
    private final FieldCipher cipher;
    private final ObjectMapper json;
    private final ClinicClock clock;
    private final TenantScope tenantScope;
    private final TransactionTemplate tx;
    private final CommsCutover cutover;
    private final com.nabd.hms.organization.api.QuietHours quietHours;
    private final com.nabd.hms.patient.api.CareRecipients care;
    private final NotificationPreferences preferences;

    NotificationService(NotificationRequestRepository repo, WhatsAppTemplateRepository templates, WhatsAppMessageService whatsApp,
                        EventPublisher publisher, TenantContext tenantContext, FieldCipher cipher, ObjectMapper json, ClinicClock clock,
                        TenantScope tenantScope, PlatformTransactionManager txManager, CommsCutover cutover,
                        com.nabd.hms.organization.api.QuietHours quietHours, com.nabd.hms.patient.api.CareRecipients care,
                        NotificationPreferences preferences) {
        this.preferences = preferences;
        this.quietHours = quietHours;
        this.care = care;
        this.cutover = cutover;
        this.tenantScope = tenantScope;
        this.tx = new TransactionTemplate(txManager);
        this.repo = repo;
        this.templates = templates;
        this.whatsApp = whatsApp;
        this.publisher = publisher;
        this.tenantContext = tenantContext;
        this.cipher = cipher;
        this.json = json;
        this.clock = clock;
    }

    @Override
    @Transactional
    public NotificationOutcome request(NotificationRequest r) {
        NotificationOutcome own = create(r, r.recipientPatientId(), null, r.dedupeKey());
        String category = r.purpose().preferenceCategory();
        if (category != null && r.recipientPatientId() != null) {
            // COM-025 (CGV-05): each chosen, still authorised caregiver gets an own request (own delivery status), one per phone (NB-133)
            for (UUID caregiver : preferences.copiesFor(r.recipientPatientId(), category)) {
                create(r, caregiver, r.recipientPatientId(), r.dedupeKey() + ":cg:" + caregiver);
            }
        }
        return own;
    }

    /** One request row. {@code about} is the patient a caregiver's copy is about (null for the patient's own message). */
    @Transactional(propagation = Propagation.MANDATORY) // only ever called from request(), inside its transaction
    private NotificationOutcome create(NotificationRequest r, UUID recipient, UUID about, String dedupeKey) {
        UUID tenantId = tenantContext.current();
        NotificationPurpose purpose = r.purpose();
        NotificationPreferences.Prefs prefs = recipient == null ? null : preferences.of(recipient);
        String language = language(tenantId, purpose, r.language(), prefs);
        var template = templates.findByName(tenantId, purpose.templateKey(), language)
                .filter(WhatsAppTemplateRepository.Template::queueable)
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "template-not-sendable",
                        "Notification template not available",
                        "No approved template for " + purpose.code() + " in " + language + ".", Map.of("code", "TEMPLATE_NOT_SENDABLE")));
        TemplateRules.checkParams(r.params(), template.paramCount() + purpose.extraParams());

        String category = purpose.preferenceCategory();
        // COM-025: a kind of message the patient switched off is kept as 'blocked' and never sent (a caregiver's copy follows the patient's choice for them)
        boolean wanted = about != null || category == null || prefs == null || prefs.wants(category);
        boolean consented = wanted && (purpose.consentClass() == ConsentClass.NONE
                || repo.hasConsent(tenantId, recipient, purpose.consentClass().consentType()));
        String status = consented ? "requested" : "blocked";
        UUID id = UUID.randomUUID();
        var priority = r.priority() == null ? purpose.defaultPriority() : r.priority();
        Instant notBefore = QuietHoursRule.releaseAt(quietHours.window(tenantId).orElse(null), clock.zone(tenantId), clock.now(), r.notBefore(), priority); // ADM-028
        if (prefs != null && prefs.quietStart() != null) { // COM-025: the recipient's own extra quiet hours, on top of the clinic's
            notBefore = QuietHoursRule.releaseAt(new com.nabd.hms.organization.api.QuietHours.Window(prefs.quietStart(), prefs.quietEnd()),
                    clock.zone(tenantId), clock.now(), notBefore, priority);
        }
        boolean inserted = repo.insert(id, tenantId, purpose.code(), r.subjectType(), r.subjectId(), recipient,
                seal(tenantId, id, r), language, priority.name(), purpose.channelPolicy().name(), notBefore, r.notAfter(),
                dedupeKey, status, about);
        if (!inserted) {
            var existing = repo.byDedupeKey(tenantId, dedupeKey);
            return new NotificationOutcome(existing.id(), existing.status(), true);
        }
        if (consented) {
            var data = new LinkedHashMap<String, Object>();
            data.put("requestId", id);
            data.put("purpose", purpose.code());
            data.put("priority", priority.name());
            data.put("channelPolicy", purpose.channelPolicy().name());
            if (notBefore != null) data.put("notBefore", notBefore);
            if (r.notAfter() != null) data.put("notAfter", r.notAfter());
            publisher.publish(tenantId, DomainEventType.NOTIFICATION_REQUESTED, id, data);
        }
        return new NotificationOutcome(id, status, false);
    }

    /** COM-025: the caller's language, else the recipient's choice; a choice with no approved template yet falls back to English (logged). */
    @Transactional(propagation = Propagation.MANDATORY)
    private String language(UUID tenantId, NotificationPurpose purpose, String requested, NotificationPreferences.Prefs prefs) {
        if (requested != null) {
            return requested;
        }
        String chosen = prefs == null || prefs.language() == null ? "en" : prefs.language();
        if (!"en".equals(chosen) && templates.findByName(tenantId, purpose.templateKey(), chosen).filter(WhatsAppTemplateRepository.Template::queueable).isEmpty()) {
            log.info("template language fallback: {} has no approved '{}' version in this clinic, English is used", purpose.code(), chosen); // log-phi-ok: purpose enum code
            return "en";
        }
        return chosen;
    }

    @Override
    @Transactional
    public boolean sendable(NotificationPurpose purpose, String language) {
        return templates.findByName(tenantContext.current(), purpose.templateKey(), language == null ? "en" : language)
                .filter(WhatsAppTemplateRepository.Template::queueable).isPresent();
    }

    @Override
    @Transactional
    public java.util.Optional<UUID> requestOfMessage(UUID messageId) {
        return repo.byMessage(tenantContext.current(), messageId);
    }

    @Override
    @Transactional
    public boolean requested(String dedupeKeyPrefix) {
        return repo.existsByDedupePrefix(tenantContext.current(), dedupeKeyPrefix);
    }

    @Override
    @Transactional
    public String sendState(String subjectType, UUID subjectId) {
        // shortcut: a Comms Gateway tenant (COM-008) leaves the request 'requested', so it reads pending; map its status events here when that cutover goes live
        return repo.sendState(tenantContext.current(), subjectType, subjectId).orElse("failed");
    }

    @Override
    @Transactional
    public int cancelBySubject(String subjectType, UUID subjectId, CancelReason reason) {
        UUID tenantId = tenantContext.current();
        List<UUID> ids = repo.cancelBySubject(tenantId, subjectType, subjectId);
        ids.forEach(id -> cancelled(tenantId, id, reason));
        return ids.size();
    }

    /** Claim check for the Comms side: render params and recipient of a pending request. 410 SUBJECT_GONE once cancelled. */
    public NotificationClaim claim(UUID id) {
        UUID tenantId = tx.execute(s -> repo.tenantOf(id)).orElseThrow(() -> ApiException.notFound(NOT_FOUND)); // the caller knows only the id
        NotificationClaim c = tenantScope.run(tenantId, () -> {
            var row = repo.find(tenantId, id).orElseThrow(() -> ApiException.notFound(NOT_FOUND));
            var purpose = NotificationPurpose.ofCode(row.purpose());
            boolean consentWithdrawn = purpose.consentClass() != ConsentClass.NONE && row.recipientPatientId() != null
                && !repo.hasConsent(tenantId, row.recipientPatientId(), purpose.consentClass().consentType());
            if (consentWithdrawn || !careAllowed(row)) { // consent withdrawn, or IDC-014: the caregiver lost the scope, since the request
                if (repo.move(tenantId, id, "cancelled")) {
                    cancelled(tenantId, id, CancelReason.CONSENT_WITHDRAWN);
                }
                return null;
            }
            return render(row, () -> repo.patientPhone(tenantId, row.recipientPatientId()));
        });
        if (c == null) {
            throw gone();
        }
        return c;
    }

    /** The in-process consumer: hands one pending request to the WhatsApp sender. Idempotent on the row's status. */
    @Transactional
    public void deliver(UUID id) {
        UUID tenantId = tenantContext.current();
        var row = repo.find(tenantId, id).orElse(null);
        if (row == null || !"requested".equals(row.status())) {
            return; // redelivery, or cancelled/blocked meanwhile
        }
        if (cutover.remote(tenantId)) {
            return; // COM-008: the Comms Gateway owns this tenant's sends; the row stays 'requested' for its claim
        }
        Instant now = clock.now();
        if (row.notAfter() != null && now.isAfter(row.notAfter())) {
            repo.move(tenantId, id, "cancelled"); // window closed: sending late is worse than not sending
            return;
        }
        if (row.notBefore() != null && now.isBefore(row.notBefore())) {
            throw new OutboxRetryLaterException("notification " + id + " is not due yet",
                    Math.min(MAX_DEFER_SECONDS, Math.max(1, Duration.between(now, row.notBefore()).toSeconds())));
        }
        var purpose = NotificationPurpose.ofCode(row.purpose());
        if (purpose.extraParams() > 0) { // COM-047: a Flow button needs the Comms Gateway; the in-process sender cannot carry it, so it never sends this
            repo.move(tenantId, id, "cancelled");
            return;
        }
        if (purpose.consentClass() != ConsentClass.NONE && row.recipientPatientId() != null
                && !repo.hasConsent(tenantId, row.recipientPatientId(), purpose.consentClass().consentType())) {
            repo.move(tenantId, id, "cancelled"); // withdrawn between request and send
            cancelled(tenantId, id, CancelReason.CONSENT_WITHDRAWN);
            return;
        }
        if (!careAllowed(row)) { // IDC-014: recipients are resolved again at send time
            repo.move(tenantId, id, "cancelled");
            cancelled(tenantId, id, CancelReason.CONSENT_WITHDRAWN);
            return;
        }
        NotificationClaim c = render(row, () -> repo.patientPhone(tenantId, row.recipientPatientId()));
        UUID messageId = whatsApp.queueTemplate(c.recipient().patientId(), c.recipient().phoneE164(), c.templateKey(), c.language(), c.params(), row.notAfter());
        repo.move(tenantId, id, "dispatched");
        repo.setMessage(tenantId, id, messageId); // COM-044: status events of the message map back to this request
    }

    @Transactional(propagation = Propagation.MANDATORY) // only called inside claim()'s TenantScope or deliver()'s transaction
    private NotificationClaim render(NotificationRequestRepository.Row row, java.util.function.Supplier<java.util.Optional<String>> patientPhone) {
        if ("cancelled".equals(row.status()) || "blocked".equals(row.status()) || row.paramsEnc() == null) {
            throw gone();
        }
        JsonNode body = json.readTree(cipher.decrypt(row.paramsEnc(), aad(row.tenantId(), row.id())));
        List<String> params = new java.util.ArrayList<>();
        body.path("p").forEach(n -> params.add(n.asString()));
        String phone = body.hasNonNull("to") ? body.path("to").asString()
                : patientPhone.get().orElseThrow(() -> ApiException.notFound(NOT_FOUND));
        var purpose = NotificationPurpose.ofCode(row.purpose());
        boolean remote = "requested".equals(row.status()) && cutover.remote(row.tenantId());
        if (remote && purpose.carriesAppointmentButtons() && "appointment".equals(row.subjectType()) && row.subjectId() != null) {
            params.add(row.subjectId().toString().replace("-", "")); // COM-043: the Comms Gateway signs the Confirm/Reschedule/Cancel buttons for this appointment; it takes this last value out of the body
        }
        return new NotificationClaim(row.id(), row.tenantId(), purpose.code(), purpose.templateKey(), row.language(), params,
                new NotificationClaim.Recipient(phone, row.recipientPatientId()), purpose.consentClass().name().toLowerCase(),
                row.notBefore(), row.notAfter(), remote,
                repo.subjectIsMinor(row.tenantId(), row.aboutPatientId() != null ? row.aboutPatientId() : row.recipientPatientId(), java.time.LocalDate.ofInstant(clock.now(), clock.zone(row.tenantId()))));
    }

    private void cancelled(UUID tenantId, UUID id, CancelReason reason) {
        publisher.publish(tenantId, DomainEventType.NOTIFICATION_CANCELLED, id, Map.of("requestId", id, "reason", reason.wire()));
    }

    private byte[] seal(UUID tenantId, UUID id, NotificationRequest r) {
        var body = new LinkedHashMap<String, Object>();
        body.put("p", r.params());
        if (r.recipientPhone() != null) body.put("to", r.recipientPhone());
        return cipher.encrypt(json.writeValueAsBytes(body), aad(tenantId, id));
    }

    private static FieldCipher.Aad aad(UUID tenantId, UUID id) {
        return FieldCipher.Aad.of(tenantId, "notification_requests", COLUMN, id);
    }

    private static ApiException gone() {
        return new ApiException(HttpStatus.GONE, "subject-gone", "Notification no longer applies",
                "The request was cancelled, blocked or its render data has been purged.", Map.of("code", "SUBJECT_GONE"));
    }

    /** IDC-014: subject_type care_&lt;class&gt; marks a delivery about patient subject_id (CareFanoutService); its recipient must still
     * be on that patient's list for the class; a COM-025 caregiver copy (about_patient_id) must still be chosen and authorised. Every other request passes. */
    private boolean careAllowed(NotificationRequestRepository.Row row) {
        if (row.aboutPatientId() != null && row.recipientPatientId() != null) { // COM-025: still chosen and still authorised, read now
            String category = NotificationPurpose.ofCode(row.purpose()).preferenceCategory();
            return category != null && preferences.copiesFor(row.aboutPatientId(), category).contains(row.recipientPatientId());
        }
        if (row.subjectType() == null || !row.subjectType().startsWith("care_") || row.subjectId() == null || row.recipientPatientId() == null) {
            return true;
        }
        return care.allows(row.subjectId(), row.recipientPatientId(),
                com.nabd.hms.patient.api.CareRecipients.MessageClass.ofWire(row.subjectType().substring("care_".length())));
    }

}
