package com.nabd.hms.exchange.abdm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * IDC-059: reads the FHIR Bundle of another facility into the items the clinician viewer lists. Only the structure is trusted: the bundle must be a Bundle with an
 * entry array, a resource must carry an alphabetic resourceType, the identity / provenance resources are left out (the viewer shows clinical items, the patient is
 * already known), and nothing is rendered as HTML. A resource is kept whole as JSON (the viewer decides what to show); the title and the date are best-effort.
 */
final class HiuBundleParser {

    record Item(String resourceType, String title, Instant effectiveAt, String body) {
    }

    static final int MAX_ITEMS = 500;
    private static final JsonMapper JSON = new JsonMapper();
    private static final Pattern TYPE = Pattern.compile("^[A-Za-z]{1,40}$");
    private static final Set<String> SKIPPED = Set.of("Patient", "Organization", "Practitioner", "PractitionerRole", "Provenance", "Bundle", "Binary");
    private static final String[] DATES = {"effectiveDateTime", "authoredOn", "issued", "date", "recordedDate", "performedDateTime", "occurrenceDateTime", "onsetDateTime", "created"};

    private HiuBundleParser() {
    }

    /** @throws IllegalArgumentException when the content is not a FHIR Bundle (the message names the problem, never the content) */
    static List<Item> parse(byte[] json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("not json");
        }
        if (root == null || !"Bundle".equals(root.path("resourceType").asString(""))) throw new IllegalArgumentException("not a bundle");
        JsonNode entries = root.path("entry");
        if (!entries.isArray()) throw new IllegalArgumentException("no entries");
        List<Item> out = new ArrayList<>();
        for (JsonNode e : entries) {
            JsonNode r = e.path("resource");
            String type = r.path("resourceType").asString("");
            if (!r.isObject() || !TYPE.matcher(type).matches()) throw new IllegalArgumentException("bad resource");
            if (SKIPPED.contains(type)) continue;
            if (out.size() >= MAX_ITEMS) throw new IllegalArgumentException("too many entries");
            out.add(new Item(type, title(r, type), effective(r), r.toString()));
        }
        return out;
    }

    private static String title(JsonNode r, String type) {
        for (String f : new String[]{"code", "medicationCodeableConcept", "type", "vaccineCode", "category"}) {
            JsonNode c = r.path(f);
            if (c.isArray()) c = c.path(0);
            String t = c.path("text").asString("");
            if (t.isBlank()) t = c.path("coding").path(0).path("display").asString("");
            if (!t.isBlank()) return cut(t);
        }
        String t = r.path("title").asString("");
        if (t.isBlank()) t = r.path("description").asString("");
        return t.isBlank() ? type : cut(t);
    }

    private static String cut(String s) {
        String t = s.strip();
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    private static Instant effective(JsonNode r) {
        for (String f : DATES) {
            Instant i = time(r.path(f).asString(""));
            if (i != null) return i;
        }
        return time(r.path("period").path("start").asString(""));
    }

    private static Instant time(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return OffsetDateTime.parse(s.strip()).toInstant();
        } catch (DateTimeParseException e) {
            try {
                return LocalDate.parse(s.strip().length() > 10 ? s.strip().substring(0, 10) : s.strip()).atStartOfDay().toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e2) {
                return null;
            }
        }
    }
}
