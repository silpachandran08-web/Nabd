package com.nabd.hms.clinical.templates;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** DOC-027: doctor-authored note templates; CLN-011 adds clinic-shared ones (scope clinic, no doctor). Nothing is seeded. */
public final class NoteTemplateModels {

    private NoteTemplateModels() {
    }

    /** doctorId is null for a clinic template. */
    public record TemplateRow(UUID id, UUID doctorId, String name, String subjective, String objective,
                              String assessment, String plan, String tagsJson, boolean favourite,
                              Instant createdAt, Instant updatedAt, String scope, String specialtyCode,
                              String sectionsJson) {
    }

    /** Create: name required; the four sections and tags are optional (default empty); scope defaults to personal. */
    public record CreateRequest(String name, String subjective, String objective, String assessment, String plan,
                                List<String> tags, Boolean favourite, String scope, String specialtyCode,
                                Map<String, String> sections) {
    }

    /** Partial update: a null field is left unchanged (use an empty string / list to clear). Scope never changes. */
    public record UpdateRequest(String name, String subjective, String objective, String assessment, String plan,
                                List<String> tags, Boolean favourite, String specialtyCode, Map<String, String> sections) {
    }

    public record TemplateResponse(UUID id, String name, String subjective, String objective, String assessment,
                                   String plan, List<String> tags, boolean favourite, Instant createdAt,
                                   Instant updatedAt, String scope, String specialtyCode, Map<String, String> sections) {
    }
}
