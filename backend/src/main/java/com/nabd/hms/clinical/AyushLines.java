package com.nabd.hms.clinical;

import com.nabd.hms.clinical.dto.PrescriptionItemRequest;
import com.nabd.hms.clinical.dto.RxHerbalLine;
import com.nabd.hms.clinical.dto.RxHerbalLineResponse;
import com.nabd.hms.clinical.dto.RxRemedyLine;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.specialty.api.AyuFormulations;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CLN-057: the AYUSH line kinds of a prescription. A homeopathic line carries a remedy (name, potency, form, repetition), an
 * ayurvedic line a herbal part (a formulation of the clinic's list, dose, anupana, timing, duration). The parts are checked here
 * (422 LINE_KIND_FIELDS naming the fields); the line's drugName becomes the remedy or formulation name. AYUSH lines are left out of
 * the allopathic rules (interaction, duplicate therapy, pregnancy and controlled-substance by name): see {@link #isAyush}. The
 * allergy text match still runs on the line, and on the anupana of an herbal line (honey, ghee, milk can be an allergen).
 */
@Component
class AyushLines {

    static final String ALLOPATHIC = "allopathic";
    static final String HOMEOPATHIC = "homeopathic";
    static final String AYURVEDIC = "ayurvedic";

    // shortcut: potency notations accepted are Q, <n>C/CH/X/M/DH and LM<n>; a homeopath's review may widen it (DECISIONS_PENDING).
    private static final Pattern POTENCY = Pattern.compile("^(Q|\\d{1,3}(C|CH|X|M|DH)|LM\\d{1,2})$");
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /** What a request line becomes: the stored kind and parts, and the name to store and check. */
    record Resolved(String lineKind, String drugName, String remedyJson, String herbalJson, String extraAllergyText) {
    }

    private final AyuFormulations formulations;

    AyushLines(AyuFormulations formulations) {
        this.formulations = formulations;
    }

    static boolean isAyush(String lineKind) {
        return HOMEOPATHIC.equals(lineKind) || AYURVEDIC.equals(lineKind);
    }

    Resolved resolve(UUID tenantId, PrescriptionItemRequest item) {
        String kind = item.lineKind() == null ? ALLOPATHIC : item.lineKind();
        List<String> bad = new ArrayList<>();
        switch (kind) {
            case ALLOPATHIC -> {
                if (item.remedy() != null) bad.add("remedy");
                if (item.herbal() != null) bad.add("herbal");
                if (!bad.isEmpty()) throw refuse(kind, bad);
                return new Resolved(ALLOPATHIC, item.drugName(), null, null, null);
            }
            case HOMEOPATHIC -> {
                RxRemedyLine r = item.remedy();
                if (item.herbal() != null) bad.add("herbal");
                if (item.drugId() != null && !item.drugId().isBlank()) bad.add("drugId");
                if (r == null) {
                    bad.add("remedy");
                } else {
                    if (blank(r.name())) bad.add("remedy.name");
                    if (blank(r.form())) bad.add("remedy.form");
                    if (blank(r.repetition())) bad.add("remedy.repetition");
                    if (blank(r.potency()) || !POTENCY.matcher(r.potency().strip().toUpperCase(Locale.ROOT)).matches()) bad.add("remedy.potency");
                }
                if (!bad.isEmpty()) throw refuse(kind, bad);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", r.name().strip());
                m.put("potency", r.potency().strip().toUpperCase(Locale.ROOT));
                m.put("form", r.form().strip());
                m.put("repetition", r.repetition().strip());
                return new Resolved(HOMEOPATHIC, r.name().strip(), JSON.writeValueAsString(m), null, null);
            }
            case AYURVEDIC -> {
                RxHerbalLine h = item.herbal();
                if (item.remedy() != null) bad.add("remedy");
                if (item.drugId() != null && !item.drugId().isBlank()) bad.add("drugId");
                AyuFormulations.Formulation f = null;
                if (h == null) {
                    bad.add("herbal");
                } else {
                    if (h.formulationId() == null) {
                        bad.add("herbal.formulationId");
                    } else {
                        f = formulations.find(tenantId, h.formulationId()).filter(AyuFormulations.Formulation::active).orElse(null);
                        if (f == null) bad.add("herbal.formulationId");
                    }
                    if (blank(h.dose())) bad.add("herbal.dose");
                    if (blank(h.duration())) bad.add("herbal.duration");
                }
                if (!bad.isEmpty()) throw refuse(kind, bad);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("formulationId", f.id().toString());
                m.put("formulationName", f.name());
                m.put("dose", h.dose().strip());
                m.put("anupana", allergyText(h.anupana()));
                m.put("timing", blank(h.timing()) ? null : h.timing().strip());
                m.put("duration", h.duration().strip());
                return new Resolved(AYURVEDIC, f.name(), null, JSON.writeValueAsString(m), allergyText(h.anupana()));
            }
            default -> throw refuse(kind, List.of("lineKind"));
        }
    }

    /** The stored remedy of a line, or null. */
    static RxRemedyLine remedy(String json) {
        return json == null ? null : JSON.readValue(json, RxRemedyLine.class);
    }

    /** CLN-057: the one allergy text of a herbal line (its anupana), for the create check and the later re-check alike. */
    static String allergyText(String anupana) {
        return blank(anupana) ? null : anupana.strip();
    }

    /** The stored herbal part of a line, or null. */
    static RxHerbalLineResponse herbal(String json) {
        return json == null ? null : JSON.readValue(json, RxHerbalLineResponse.class);
    }

    /** What a signed line prints: the name (with the potency for a remedy) and its detail line. Golden-tested. */
    record Printed(String name, String details) {
    }

    static Printed printed(String lineKind, String drugName, String remedyJson, String herbalJson) {
        if (HOMEOPATHIC.equals(lineKind) && remedyJson != null) {
            RxRemedyLine r = remedy(remedyJson);
            return new Printed(r.name() + " " + r.potency(), RxPdf.join("   ", "Form: " + r.form(), "Repetition: " + r.repetition()));
        }
        if (AYURVEDIC.equals(lineKind) && herbalJson != null) {
            RxHerbalLineResponse h = herbal(herbalJson);
            return new Printed(h.formulationName(), RxPdf.join("   ", "Dose: " + h.dose(), h.anupana() == null ? null : "Anupana: " + h.anupana(),
                    h.timing() == null ? null : "Timing: " + h.timing(), "Duration: " + h.duration()));
        }
        return null;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static ApiException refuse(String kind, List<String> fields) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "line-kind-fields", "LINE_KIND_FIELDS",
                "The " + kind + " line is not valid: check " + String.join(", ", fields) + ".", Map.of("code", "LINE_KIND_FIELDS", "lineKind", kind, "fields", fields));
    }
}
