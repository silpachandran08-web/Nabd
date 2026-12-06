package com.nabd.hms.clinical;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** CLN-012: request and response shapes of the ICD-10 search and the visit's coded diagnoses. */
final class DiagnosisDtos {

    private DiagnosisDtos() {
    }

    @Schema(name = "Icd10SearchItem")
    public record Icd10Item(String code, String title, boolean favourite) {
    }

    /** source (WHO or AM) and version label the list that answered, so the UI can say which list it searched. */
    @Schema(name = "Icd10SearchResponse")
    public record Icd10SearchResponse(String version, String source, List<Icd10Item> items) {
    }

    @Schema(name = "VisitDiagnosisItemRequest")
    public record ItemRequest(@NotBlank @Size(max = 10) String code, boolean primary, @Size(max = 200) String qualifier) {
    }

    @Schema(name = "VisitDiagnosesRequest")
    public record DiagnosesRequest(@NotNull @Size(max = 20) List<@Valid @NotNull ItemRequest> items) {
    }

    @Schema(name = "VisitDiagnosisItem")
    public record DiagnosisItem(String code, String title, boolean primary, String qualifier, String listVersion) {
    }

    @Schema(name = "VisitDiagnosesResponse")
    public record DiagnosesResponse(List<DiagnosisItem> items, String summary) {
    }
}
