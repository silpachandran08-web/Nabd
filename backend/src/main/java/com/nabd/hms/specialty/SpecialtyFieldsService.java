package com.nabd.hms.specialty;

import com.nabd.hms.clinical.ClinicalAuthority;
import com.nabd.hms.clinical.ClinicalReadScope;
import com.nabd.hms.clinical.ReadScope;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-044: structured specialty fields. A field set (specialty_field_sets) is a versioned JSON schema plus UI hints. Visit-scope
 * sets are saved as one observation row per visit and set; patient-scope sets hold patient attributes (e.g. Fitzpatrick type)
 * whose every change is appended to specialty_patient_attribute_events. Values are validated against the set's current version
 * (422 SCHEMA_VALIDATION with the schema path); a client on an older version gets 409 SCHEMA_VERSION_STALE. A signed visit's
 * observations change only with an amendment reason by the visit's doctor (CLN-006 rule); otherwise 409 NOTE_SIGNED.
 * SpecialtyWriteGuard only covers /v1/specialty/&lt;x&gt;/**, so this service checks the caller's authority and the plan itself.
 */
@Service
public class SpecialtyFieldsService {

    @Schema(name = "SpecialtyFieldSet")
    public record FieldSetView(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"visit", "patient"}) String scope,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int version,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> jsonSchema,
                               @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> uiHints) {
    }

    @Schema(name = "SpecialtyFieldSets")
    public record FieldSets(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The profile's config version") int version,
                            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<FieldSetView> sets) {
    }

    @Schema(name = "SpecialtyObservation")
    public record ObservationItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String fieldSetId,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String profileCode,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "The schema version the values were validated against") int schemaVersion,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> values,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant recordedAt) {
    }

    @Schema(name = "SpecialtyObservationList")
    public record ObservationList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "True: edits need the amendment flow") boolean noteSigned,
                                  @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ObservationItem> items) {
    }

    @Schema(name = "SpecialtyPatientAttribute")
    public record AttributeItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Object value,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int schemaVersion,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant recordedAt) {
    }

    @Schema(name = "SpecialtyPatientAttributeList")
    public record AttributeList(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<AttributeItem> items) {
    }

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    private final SpecialtyFieldsRepository repo;
    private final SpecialtyService specialties;
    private final ClinicalReadScope scopes;
    private final ClinicalAuthority authority;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final PatientRefs refs;
    private final ObjectMapper json;

    SpecialtyFieldsService(SpecialtyFieldsRepository repo, SpecialtyService specialties, ClinicalReadScope scopes, ClinicalAuthority authority,
                           AuditService audit, ActorDirectory actors, EventPublisher events, PatientRefs refs, ObjectMapper json) {
        this.repo = repo;
        this.specialties = specialties;
        this.scopes = scopes;
        this.authority = authority;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.refs = refs;
        this.json = json;
    }

    @Transactional(readOnly = true)
    FieldSets fieldSets(Jwt jwt, String code) {
        SpecialtyService.Profile p = specialties.profile(code.toUpperCase(Locale.ROOT)).orElseThrow(ApiException::notFound);
        requirePermission(jwt, p.module(), "view");
        return new FieldSets(p.configVersion(), repo.currentSets(p.code()).stream().map(this::view).toList());
    }

    @Transactional
    void saveObservation(Jwt jwt, UUID queueEntryId, String fieldSetId, int version, Map<String, Object> values, String amendmentReason, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        UUID tenantId = scope.tenantId();
        var fs = repo.currentSet(fieldSetId).filter(f -> "visit".equals(f.scope())).orElseThrow(ApiException::notFound);
        String module = moduleOf(fs.profileCode());
        requirePermission(jwt, module, "edit");
        requireEntitled(module);
        requireCurrent(fs, version);
        validate(fs, values, "/values");
        var visit = repo.visit(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        boolean signed = repo.noteStatus(tenantId, queueEntryId).map("signed"::equals).orElse(false);
        var before = repo.observationForUpdate(tenantId, queueEntryId, fieldSetId);
        String after = json.writeValueAsString(values);
        if (before.isPresent() && before.get().schemaVersion() == fs.version() && json.readTree(before.get().valuesJson()).equals(json.readTree(after))) {
            return; // replay or no change: nothing to record, nothing to publish
        }
        Map<String, Object> audited = new LinkedHashMap<>();
        if (signed) {
            if (amendmentReason == null || amendmentReason.isBlank()) {
                throw new ApiException(HttpStatus.CONFLICT, "note-signed", "NOTE_SIGNED",
                        "This visit's note is signed. Send an amendmentReason to change the observations (the amendment flow).",
                        Map.of("code", "NOTE_SIGNED"));
            }
            ClinicalAuthority.Licence licence = authority.require(tenantId, visit.doctorId(), scope.staffId(), canApprove(jwt), "amend observations");
            audited.put("amendmentReason", amendmentReason.strip());
            audited.put("licenceNo", licence.registrationNo());
        }
        UUID id = repo.upsertObservation(tenantId, visit.patientId(), queueEntryId, fs.profileCode(), fieldSetId, fs.version(), after, scope.staffId());
        audited.put("queueEntryId", queueEntryId.toString());
        audited.put("fieldSetId", fieldSetId);
        audited.put("schemaVersion", fs.version());
        audited.put("values", values);
        Map<String, Object> was = before.isPresent() ? Map.of("values", parse(before.get().valuesJson()), "schemaVersion", before.get().schemaVersion()) : null;
        record(scope, ip, signed ? "specialty_observation.amended" : "specialty_observation.recorded", "specialty_observations", id, was, audited);
        events.publish(tenantId, DomainEventType.SPECIALTY_OBSERVATION_RECORDED, id,
                Map.of("patientRef", refs.refFor(visit.patientId()), "profileCode", fs.profileCode(), "fieldSetId", fieldSetId));
    }

    @Transactional
    void saveAttribute(Jwt jwt, UUID patientId, String key, int version, Object value, String ip) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        UUID tenantId = scope.tenantId();
        var fs = repo.currentPatientSets().stream().filter(f -> propertyOf(f, key) != null).findFirst().orElseThrow(ApiException::notFound);
        String module = moduleOf(fs.profileCode());
        requirePermission(jwt, module, "edit");
        requireEntitled(module);
        requireCurrent(fs, version);
        var errors = FieldSchemaValidator.validate(propertyOf(fs, key), value, "/value");
        if (!errors.isEmpty()) throw invalid(errors);
        var before = repo.attributeForUpdate(tenantId, patientId, key);
        String after = json.writeValueAsString(value);
        if (before.isPresent() && json.readTree(before.get().valueJson()).equals(json.readTree(after))) return;
        repo.upsertAttribute(tenantId, patientId, key, after, fs.version(), scope.staffId(), before.map(SpecialtyFieldsRepository.AttributeRow::valueJson).orElse(null));
        Map<String, Object> was = before.isPresent() ? Map.of("value", json.readValue(before.get().valueJson(), Object.class)) : null;
        record(scope, ip, "specialty_patient_attribute.changed", "specialty_patient_attributes", patientId, was,
                Map.of("patientId", patientId.toString(), "key", key, "value", value, "schemaVersion", fs.version()));
    }

    @Transactional(readOnly = true)
    ObservationList observations(Jwt jwt, UUID queueEntryId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requireVisit(scope, queueEntryId);
        List<ObservationItem> items = repo.observations(scope.tenantId(), queueEntryId).stream()
                .filter(o -> can(jwt, moduleOf(o.profileCode()), "view"))
                .map(o -> new ObservationItem(o.fieldSetId(), o.profileCode(), o.schemaVersion(), parse(o.valuesJson()), o.recordedAt())).toList();
        boolean signed = repo.noteStatus(scope.tenantId(), queueEntryId).map("signed"::equals).orElse(false);
        return new ObservationList(signed, items);
    }

    @Transactional(readOnly = true)
    AttributeList attributes(Jwt jwt, UUID patientId) {
        ReadScope scope = scopes.resolve(jwt);
        scopes.requirePatient(scope, patientId);
        Map<String, String> moduleByKey = new LinkedHashMap<>();
        for (var f : repo.currentPatientSets()) {
            for (String k : propertyKeys(f)) moduleByKey.put(k, moduleOf(f.profileCode()));
        }
        List<AttributeItem> items = new ArrayList<>();
        for (var a : repo.attributes(scope.tenantId(), patientId)) {
            String module = moduleByKey.get(a.key());
            if (module != null && can(jwt, module, "view")) {
                items.add(new AttributeItem(a.key(), json.readValue(a.valueJson(), Object.class), a.schemaVersion(), a.recordedAt()));
            }
        }
        return new AttributeList(items);
    }

    private FieldSetView view(SpecialtyFieldsRepository.FieldSetRow f) {
        return new FieldSetView(f.id(), f.scope(), f.version(), parse(f.schemaJson()), parse(f.hintsJson()));
    }

    private Map<String, Object> parse(String text) {
        return json.readValue(text, MAP);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> propertyOf(SpecialtyFieldsRepository.FieldSetRow f, String key) {
        return parse(f.schemaJson()).get("properties") instanceof Map<?, ?> p && p.get(key) instanceof Map<?, ?> s ? (Map<String, Object>) s : null;
    }

    private List<String> propertyKeys(SpecialtyFieldsRepository.FieldSetRow f) {
        return parse(f.schemaJson()).get("properties") instanceof Map<?, ?> p ? p.keySet().stream().map(String::valueOf).toList() : List.of();
    }

    private String moduleOf(String profileCode) {
        return specialties.profile(profileCode).orElseThrow(ApiException::notFound).module();
    }

    private void validate(SpecialtyFieldsRepository.FieldSetRow fs, Map<String, Object> values, String path) {
        var errors = FieldSchemaValidator.validate(parse(fs.schemaJson()), values, path);
        if (!errors.isEmpty()) throw invalid(errors);
    }

    private static void requireCurrent(SpecialtyFieldsRepository.FieldSetRow fs, int version) {
        if (version != fs.version()) {
            throw new ApiException(HttpStatus.CONFLICT, "schema-version-stale", "SCHEMA_VERSION_STALE",
                    "These fields were updated (version " + fs.version() + "). Reload the form and enter the values again.",
                    Map.of("code", "SCHEMA_VERSION_STALE", "currentVersion", fs.version()));
        }
    }

    private static ApiException invalid(List<FieldSchemaValidator.Violation> errors) {
        List<Map<String, String>> list = errors.stream().map(e -> Map.of("path", e.path(), "message", e.message())).toList();
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "schema-validation", "SCHEMA_VALIDATION",
                errors.get(0).path() + " " + errors.get(0).message(), Map.of("code", "SCHEMA_VALIDATION", "errors", list));
    }

    private static boolean can(Jwt jwt, String module, String level) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains(module + ":" + level);
    }

    private static void requirePermission(Jwt jwt, String module, String level) {
        if (!can(jwt, module, level)) throw new AccessDeniedException("Requires " + module + ":" + level);
    }

    private void requireEntitled(String module) {
        if (!specialties.entitled(module)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "entitlement-expired", "ENTITLEMENT_EXPIRED",
                    "Your clinic's plan no longer includes this specialty. Existing records stay readable; ask the owner to upgrade to add new ones.",
                    Map.of("code", "ENTITLEMENT_EXPIRED", "module", module));
        }
    }

    private static boolean canApprove(Jwt jwt) {
        List<String> permissions = jwt.getClaimAsStringList("permissions");
        return permissions != null && permissions.contains("clinical:approve");
    }

    private void record(ReadScope scope, String ip, String action, String entity, UUID id, Map<String, Object> before, Map<String, Object> after) {
        ActorDirectory.Actor actor = actors.findActor(scope.tenantId(), scope.staffId()).orElseThrow(ApiException::notFound);
        audit.record(scope.tenantId(), "staff", scope.staffId(), actor.name(), actor.role(), ip, action, entity, id, before, after);
    }
}
