package com.nabd.hms.clinical.templates;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.nabd.hms.clinical.templates.NoteTemplateModels.CreateRequest;
import static com.nabd.hms.clinical.templates.NoteTemplateModels.TemplateResponse;
import static com.nabd.hms.clinical.templates.NoteTemplateModels.TemplateRow;
import static com.nabd.hms.clinical.templates.NoteTemplateModels.UpdateRequest;

/**
 * DOC-027: a doctor's own note templates (CRUD). CLN-011: plus clinic-shared templates that any doctor can read and apply
 * but only clinical:approve can create, edit or delete (403 APPROVE_REQUIRED). Every change is audited with before/after
 * (NB-120); template text is the clinic's configuration, never patient data.
 */
@Service
public class NoteTemplateService {

    private static final TypeReference<List<String>> TAGS_TYPE = new TypeReference<>() { };
    private static final TypeReference<Map<String, String>> SECTIONS_TYPE = new TypeReference<>() { };

    private final NoteTemplateRepository repo;
    private final TenantContext tenantContext;
    private final ObjectMapper objectMapper;
    private final AuditService audit;
    private final ActorDirectory actors;

    NoteTemplateService(NoteTemplateRepository repo, TenantContext tenantContext, ObjectMapper objectMapper,
                        AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public List<TemplateResponse> list(UUID tenantId, UUID doctorId, String scope, String specialty) {
        tenantContext.set(tenantId);
        String s = scope == null || scope.isBlank() ? null : NoteTemplateRules.scope(scope);
        return repo.list(tenantId, doctorId, s, NoteTemplateRules.specialty(specialty)).stream().map(this::toResponse).toList();
    }

    @Transactional
    public TemplateResponse create(UUID tenantId, UUID doctorId, boolean approver, CreateRequest req) {
        tenantContext.set(tenantId);
        String scope = NoteTemplateRules.scope(req.scope());
        boolean clinic = NoteTemplateRules.CLINIC.equals(scope);
        if (clinic && !approver) {
            throw NoteTemplateRules.approveRequired();
        }
        String name = NoteTemplateRules.name(req.name());
        String s = NoteTemplateRules.section("subjective", req.subjective());
        String o = NoteTemplateRules.section("objective", req.objective());
        String a = NoteTemplateRules.section("assessment", req.assessment());
        String p = NoteTemplateRules.section("plan", req.plan());
        List<String> tags = NoteTemplateRules.tags(req.tags());
        Map<String, String> sections = NoteTemplateRules.sections(req.sections());
        String specialty = NoteTemplateRules.specialty(req.specialtyCode());
        int max = clinic ? NoteTemplateRules.MAX_CLINIC_TEMPLATES : NoteTemplateRules.MAX_TEMPLATES_PER_DOCTOR;
        if ((clinic ? repo.countClinic(tenantId) : repo.count(tenantId, doctorId)) >= max) {
            throw new ApiException(HttpStatus.CONFLICT, "note-template-limit", "Template limit reached",
                    "You can keep at most " + max + " templates. Delete one first.");
        }
        UUID id = repo.insert(tenantId, clinic ? null : doctorId, scope, specialty, name, s, o, a, p, toJson(tags),
                toJson(sections), Boolean.TRUE.equals(req.favourite()));
        TemplateResponse created = repo.find(tenantId, doctorId, id).map(this::toResponse).orElseThrow(ApiException::notFound);
        record(tenantId, doctorId, "note_template.created", id, null, created);
        return created;
    }

    @Transactional
    public TemplateResponse update(UUID tenantId, UUID doctorId, boolean approver, UUID id, UpdateRequest req) {
        tenantContext.set(tenantId);
        TemplateRow cur = repo.find(tenantId, doctorId, id).orElseThrow(ApiException::notFound);
        requireWritable(cur, approver);
        String name = req.name() == null ? cur.name() : NoteTemplateRules.name(req.name());
        String s = req.subjective() == null ? cur.subjective() : NoteTemplateRules.section("subjective", req.subjective());
        String o = req.objective() == null ? cur.objective() : NoteTemplateRules.section("objective", req.objective());
        String a = req.assessment() == null ? cur.assessment() : NoteTemplateRules.section("assessment", req.assessment());
        String p = req.plan() == null ? cur.plan() : NoteTemplateRules.section("plan", req.plan());
        String tagsJson = req.tags() == null ? cur.tagsJson() : toJson(NoteTemplateRules.tags(req.tags()));
        String sectionsJson = req.sections() == null ? cur.sectionsJson() : toJson(NoteTemplateRules.sections(req.sections()));
        String specialty = req.specialtyCode() == null ? cur.specialtyCode() : NoteTemplateRules.specialty(req.specialtyCode());
        boolean fav = req.favourite() == null ? cur.favourite() : req.favourite();
        if (repo.update(tenantId, doctorId, id, specialty, name, s, o, a, p, tagsJson, sectionsJson, fav) == 0) {
            throw ApiException.notFound();
        }
        TemplateResponse after = repo.find(tenantId, doctorId, id).map(this::toResponse).orElseThrow(ApiException::notFound);
        record(tenantId, doctorId, "note_template.updated", id, toResponse(cur), after);
        return after;
    }

    @Transactional
    public void delete(UUID tenantId, UUID doctorId, boolean approver, UUID id) {
        tenantContext.set(tenantId);
        TemplateRow cur = repo.find(tenantId, doctorId, id).orElseThrow(ApiException::notFound);
        requireWritable(cur, approver);
        if (repo.delete(tenantId, doctorId, id) == 0) {
            throw ApiException.notFound();
        }
        record(tenantId, doctorId, "note_template.deleted", id, toResponse(cur), null);
    }

    private static void requireWritable(TemplateRow row, boolean approver) {
        if (NoteTemplateRules.CLINIC.equals(row.scope()) && !approver) {
            throw NoteTemplateRules.approveRequired();
        }
    }

    private void record(UUID tenantId, UUID staffId, String action, UUID id, Object before, Object after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, action, "note_template", id, before, after);
    }

    private TemplateResponse toResponse(TemplateRow r) {
        List<String> tags = read(r.tagsJson(), TAGS_TYPE, List.of());
        Map<String, String> sections = read(r.sectionsJson(), SECTIONS_TYPE, Map.of());
        return new TemplateResponse(r.id(), r.name(), r.subjective(), r.objective(), r.assessment(), r.plan(), tags,
                r.favourite(), r.createdAt(), r.updatedAt(), r.scope(), r.specialtyCode(), sections);
    }

    private <T> T read(String json, TypeReference<T> type, T fallback) {
        try {
            return json == null ? fallback : objectMapper.readValue(json, type);
        } catch (JacksonException e) {
            return fallback;
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JacksonException e) {
            throw new IllegalStateException("could not serialise note template json", e);
        }
    }
}
