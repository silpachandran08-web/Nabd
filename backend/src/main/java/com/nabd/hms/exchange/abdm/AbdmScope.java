package com.nabd.hms.exchange.abdm;

import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IDC-058: what ABDM granted, as stored in the mirrored artefact (consent plane external_scope) and checked again at every request, release and push:
 * the supported hiTypes, the data date range (from inclusive, to exclusive of nothing later), the consent's expiry, the HIU and the care contexts
 * (encounter ids) the patient picked. It is only ever built from the notification's own values and never widened.
 */
record AbdmScope(List<String> hiTypes, Instant from, Instant to, Instant expiry, String hiuId, List<String> careContexts) {

    private static final JsonMapper JSON = new JsonMapper();

    /** ABDM hiType to the consent category the custodian adapter reads for it; a hiType not listed here is not served (fail closed). */
    static final Map<String, String> CATEGORY = Map.of(
            "Prescription", "prescriptions",
            "DiagnosticReport", "labs",
            "OPConsultation", "notes",
            "WellnessRecord", "vitals",
            "HealthDocumentRecord", "documents");

    /** The categories of the supported hiTypes, in a stable order. */
    static List<String> categories(Set<String> hiTypes) {
        return hiTypes.stream().map(CATEGORY::get).distinct().sorted().toList();
    }

    String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hiTypes", hiTypes);
        m.put("from", from.toString());
        m.put("to", to.toString());
        m.put("expiry", expiry.toString());
        m.put("hiuId", hiuId);
        m.put("careContexts", careContexts);
        return JSON.writeValueAsString(m);
    }

    @SuppressWarnings("unchecked")
    static AbdmScope fromJson(String json) {
        Map<String, Object> m = JSON.readValue(json, Map.class);
        return new AbdmScope(new ArrayList<>((List<String>) m.get("hiTypes")), Instant.parse((String) m.get("from")), Instant.parse((String) m.get("to")),
                Instant.parse((String) m.get("expiry")), (String) m.get("hiuId"), new ArrayList<>((List<String>) m.get("careContexts")));
    }
}
