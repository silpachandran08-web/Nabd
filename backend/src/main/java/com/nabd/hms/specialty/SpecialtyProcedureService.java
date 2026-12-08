package com.nabd.hms.specialty;

import com.nabd.hms.billing.api.PackageInvoicing;
import com.nabd.hms.billing.api.PackageRedemption;
import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.nursing.api.ProcedureOrders;
import com.nabd.hms.packages.api.SpecialtyPackages;
import com.nabd.hms.patient.api.PatientRefs;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-048: the clinic's procedure catalogue and per-session records. A session completes the visit's open procedure order for the
 * catalogue item's charge code, which is where the CLN-014 consent rule lives (409 CONSENT_REQUIRED), then redeems a package item
 * if one is named, stores the validated settings and sets the next due date. A laser fluence above the clinic's own ceiling for the
 * patient's Fitzpatrick type is a 422 FLUENCE_ABOVE_THRESHOLD until the request carries a reason (kept and audited). The post-care
 * WhatsApp notice is NOT sent here: the event carries ids only and no secure-link delivery exists yet (decision 175).
 */
@Service
public class SpecialtyProcedureService {

    @Schema(name = "SpecialtySessionField")
    public record SessionField(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String label,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"string", "number", "integer"}) String type,
                               @Schema(nullable = true) String unit,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean required) {
    }

    @Schema(name = "SpecialtyProcedure")
    public record ProcedureItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String profileCode,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String chargeCode,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"peel", "laser", "other"}) String kind,
                                @Schema(nullable = true, description = "The clinic's CLN-014 consent form matched to the charge code; null = none yet") UUID consentTemplateId,
                                @Schema(nullable = true) String preCare,
                                @Schema(nullable = true) String postCare,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String sessionFieldSetId,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<SessionField> sessionFields,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Fitzpatrick type -> highest fluence (J/cm2), the clinic's own") Map<String, Double> fluenceLimits) {
    }

    @Schema(name = "SpecialtyProcedureList")
    public record ProcedureList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ProcedureItem> items) {
    }

    @Schema(name = "SpecialtySessionItem")
    public record SessionItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID procedureId,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String procedureName,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> settings,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int reactionGrade,
                              @Schema(nullable = true) String fitzpatrick,
                              @Schema(nullable = true, description = "Why a fluence above the clinic's ceiling was saved") String warningReason,
                              @Schema(nullable = true) LocalDate nextDueOn,
                              @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant performedAt) {
    }

    @Schema(name = "SpecialtySessionList")
    public record SessionList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<SessionItem> items) {
    }

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    private static final TypeReference<Map<String, Double>> LIMITS = new TypeReference<>() { };
    private static final List<String> TYPES = List.of("I", "II", "III", "IV", "V", "VI");

    private final ProcedureRepository repo;
    private final SpecialtyFieldsRepository fields;
    private final SpecialtyService specialties;
    private final ClinicalReadScope scopes;
    private final ProcedureOrders orders;
    private final SpecialtyPackages packages;
    private final PackageRedemption redemption;
    private final PackageInvoicing billing;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final PatientRefs refs;
    private final ClinicClock clock;
    private final ObjectMapper json;

    SpecialtyProcedureService(ProcedureRepository repo, SpecialtyFieldsRepository fields, SpecialtyService specialties, ClinicalReadScope scopes,
                     ProcedureOrders orders, SpecialtyPackages packages, PackageRedemption redemption, PackageInvoicing billing,
                     AuditService audit, ActorDirectory actors, EventPublisher events, PatientRefs refs, ClinicClock clock, ObjectMapper json) {
        this.repo = repo;
        this.fields = fields;
        this.specialties = specialties;
        this.scopes = scopes;
        this.orders = orders;
        this.packages = packages;
        this.redemption = redemption;
        this.billing = billing;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.refs = refs;
        this.clock = clock;
        this.json = json;
    }

    @Transactional(readOnly = true)
    ProcedureList catalogue(Jwt jwt, UUID tenantId, String profile) {
        SpecialtyService.Profile p = profile(profile);
        requirePermission(jwt, p.module(), "view");
        return new ProcedureList(repo.items(tenantId, p.code()).stream().map(i -> view(tenantId, i)).toList());
    }

    @Transactional
    UUID saveItem(Jwt jwt, UUID tenantId, String profile, String name, String chargeCode, String kind, String preCare, String postCare,
                  Map<String, Double> fluenceLimits, String ip) {
        SpecialtyService.Profile p = profile(profile);
        requireEntitled(p.module());
        UUID staffId = UUID.fromString(jwt.getSubject());
        if (!orders.chargeActive(tenantId, chargeCode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "charge-not-found", "Charge not found",
                    "chargeCode does not reference an active charge in this clinic's catalogue.");
        }
        Map<String, Double> limits = fluenceLimits == null ? Map.of() : fluenceLimits;
        for (var e : limits.entrySet()) {
            if (!TYPES.contains(e.getKey()) || e.getValue() == null || e.getValue() <= 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "schema-validation", "SCHEMA_VALIDATION",
                        "fluenceLimits needs a Fitzpatrick type (I to VI) and a positive limit.",
                        Map.of("code", "SCHEMA_VALIDATION", "errors", List.of(Map.of("path", "/fluenceLimits/" + e.getKey(), "message", "is not a valid limit"))));
            }
        }
        String setId = ProcedureSessionFields.setFor(kind);
        UUID id = repo.upsert(tenantId, p.code(), name.strip(), chargeCode, kind, setId, blankToNull(preCare), blankToNull(postCare),
                json.writeValueAsString(limits), staffId);
        record(tenantId, staffId, ip, "specialty_procedure.saved", "procedure_catalogue", id, null,
                Map.of("name", name.strip(), "chargeCode", chargeCode, "kind", kind, "fluenceLimits", limits));
        return id;
    }

    @Transactional
    UUID packageTemplate(Jwt jwt, UUID tenantId, UUID procedureId, int sessions, BigDecimal unitListPrice, BigDecimal price, int validityDays, String ip) {
        var item = repo.item(tenantId, procedureId).filter(ProcedureRepository.Item::active).orElseThrow(ApiException::notFound);
        SpecialtyService.Profile p = specialties.profile(item.profileCode()).orElseThrow(ApiException::notFound);
        requireEntitled(p.module());
        UUID head = billing.chargeHeads(tenantId).stream().filter(h -> h.code().equals(item.chargeCode())).map(PackageInvoicing.ChargeHead::id)
                .findFirst().orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "unknown-charge-head", "Unknown price-list item",
                        "The procedure's charge code is not an active price-list item of this clinic."));
        UUID staffId = UUID.fromString(jwt.getSubject());
        UUID id = packages.createTemplate(tenantId, staffId, item.name() + " x" + sessions, p.code(), sessions, unitListPrice, price, validityDays, head);
        record(tenantId, staffId, ip, "specialty_procedure.package_template_created", "procedure_catalogue", procedureId, null,
                Map.of("packageId", id.toString(), "sessions", sessions, "chargeCode", item.chargeCode()));
        return id;
    }

    @Transactional
    UUID recordSession(Jwt jwt, UUID queueEntryId, UUID procedureId, UUID packageItemId, Map<String, Object> settings, int reactionGrade,
                       UUID photoId, Integer nextDueInDays, String warningReason, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        UUID tenantId = scope.tenantId();
        var item = repo.item(tenantId, procedureId).filter(ProcedureRepository.Item::active).orElseThrow(ApiException::notFound);
        SpecialtyService.Profile p = specialties.profile(item.profileCode()).orElseThrow(ApiException::notFound);
        requirePermission(jwt, p.module(), "edit");
        requireEntitled(p.module());
        var visit = fields.visit(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        UUID patientId = visit.patientId();

        var errors = FieldSchemaValidator.validate(ProcedureSessionFields.schema(item.sessionFieldSetId()), settings, "/settings");
        if (!errors.isEmpty()) {
            List<Map<String, String>> list = errors.stream().map(e -> Map.of("path", e.path(), "message", e.message())).toList();
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "settings-invalid", "SETTINGS_INVALID",
                    errors.get(0).path() + " " + errors.get(0).message(), Map.of("code", "SETTINGS_INVALID", "errors", list));
        }
        String fitz = fields.attributes(tenantId, patientId).stream().filter(a -> "fitzpatrick".equals(a.key())).findFirst()
                .map(a -> json.readValue(a.valueJson(), String.class)).orElse(null);
        String reason = blankToNull(warningReason);
        Double ceiling = fitz == null ? null : parseLimits(item.fluenceLimitsJson()).get(fitz);
        boolean above = ceiling != null && settings.get("fluenceJcm2") instanceof Number n && n.doubleValue() > ceiling;
        if (above && reason == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "fluence-above-threshold", "FLUENCE_ABOVE_THRESHOLD",
                    "This fluence is above the clinic's limit for Fitzpatrick type " + fitz + " (" + ceiling + " J/cm2). Send a warningReason to save it.",
                    Map.of("code", "FLUENCE_ABOVE_THRESHOLD", "fitzpatrick", fitz, "limit", ceiling));
        }
        if (photoId != null && !repo.photoBelongsTo(tenantId, photoId, patientId)) throw ApiException.notFound();
        if (packageItemId != null) packages.requireItemOfPatient(tenantId, patientId, packageItemId);

        // the CLN-014 rule: no signed, unwithdrawn consent on the order = 409 CONSENT_REQUIRED, nothing below is written
        UUID orderId = orders.completeOpenOrder(tenantId, scope.staffId(), queueEntryId, item.chargeCode());
        if (packageItemId != null) redemption.redeem(tenantId, scope.staffId(), packageItemId);
        LocalDate nextDue = nextDueInDays == null ? null : clock.clinicDate(tenantId).plusDays(nextDueInDays);
        UUID id = repo.insertSession(tenantId, patientId, queueEntryId, procedureId, orderId, packageItemId, json.writeValueAsString(settings),
                reactionGrade, fitz, above ? reason : null, photoId, nextDue, scope.staffId());

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("queueEntryId", queueEntryId.toString());
        after.put("procedureId", procedureId.toString());
        after.put("settings", settings);
        after.put("reactionGrade", reactionGrade);
        after.put("packageRedeemed", packageItemId != null);
        if (above) {
            after.put("warning", "fluence above clinic limit");
            after.put("warningReason", reason);
        }
        record(tenantId, scope.staffId(), ip, "specialty_session.recorded", "procedure_sessions", id, null, after);
        events.publish(tenantId, DomainEventType.SPECIALTY_SESSION_COMPLETED, id,
                Map.of("patientRef", refs.refFor(patientId), "procedureId", procedureId.toString(), "sessionId", id.toString(), "hasPostCare", item.postCare() != null));
        return id;
    }

    @Transactional(readOnly = true)
    SessionList sessions(Jwt jwt, UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        requirePermission(jwt, "specialty_derm", "view");
        return new SessionList(repo.sessions(scope.tenantId(), patientId).stream().map(s -> new SessionItem(s.id(), s.procedureId(), s.procedureName(),
                parse(s.settingsJson()), s.reactionGrade(), s.fitzpatrick(), s.warningReason(), s.nextDueOn(), s.performedAt())).toList());
    }

    private ProcedureItem view(UUID tenantId, ProcedureRepository.Item i) {
        List<SessionField> sf = ProcedureSessionFields.fields(i.sessionFieldSetId()).stream()
                .map(f -> new SessionField(f.key(), f.label(), f.type(), f.unit(), f.required())).toList();
        return new ProcedureItem(i.id(), i.profileCode(), i.name(), i.chargeCode(), i.kind(), orders.consentTemplateId(tenantId, i.chargeCode()).orElse(null),
                i.preCare(), i.postCare(), i.sessionFieldSetId(), sf, parseLimits(i.fluenceLimitsJson()));
    }

    private Map<String, Double> parseLimits(String text) {
        return json.readValue(text, LIMITS);
    }

    private Map<String, Object> parse(String text) {
        return json.readValue(text, MAP);
    }

    private SpecialtyService.Profile profile(String code) {
        return specialties.profile(code.toUpperCase(Locale.ROOT)).orElseThrow(ApiException::notFound);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static void requirePermission(Jwt jwt, String module, String level) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        if (permissions == null || !permissions.contains(module + ":" + level)) throw new AccessDeniedException("Requires " + module + ":" + level);
    }

    private void requireEntitled(String module) {
        if (!specialties.entitled(module)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "entitlement-expired", "ENTITLEMENT_EXPIRED",
                    "Your clinic's plan no longer includes this specialty. Existing records stay readable; ask the owner to upgrade to add new ones.",
                    Map.of("code", "ENTITLEMENT_EXPIRED", "module", module));
        }
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, String entity, UUID id, Map<String, Object> before, Map<String, Object> after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), ip, action, entity, id, before, after);
    }
}
