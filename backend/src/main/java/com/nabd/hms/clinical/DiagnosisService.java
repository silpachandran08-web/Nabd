package com.nabd.hms.clinical;

import com.nabd.hms.clinical.DiagnosisDtos.DiagnosesRequest;
import com.nabd.hms.clinical.DiagnosisDtos.DiagnosesResponse;
import com.nabd.hms.clinical.DiagnosisDtos.DiagnosisItem;
import com.nabd.hms.clinical.DiagnosisDtos.Icd10Item;
import com.nabd.hms.clinical.DiagnosisDtos.Icd10SearchResponse;
import com.nabd.hms.clinical.DiagnosisDtos.ItemRequest;
import com.nabd.hms.clinical.DiagnosisRepository.ActiveList;
import com.nabd.hms.clinical.DiagnosisRepository.DxRow;
import com.nabd.hms.clinical.NoteModels.NoteRow;
import com.nabd.hms.clinical.NoteModels.QueueEntryOwner;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** CLN-012: ICD-10 typeahead over the clinic region's active list and the visit's coded diagnoses. */
@Service
public class DiagnosisService {

    private static final int MAX_QUERY = 60;
    private static final int MAX_TOKENS = 6;
    private static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("^[A-Z][0-9]{2}(\\.[0-9A-Z]{1,4})?$");

    private final DiagnosisRepository repo;
    private final NoteRepository notes;
    private final PrescriptionRepository prescriptions;
    private final AuditService audit;
    private final ActorDirectory actors;

    DiagnosisService(DiagnosisRepository repo, NoteRepository notes, PrescriptionRepository prescriptions,
                     AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.notes = notes;
        this.prescriptions = prescriptions;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public Icd10SearchResponse search(UUID tenantId, UUID staffId, String q, int limit) {
        ActiveList list = activeList(tenantId).orElse(null);
        String term = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        if (term.length() > MAX_QUERY) {
            term = term.substring(0, MAX_QUERY);
        }
        if (list == null || term.length() < 2) {
            return new Icd10SearchResponse(list == null ? null : list.version(), list == null ? null : list.source(), List.of());
        }
        List<String> tokens = java.util.Arrays.stream(term.split("\\s+")).limit(MAX_TOKENS)
                .map(t -> t.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")).toList();
        List<Icd10Item> items = repo.search(tenantId, staffId, list.version(), term, tokens, Math.max(1, Math.min(limit, 20))).stream()
                .map(r -> new Icd10Item(r.code(), r.title(), r.favourite())).toList();
        return new Icd10SearchResponse(list.version(), list.source(), items);
    }

    @Transactional
    public void setFavourite(UUID tenantId, UUID staffId, String code, boolean on) {
        String c = normalise(code);
        if (on) {
            ActiveList list = activeList(tenantId).orElseThrow(() -> unknown(List.of(c)));
            if (!repo.codeExists(list.version(), c)) {
                throw unknown(List.of(c));
            }
            repo.star(tenantId, staffId, c);
        } else {
            repo.unstar(tenantId, staffId, c);
        }
    }

    /** Replaces the visit's coded diagnoses and regenerates the draft note's summary; a signed note is never touched (409). */
    @Transactional
    public DiagnosesResponse replace(UUID tenantId, UUID staffId, UUID queueEntryId, DiagnosesRequest req) {
        QueueEntryOwner owner = notes.findQueueEntryOwner(tenantId, queueEntryId).orElseThrow(ApiException::notFound);
        NoteRow note = notes.findByQueueEntry(tenantId, queueEntryId).orElse(null);
        if (note != null && "signed".equals(note.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOTE_SIGNED", "Note already signed",
                    "This clinical note is signed; coded diagnoses can no longer be replaced.");
        }
        List<ItemRequest> items = req.items();
        Map<String, ItemRequest> byCode = new LinkedHashMap<>();
        for (ItemRequest it : items) {
            if (byCode.put(normalise(it.code()), it) != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-diagnoses", "Invalid diagnoses", "A code appears more than once.");
            }
        }
        if (!items.isEmpty() && items.stream().filter(ItemRequest::primary).count() != 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-diagnoses", "Invalid diagnoses", "Exactly one diagnosis must be primary.");
        }
        List<DxRow> rows = new ArrayList<>();
        String version = null;
        if (!items.isEmpty()) {
            ActiveList list = activeList(tenantId).orElseThrow(() -> unknown(List.copyOf(byCode.keySet())));
            version = list.version();
            Map<String, String> titles = repo.titles(version, List.copyOf(byCode.keySet())).stream()
                    .collect(Collectors.toMap(DiagnosisRepository.CodeRow::code, DiagnosisRepository.CodeRow::title));
            List<String> unknown = byCode.keySet().stream().filter(c -> !titles.containsKey(c)).toList();
            if (!unknown.isEmpty()) {
                throw unknown(unknown);
            }
            byCode.forEach((c, it) -> rows.add(new DxRow(c, titles.get(c), it.primary(),
                    it.qualifier() == null || it.qualifier().isBlank() ? null : it.qualifier().trim(), list.version())));
            rows.sort(java.util.Comparator.comparing(DxRow::primary).reversed()); // stable: primary first, request order after
        }
        List<String> before = repo.visitRows(tenantId, queueEntryId).stream().map(DxRow::code).toList();
        repo.replace(tenantId, queueEntryId, owner.patientId(), staffId, version, rows);
        String summary = summary(rows);
        repo.writeDraftSummary(tenantId, queueEntryId, summary);
        repo.bumpFavourites(tenantId, staffId, List.copyOf(byCode.keySet()));
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, "visit_diagnoses.recorded", "visit", queueEntryId,
                Map.of("codes", before), Map.of("codes", List.copyOf(byCode.keySet()), "queueEntryId", queueEntryId.toString()));
        return new DiagnosesResponse(rows.stream().map(r -> new DiagnosisItem(r.code(), r.title(), r.primary(), r.qualifier(), r.listVersion())).toList(), summary);
    }

    /** The note's human-readable diagnosis: 'Title (CODE); Title (CODE)', primary first; null when nothing is coded. */
    static String summary(List<DxRow> rows) {
        return rows.isEmpty() ? null : rows.stream().map(r -> r.title() + " (" + r.code() + ")").collect(Collectors.joining("; "));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    Optional<ActiveList> activeList(UUID tenantId) {
        return repo.activeList(prescriptions.findTenantRegion(tenantId).map(String::trim).orElse("IN"));
    }

    private static String normalise(String code) {
        String c = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (!CODE.matcher(c).matches()) {
            throw unknown(List.of(c.length() > 10 ? c.substring(0, 10) : c));
        }
        return c;
    }

    private static ApiException unknown(List<String> codes) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "UNKNOWN_CODE", "Unknown code",
                "Not in the active ICD-10 list: " + String.join(", ", codes), Map.of("codes", codes));
    }
}
