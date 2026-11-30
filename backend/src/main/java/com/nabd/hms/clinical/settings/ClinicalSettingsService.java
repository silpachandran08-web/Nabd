package com.nabd.hms.clinical.settings;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CLN-011: clinic defaults (owner, setup:edit) and a doctor's own overrides (clinical:edit), resolved doctor > clinic > Nabd.
 * A change writes an audit row (actor, before, after) and publishes clinical.settings.changed.v1 with field names only.
 * A PATCH that changes nothing writes neither, so a retried PATCH is harmless.
 * shortcut: resolved per request (two tiny indexed reads), not cached per tenant; add a cache keyed on the event if p95 needs it.
 */
@Service
public class ClinicalSettingsService {

    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() { };

    private final ClinicalSettingsRepository repo;
    private final ObjectMapper objectMapper;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;

    ClinicalSettingsService(ClinicalSettingsRepository repo, ObjectMapper objectMapper,
                            AuditService audit, EventPublisher events, ActorDirectory actors) {
        this.repo = repo;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
    }

    /** doctorId null = the clinic view (clinic over Nabd), for the owner's defaults card. */
    @Transactional
    public Map<String, Object> effective(UUID tenantId, UUID doctorId) {
        Map<String, Object> clinic = repo.find(tenantId, null).map(r -> read(r.settingsJson())).orElseGet(Map::of);
        Map<String, Object> doctor = doctorId == null ? Map.of()
                : repo.find(tenantId, doctorId).map(r -> read(r.settingsJson())).orElseGet(Map::of);
        return ClinicalSettingsRules.view(ClinicalSettingsRules.resolve(clinic, doctor));
    }

    /** doctorId null = change the clinic level. */
    @Transactional
    public Map<String, Object> change(UUID tenantId, UUID staffId, UUID doctorId, Map<String, Object> body) {
        Map<String, Object> patch = ClinicalSettingsRules.patch(body);
        var row = repo.find(tenantId, doctorId);
        Map<String, Object> before = row.map(r -> read(r.settingsJson())).orElseGet(LinkedHashMap::new);
        Map<String, Object> after = new LinkedHashMap<>(before);
        List<String> changed = ClinicalSettingsRules.apply(after, patch);
        if (!changed.isEmpty()) {
            UUID id = repo.save(tenantId, doctorId, toJson(after), staffId);
            ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
            audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null,
                    doctorId == null ? "clinical_settings.clinic_changed" : "clinical_settings.doctor_changed",
                    "clinical_settings", id, before, after);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("level", doctorId == null ? "clinic" : "doctor");
            if (doctorId != null) {
                data.put("doctorId", doctorId.toString());
            }
            data.put("fields", changed);
            events.publish(tenantId, DomainEventType.CLINICAL_SETTINGS_CHANGED, id, data);
        }
        return effective(tenantId, doctorId);
    }

    private Map<String, Object> read(String json) {
        try {
            return json == null ? new LinkedHashMap<>() : objectMapper.readValue(json, MAP);
        } catch (JacksonException e) {
            return new LinkedHashMap<>();
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JacksonException e) {
            throw new IllegalStateException("could not serialise clinical settings", e);
        }
    }
}
