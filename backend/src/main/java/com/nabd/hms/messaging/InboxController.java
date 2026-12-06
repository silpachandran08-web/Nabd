package com.nabd.hms.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.CurrentTenant;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.Idempotent;
import com.nabd.hms.shared.phiread.PhiRead;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-030/031/032: staff-web's WhatsApp inbox. Core keeps staff auth, tenant, permission (inbox:view reads, inbox:edit acts), the PHI read log and
 * the audit_log row; the threads themselves live in the Comms Gateway, reached through {@link CommsInboxClient}. Every acting call is audited with
 * the staff id and thread id (and the SHA-256 of the text, never the text). Live updates: SSE topic `inbox` (GET /v1/events).
 */
@RestController
@RequestMapping("/v1/inbox")
public class InboxController {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Window(String state, Instant closesAt) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ThreadItem(UUID id, UUID patientRef, List<UUID> familyPatientRefs, String displayName, String lastMessagePreview, Integer unread,
                             Long waitingMinutes, Window window, String mode, UUID assignedTo, Boolean optedOut, Boolean clinical,
                             Boolean clinicalSuggested) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ThreadPage(List<ThreadItem> items, String nextCursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MessageItem(UUID id, String direction, String author, String text, String templateName, UUID mediaRef, String status, Instant at,
                              UUID authorStaffRef, String channel, String mediaStatus, String mediaMime) {} // COM-033: pending | ready | unavailable

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MessagePage(List<MessageItem> items, String nextCursor, UUID patientRef, List<UUID> familyPatientRefs) {}

    public record Assignee(UUID id, String name) {}

    private static final ParameterizedTypeReference<Object> ANY = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<ThreadPage> THREADS = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<MessagePage> MESSAGES = new ParameterizedTypeReference<>() {};

    @JsonIgnoreProperties(ignoreUnknown = true)
    record MediaInfo(UUID mediaRef, String status, String mime, UUID patientRef, Instant receivedAt, UUID attachedEncounterId, UUID attachedDocumentId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Attached(UUID mediaRef, UUID encounterId, UUID documentId) {}

    public record InboxMedia(UUID patientRef, String contentType, Instant receivedAt, String data) {}

    public record AttachToVisitRequest(UUID encounterId) {}

    public record AttachToVisitResponse(UUID documentId) {}

    private static final ParameterizedTypeReference<MediaInfo> MEDIA_INFO = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<Attached> ATTACHED = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<byte[]> BYTES = new ParameterizedTypeReference<>() {};

    private final CommsInboxClient comms;
    private final com.nabd.hms.clinical.PatientMediaAttacher mediaAttacher;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final com.nabd.hms.common.TenantScope tenantScope;

    InboxController(CommsInboxClient comms, com.nabd.hms.clinical.PatientMediaAttacher mediaAttacher, ActorDirectory actors, AuditService audit, com.nabd.hms.common.TenantScope tenantScope) {
        this.tenantScope = tenantScope;
        this.mediaAttacher = mediaAttacher;
        this.comms = comms;
        this.actors = actors;
        this.audit = audit;
    }

    @PhiRead(value = "inbox_thread_list", key = "patientRef")
    @GetMapping("/threads")
    @PreAuthorize("hasAuthority('inbox:view')")
    public ThreadPage threads(@CurrentTenant UUID tenant, @RequestParam(defaultValue = "all") String filter, @RequestParam(required = false) String cursor,
                              @RequestParam(defaultValue = "50") int limit) {
        return comms.call(HttpMethod.GET, "/threads?filter={f}&limit={l}" + (cursor == null ? "" : "&cursor={c}"), tenant, null, null, null, THREADS,
                cursor == null ? new Object[]{filter, limit} : new Object[]{filter, limit, cursor});
    }

    @PhiRead(value = "inbox_thread", key = "patientRef")
    @GetMapping("/threads/{id}/messages")
    @PreAuthorize("hasAuthority('inbox:view')")
    public MessagePage messages(@CurrentTenant UUID tenant, @PathVariable UUID id, @RequestParam(required = false) String cursor,
                                @RequestParam(defaultValue = "50") int limit) {
        return comms.call(HttpMethod.GET, "/threads/" + id + "/messages?limit={l}" + (cursor == null ? "" : "&cursor={c}"), tenant, null, null, null, MESSAGES,
                cursor == null ? new Object[]{limit} : new Object[]{limit, cursor});
    }

    /** Marks the thread read up to a message (body {upToMessageId}). Reading is not an edit, so inbox:view is enough. */
    @PostMapping("/threads/{id}/read")
    @PreAuthorize("hasAuthority('inbox:view')")
    public ResponseEntity<Void> read(@CurrentTenant UUID tenant, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        comms.call(HttpMethod.POST, "/threads/" + id + "/read", tenant, null, null, only(body, "upToMessageId"), ANY);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/threads/{id}/notes")
    @PreAuthorize("hasAuthority('inbox:view')")
    public Object notes(@CurrentTenant UUID tenant, @PathVariable UUID id) {
        return comms.call(HttpMethod.GET, "/threads/" + id + "/notes", tenant, null, null, null, ANY);
    }

    @GetMapping("/canned-replies")
    @PreAuthorize("hasAuthority('inbox:view')")
    public Object canned(@CurrentTenant UUID tenant, @RequestParam(required = false) String language) {
        return comms.call(HttpMethod.GET, "/canned-replies" + (language == null ? "" : "?language={g}"), tenant, null, null, null, ANY,
                language == null ? new Object[0] : new Object[]{language});
    }

    /** Staff a thread can be assigned to: active staff who hold inbox:edit. */
    @GetMapping("/assignees")
    @PreAuthorize("hasAuthority('inbox:view')")
    public List<Assignee> assignees(@CurrentTenant UUID tenant) {
        return tenantScope.run(tenant, () -> actors.listActiveWithEdit(tenant, "inbox")).stream().map(a -> new Assignee(a.id(), a.name())).toList();
    }

    @GetMapping("/templates")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public Object templates(@CurrentTenant UUID tenant, @RequestParam(required = false) String language) {
        return comms.call(HttpMethod.GET, "/templates" + (language == null ? "" : "?language={g}"), tenant, null, null, null, ANY,
                language == null ? new Object[0] : new Object[]{language});
    }

    @Idempotent
    @PostMapping("/threads/{id}/replies")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<Object> reply(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String key, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        Object out = comms.call(HttpMethod.POST, "/threads/" + id + "/replies", tenant, staff, key, only(body, "text", "overrideClinical"), ANY);
        audited(tenant, staff, http, "inbox.reply", id, Map.of("textSha256", sha256(body.get("text")), "overrideClinical", Boolean.TRUE.equals(body.get("overrideClinical"))));
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    @Idempotent
    @PostMapping("/threads/{id}/template-sends")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<Object> templateSend(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id,
                                               @RequestHeader(value = "Idempotency-Key", required = false) String key, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        Object out = comms.call(HttpMethod.POST, "/threads/" + id + "/template-sends", tenant, staff, key, only(body, "templateId", "params"), ANY);
        audited(tenant, staff, http, "inbox.template_send", id, Map.of("templateId", String.valueOf(body.get("templateId"))));
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    @PostMapping("/threads/{id}/assign")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public Object assign(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        UUID assignee = body.get("staffId") instanceof String sid ? parse(sid) : null;
        if (assignee == null || tenantScope.run(tenant, () -> actors.listActiveWithEdit(tenant, "inbox")).stream().noneMatch(a -> a.id().equals(assignee))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "assignee-not-eligible", "ASSIGNEE_NOT_ELIGIBLE", "Assignee must be an active staff member who can act in the inbox");
        }
        Object out = comms.call(HttpMethod.POST, "/threads/" + id + "/assign", tenant, staff, null, only(body, "staffId"), ANY);
        audited(tenant, staff, http, "inbox.assign", id, Map.of("assignee", String.valueOf(body.get("staffId"))));
        return out;
    }

    @PostMapping("/threads/{id}/mode")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public Object mode(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        Object out = comms.call(HttpMethod.POST, "/threads/" + id + "/mode", tenant, staff, null, only(body, "mode"), ANY);
        audited(tenant, staff, http, "inbox.mode", id, Map.of("mode", String.valueOf(body.get("mode"))));
        return out;
    }

    @PostMapping("/threads/{id}/clinical")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public Object clinical(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        Object out = comms.call(HttpMethod.POST, "/threads/" + id + "/clinical", tenant, staff, null, only(body, "clinical"), ANY);
        audited(tenant, staff, http, "inbox.clinical_tag", id, Map.of("clinical", Boolean.TRUE.equals(body.get("clinical"))));
        return out;
    }

    @PostMapping("/threads/{id}/notes")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<Object> addNote(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        Object out = comms.call(HttpMethod.POST, "/threads/" + id + "/notes", tenant, staff, null, only(body, "outcome", "note"), ANY);
        audited(tenant, staff, http, "inbox.note", id, Map.of("outcome", String.valueOf(body.get("outcome")), "noteSha256", sha256(body.get("note"))));
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /** Links the thread to one of the patients its phone matches (reception picks when a phone is shared by a family). */
    @PutMapping("/threads/{id}/patient")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<Void> pickPatient(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        comms.call(HttpMethod.PUT, "/threads/" + id + "/patient", tenant, null, null, only(body, "patientRef"), ANY);
        audited(tenant, staff, http, "inbox.patient_linked", id, Map.of("patientRef", String.valueOf(body.get("patientRef"))));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/canned-replies")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<Object> createCanned(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @jakarta.validation.Valid @RequestBody Map<String, Object> body) {
        Object out = comms.call(HttpMethod.POST, "/canned-replies", tenant, staff, null, only(body, "title", "body", "language"), ANY);
        audited(tenant, staff, http, "inbox.canned_reply_created", null, Map.of("language", String.valueOf(body.get("language"))));
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /** 'Send as SMS' on a WhatsApp message that was not delivered (India); 404 when the clinic has no SMS channel. */
    @Idempotent
    @PostMapping("/messages/{id}/sms")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<Object> sendAsSms(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http, @PathVariable UUID id) {
        Object out = comms.call(HttpMethod.POST, "/messages/" + id + "/sms", tenant, staff, null, null, ANY);
        audited(tenant, staff, http, "inbox.sms_fallback", id, Map.of());
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /** Only the named fields go to Comms: whatever else a client sends is dropped. */
    private static Map<String, Object> only(Map<String, Object> body, String... fields) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String f : fields) if (body.containsKey(f)) out.put(f, body.get(f));
        return out;
    }

    /**
     * COM-033: the voice note or photo the patient sent, for the inbox player (data is base64, at most 16 MB). Same permission and PHI read rule
     * as the thread; A file that is pending, failed or scanned out is 409 inbox-media-unavailable ("Media unavailable").
     * shortcut: bytes travel through Core; hand the browser a <= 5 min signed URL once Comms stores in a bucket.
     */
    @PhiRead(value = "inbox_media", key = "patientRef")
    @GetMapping("/messages/{messageId}/media")
    @PreAuthorize("hasAuthority('inbox:view')")
    public InboxMedia media(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, @PathVariable UUID messageId) {
        MediaInfo info = comms.call(HttpMethod.GET, "/messages/" + messageId + "/media", tenant, staff, null, null, MEDIA_INFO);
        byte[] bytes = comms.call(HttpMethod.GET, "/media/" + info.mediaRef() + "/content", tenant, staff, null, null, BYTES);
        return new InboxMedia(info.patientRef(), info.mime(), info.receivedAt(), java.util.Base64.getEncoder().encodeToString(bytes));
    }

    /**
     * COM-033: one click from the inbox files the patient's media on a visit so the consult lists it (kind patient_media, with the time it was
     * received). Only for a visit of the patient the thread is linked to; a second click on the same visit returns the first documentId.
     * Needs inbox:edit (act on the thread); a separate clinical:attach permission is a product decision (DECISIONS_PENDING).
     */
    @PostMapping("/messages/{messageId}/attach-to-visit")
    @PreAuthorize("hasAuthority('inbox:edit')")
    public ResponseEntity<AttachToVisitResponse> attachToVisit(@CurrentTenant UUID tenant, @CurrentStaff UUID staff, HttpServletRequest http,
                                                               @PathVariable UUID messageId, @jakarta.validation.Valid @RequestBody AttachToVisitRequest body) {
        if (body == null || body.encounterId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "inbox-encounter-required", "Visit required", "Choose the visit to attach to.");
        }
        MediaInfo info = comms.call(HttpMethod.GET, "/messages/" + messageId + "/media", tenant, staff, null, null, MEDIA_INFO);
        if (!"ready".equals(info.status()) && !"clean".equals(info.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "inbox-media-unavailable", "Media unavailable", "The file is not available.");
        }
        if (info.attachedEncounterId() != null) {
            if (!info.attachedEncounterId().equals(body.encounterId()) || info.attachedDocumentId() == null) {
                throw new ApiException(HttpStatus.CONFLICT, "inbox-already-attached", "Already attached", "This file is already attached to another visit.");
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(new AttachToVisitResponse(info.attachedDocumentId()));
        }
        UUID visitPatient = tenantScope.run(tenant, () -> mediaAttacher.visitPatient(body.encounterId())).orElseThrow(ApiException::notFound);
        if (info.patientRef() == null || !info.patientRef().equals(visitPatient)) {
            throw new ApiException(HttpStatus.CONFLICT, "inbox-patient-mismatch", "Wrong patient", "The conversation is not linked to this visit's patient.");
        }
        byte[] content = comms.call(HttpMethod.GET, "/media/" + info.mediaRef() + "/content", tenant, staff, null, null, BYTES);
        UUID doc = tenantScope.run(tenant, () -> mediaAttacher.attach(body.encounterId(), info.mime(), content, info.receivedAt(), staff, RequestMeta.clientIp(http)));
        Attached won = comms.call(HttpMethod.POST, "/messages/" + messageId + "/media/attached", tenant, staff, null,
                Map.of("encounterId", body.encounterId(), "documentId", doc), ATTACHED);
        audited(tenant, staff, http, "inbox.media.attach", messageId, Map.of("encounterId", body.encounterId().toString(), "documentId", won.documentId().toString()));
        return ResponseEntity.status(HttpStatus.CREATED).body(new AttachToVisitResponse(won.documentId()));
    }

    private void audited(UUID tenant, UUID staff, HttpServletRequest http, String action, UUID entity, Map<String, Object> after) {
        String[] a = tenantScope.run(tenant, () -> actors.findActor(tenant, staff)).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenant, "staff", staff, a[0], a[1], RequestMeta.clientIp(http), action, "inbox_thread", entity, null, after);
    }

    private static UUID parse(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String sha256(Object text) {
        if (text == null) return "";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(String.valueOf(text).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
