package com.nabd.hms.clinical.templates;

import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Size and shape limits for note templates. Pure functions: no clinical content is checked or supplied. */
final class NoteTemplateRules {

    static final int MAX_NAME = 80;
    static final int MAX_SECTION = 4000;
    static final int MAX_TAGS = 10;
    static final int MAX_TAG = 30;
    static final int MAX_TEMPLATES_PER_DOCTOR = 100;
    static final int MAX_CLINIC_TEMPLATES = 300;
    static final int MAX_EXTRA_SECTIONS = 12;
    static final String PERSONAL = "personal";
    static final String CLINIC = "clinic";
    static final String APPROVE = "clinical:approve";

    private NoteTemplateRules() {
    }

    static String name(String raw) {
        String v = raw == null ? "" : raw.strip();
        if (v.isEmpty()) {
            throw invalid("A template needs a name.");
        }
        if (v.length() > MAX_NAME) {
            throw invalid("The template name can be at most " + MAX_NAME + " characters.");
        }
        return v;
    }

    /** Sections keep the doctor's text as typed (only null becomes empty); over-long text is refused, never cut. */
    static String section(String field, String raw) {
        String v = raw == null ? "" : raw;
        if (v.length() > MAX_SECTION) {
            throw invalid("The " + field + " section can be at most " + MAX_SECTION + " characters.");
        }
        return v;
    }

    /** Trims, drops blanks, removes case-insensitive duplicates (first spelling wins), keeps order. */
    static List<String> tags(List<String> raw) {
        Map<String, String> seen = new LinkedHashMap<>();
        if (raw != null) {
            for (String t : raw) {
                String v = t == null ? "" : t.strip();
                if (v.isEmpty()) {
                    continue;
                }
                if (v.length() > MAX_TAG) {
                    throw invalid("A tag can be at most " + MAX_TAG + " characters.");
                }
                seen.putIfAbsent(v.toLowerCase(java.util.Locale.ROOT), v);
            }
        }
        if (seen.size() > MAX_TAGS) {
            throw invalid("A template can have at most " + MAX_TAGS + " tags.");
        }
        return new ArrayList<>(seen.values());
    }

    /** CLN-011: null means personal (every template before CLN-011 was personal). */
    static String scope(String raw) {
        if (raw == null || raw.isBlank() || PERSONAL.equals(raw)) {
            return PERSONAL;
        }
        if (CLINIC.equals(raw)) {
            return CLINIC;
        }
        throw invalid("Scope must be 'personal' or 'clinic'.");
    }

    /** CLN-042 specialty profile code; null or blank means "any specialty". */
    static String specialty(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.strip().toLowerCase(java.util.Locale.ROOT);
        if (!v.matches("^[a-z0-9_-]{2,40}$")) {
            throw invalid("The specialty code is not valid.");
        }
        return v;
    }

    /** Extra named sections beyond SOAP (specialty templates): lower-case keys, same length limit as a SOAP section. */
    static Map<String, String> sections(Map<String, String> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        if (raw.size() > MAX_EXTRA_SECTIONS) {
            throw invalid("A template can have at most " + MAX_EXTRA_SECTIONS + " extra sections.");
        }
        raw.forEach((k, v) -> {
            if (k == null || !k.matches("^[a-z][a-z0-9_]{0,39}$")) {
                throw invalid("A section key must be lower-case letters, digits or '_'.");
            }
            out.put(k, section(k, v));
        });
        return out;
    }

    /** A clinic template or phrase is clinical content shared by every doctor: only clinical:approve may write it. */
    static ApiException approveRequired() {
        return new ApiException(HttpStatus.FORBIDDEN, "APPROVE_REQUIRED", "Approval rights needed",
                "Only a clinician with clinical approval rights can change clinic-wide templates and phrases.");
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-note-template", "Invalid note template", detail);
    }
}
