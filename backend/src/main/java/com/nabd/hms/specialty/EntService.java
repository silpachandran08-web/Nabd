package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.nursing.api.ProcedureOrders;
import com.nabd.hms.shared.FileStore;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CLN-054 (ENT-01/02/03): the visit's audiogram grid, visit media (endoscopy and other images/video) and the ENT home's pending
 * consents. The audiogram is validated cell by cell (422 THRESHOLD_RANGE for dB HL outside -10..120). Media come from the PLT-029
 * pipeline and attach only when the scan says available. The transcode of video and its poster frame is a worker that does not
 * exist yet (poster_object_key stays null; see the story report). Procedure templates are the CLN-048 catalogue (profile ENT) and
 * the CLN-014 consent gate on completion, unchanged.
 */
@Service
public class EntService {

    static final long MAX_VIDEO_BYTES = 50L * 1024 * 1024;
    static final Set<Integer> FREQUENCIES = Set.of(250, 500, 1000, 2000, 3000, 4000, 6000, 8000);
    static final Set<String> KINDS = Set.of("endoscopy_image", "endoscopy_video", "xray", "ultrasound", "other");

    @Schema(name = "EntThreshold")
    public record Threshold(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"left", "right"}) String ear,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"air", "bone"}) String conduction,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "250, 500, 1000, 2000, 3000, 4000, 6000 or 8000") int hz,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "dB HL, -10 to 120") @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = WholeNumber.class) Integer db,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Masking was used for this cell") boolean masked) {
    }

    /** A threshold is a whole dB step: 10.5 is refused, not truncated to 10. */
    static class WholeNumber extends com.fasterxml.jackson.databind.JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(com.fasterxml.jackson.core.JsonParser p, com.fasterxml.jackson.databind.DeserializationContext c) throws java.io.IOException {
            if (!p.currentToken().isNumeric() || p.getNumberType() != com.fasterxml.jackson.core.JsonParser.NumberType.INT
                    && p.getNumberType() != com.fasterxml.jackson.core.JsonParser.NumberType.LONG) {
                return (Integer) c.handleUnexpectedToken(Integer.class, p);
            }
            return p.getIntValue();
        }
    }

    @Schema(name = "EntAudiogram")
    public record Audiogram(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Threshold> thresholds,
                            @Schema(nullable = true, description = "Null when none is saved for the visit") Instant recordedAt) {
    }

    @Schema(name = "SpecialtyVisitMedia")
    public record MediaItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String kind,
                            @Schema(nullable = true) String note,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Signed URL, at most five minutes") String url,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant expiresAt,
                            @Schema(nullable = true) Instant reviewedAt,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant createdAt) {
    }

    @Schema(name = "SpecialtyVisitMediaList")
    public record MediaList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<MediaItem> items) {
    }

    @Schema(name = "EntPendingConsent")
    public record PendingItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID queueEntryId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID patientId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String chargeName,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant orderedAt) {
    }

    @Schema(name = "EntPendingConsentList")
    public record PendingList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PendingItem> items) {
    }

    private static final TypeReference<List<Threshold>> GRID = new TypeReference<>() { };

    private final EntRepository repo;
    private final SpecialtyFieldsRepository visits;
    private final ProcedureRepository procedures;
    private final SpecialtyService specialties;
    private final ClinicalReadScope scopes;
    private final ProcedureOrders orders;
    private final FileStore files;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicClock clock;
    private final ObjectMapper json;

    EntService(EntRepository repo, SpecialtyFieldsRepository visits, ProcedureRepository procedures, SpecialtyService specialties,
               ClinicalReadScope scopes, ProcedureOrders orders, FileStore files, AuditService audit, ActorDirectory actors, ClinicClock clock,
               ObjectMapper json) {
        this.repo = repo;
        this.visits = visits;
        this.procedures = procedures;
        this.specialties = specialties;
        this.scopes = scopes;
        this.orders = orders;
        this.files = files;
        this.audit = audit;
        this.actors = actors;
        this.clock = clock;
        this.json = json;
    }

    @Transactional
    void saveAudiogram(Jwt jwt, UUID queueEntryId, List<Threshold> thresholds, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        UUID tenantId = scope.tenantId();
        List<Threshold> grid = validate(thresholds);
        var visit = visits.visit(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        String after = json.writeValueAsString(grid);
        var before = repo.audiogramForUpdate(tenantId, queueEntryId);
        if (before.isPresent() && json.readTree(before.get().thresholdsJson()).equals(json.readTree(after))) return; // replay: nothing to record
        UUID id = repo.upsertAudiogram(tenantId, visit.patientId(), queueEntryId, after, scope.staffId());
        record(scope, ip, before.isPresent() ? "ent_audiogram.updated" : "ent_audiogram.recorded", "audiograms", id,
                Map.of("queueEntryId", queueEntryId.toString(), "cells", grid.size())); // counts only: the grid is the clinical record, not the audit log
    }

    @Transactional(readOnly = true)
    Audiogram audiogram(Jwt jwt, UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        return repo.audiogram(scope.tenantId(), queueEntryId)
                .map(a -> new Audiogram(json.readValue(a.thresholdsJson(), GRID), a.recordedAt())).orElse(new Audiogram(List.of(), null));
    }

    private static List<Threshold> validate(List<Threshold> in) {
        List<Threshold> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < in.size(); i++) {
            Threshold t = in.get(i);
            String at = "/thresholds/" + i;
            if (t.db() == null) throw unprocessable("SCHEMA_VALIDATION", at + "/db", "is required");
            if (t.db() < -10 || t.db() > 120) {
                throw unprocessable("THRESHOLD_RANGE", at + "/db", "must be between -10 and 120 dB HL");
            }
            if (!FREQUENCIES.contains(t.hz())) throw unprocessable("SCHEMA_VALIDATION", at + "/hz", "is not a standard audiogram frequency");
            if (!"left".equals(t.ear()) && !"right".equals(t.ear())) throw unprocessable("SCHEMA_VALIDATION", at + "/ear", "must be left or right");
            if (!"air".equals(t.conduction()) && !"bone".equals(t.conduction())) {
                throw unprocessable("SCHEMA_VALIDATION", at + "/conduction", "must be air or bone");
            }
            if (!seen.add(t.ear() + "|" + t.conduction() + "|" + t.hz())) throw unprocessable("SCHEMA_VALIDATION", at, "repeats an earlier ear, conduction and frequency");
            out.add(t);
        }
        out.sort(Comparator.comparing(Threshold::ear).thenComparing(Threshold::conduction).thenComparingInt(Threshold::hz));
        return out;
    }

    private static ApiException unprocessable(String code, String path, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code.toLowerCase().replace('_', '-'), code, path + " " + message,
                Map.of("code", code, "errors", List.of(Map.of("path", path, "message", message))));
    }

    /** Idempotent per upload: the same upload on the same visit returns the same media id. */
    @Transactional
    UUID attachMedia(Jwt jwt, UUID queueEntryId, UUID uploadId, String kind, String note, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        UUID tenantId = scope.tenantId();
        requireMediaAuthority(jwt, kind);
        var visit = visits.visit(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        var existing = repo.mediaByUpload(tenantId, uploadId);
        if (existing.isPresent()) {
            if (existing.get().queueEntryId().equals(queueEntryId)) return existing.get().id();
            throw notClean();
        }
        FileStore.FileInfo f = files.info(uploadId).orElseThrow(ApiException::notFound);
        String type = f.contentType() == null ? "" : f.contentType();
        boolean video = type.startsWith("video/");
        if (!"available".equals(f.status()) || !(video || type.startsWith("image/"))) throw notClean(); // pending scan, blocked or not media
        if (video && f.sizeBytes() > MAX_VIDEO_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "too-large", "TOO_LARGE", "A video can be at most 50 MB.", Map.of("code", "TOO_LARGE"));
        }
        if ("endoscopy_video".equals(kind) != video && kind.startsWith("endoscopy_")) {
            throw unprocessable("SCHEMA_VALIDATION", "/kind", "does not match the uploaded file's type");
        }
        if (!files.bind(uploadId, visit.patientId(), queueEntryId)) throw notClean(); // another patient's file
        UUID id;
        try {
            id = repo.insertMedia(tenantId, visit.patientId(), queueEntryId, uploadId, kind, note == null || note.isBlank() ? null : note.strip(),
                    scope.staffId(), clock.now());
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "media-already-attached", "MEDIA_ALREADY_ATTACHED", "This upload was attached at the same moment. Reload the visit.",
                    Map.of("code", "MEDIA_ALREADY_ATTACHED"));
        }
        record(scope, ip, "visit_media.attached", "visit_media", id, Map.of("queueEntryId", queueEntryId.toString(), "kind", kind, "uploadId", uploadId.toString()));
        return id;
    }

    @Transactional(readOnly = true)
    MediaList media(Jwt jwt, UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        List<MediaItem> items = new ArrayList<>();
        for (var r : repo.media(scope.tenantId(), queueEntryId)) {
            FileStore.SignedUrl u;
            try {
                u = files.downloadUrl(r.uploadId());
            } catch (ApiException e) {
                continue; // the file is no longer available: the row stays, it has nothing to show
            }
            items.add(new MediaItem(r.id(), r.kind(), r.note(), u.url(), u.expiresAt(), r.reviewedAt(), r.createdAt()));
        }
        return new MediaList(items);
    }

    /** ENT home widget: today's open ENT procedure orders without a valid signed consent, limited to visits the caller may read. */
    @Transactional(readOnly = true)
    PendingList pendingConsents(Jwt jwt) {
        ReadScope scope = scopes.resolve(jwt);
        UUID tenantId = scope.tenantId();
        List<String> codes = procedures.items(tenantId, "ENT").stream().map(ProcedureRepository.Item::chargeCode).toList();
        Instant since = clock.dayStart(tenantId, clock.today(tenantId));
        var rows = scopes.permitted(scope, orders.pendingConsents(tenantId, codes, since), ProcedureOrders.PendingConsent::patientId);
        return new PendingList(rows.stream().map(p -> new PendingItem(p.orderId(), p.queueEntryId(), p.patientId(), p.chargeName(), p.orderedAt())).toList());
    }

    /** Endoscopy media is ENT work; every other kind needs edit on any specialty module of the caller. The plan must still include it. */
    private void requireMediaAuthority(Jwt jwt, String kind) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        List<String> modules = permissions == null ? List.of() : permissions.stream().filter(p -> p.startsWith("specialty_") && p.endsWith(":edit"))
                .map(p -> p.substring(0, p.length() - ":edit".length())).filter(specialties::isProfileModule).toList();
        if (kind.startsWith("endoscopy_") ? !modules.contains("specialty_ent") : modules.isEmpty()) throw new AccessDeniedException("Requires specialty edit authority");
        List<String> allowed = kind.startsWith("endoscopy_") ? List.of("specialty_ent") : modules;
        if (allowed.stream().noneMatch(specialties::entitled)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "entitlement-expired", "ENTITLEMENT_EXPIRED",
                    "Your clinic's plan no longer includes this specialty. Existing records stay readable; ask the owner to upgrade to add new ones.",
                    Map.of("code", "ENTITLEMENT_EXPIRED"));
        }
    }

    private static ApiException notClean() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "upload-not-clean", "UPLOAD_NOT_CLEAN",
                "This upload is not available yet, was blocked by the scan, is not an image or video, or belongs to another visit.", Map.of("code", "UPLOAD_NOT_CLEAN"));
    }

    private void record(ReadScope scope, String ip, String action, String entity, UUID id, Map<String, Object> after) {
        ActorDirectory.Actor actor = actors.findActor(scope.tenantId(), scope.staffId()).orElseThrow(ApiException::notFound);
        audit.record(scope.tenantId(), "staff", scope.staffId(), actor.name(), actor.role(), ip, action, entity, id, null, after);
    }
}
