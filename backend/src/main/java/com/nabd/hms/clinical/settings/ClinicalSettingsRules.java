package com.nabd.hms.clinical.settings;

import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CLN-011: clinical defaults, resolved per field doctor > clinic > Nabd default. Pure functions (unit-tested). Values are
 * stored flat per level (only the fields set at that level), keyed by the names in {@link #FIELDS}. Non-clinical only:
 * no template or phrase text lives here.
 */
public final class ClinicalSettingsRules {

    public static final String CONSULT_MINUTES = "consultMinutes";
    public static final String NOTE_SECTIONS = "noteSections";
    public static final String RX_GENERIC_FIRST = "rxPrint.genericFirst";
    public static final String RX_LANGUAGE = "rxPrint.language";
    public static final String FOLLOW_UP_DAYS = "defaultFollowUpDays";
    public static final List<String> FIELDS = List.of(CONSULT_MINUTES, NOTE_SECTIONS, RX_GENERIC_FIRST, RX_LANGUAGE, FOLLOW_UP_DAYS);
    public static final List<String> SOAP = List.of("subjective", "objective", "assessment", "plan");
    static final Set<String> LANGUAGES = Set.of("en", "ar", "hi", "kn", "te");

    /** Nabd defaults: the level every clinic starts from. */
    public static final Map<String, Object> NABD = Map.of(CONSULT_MINUTES, 15, NOTE_SECTIONS, SOAP,
            RX_GENERIC_FIRST, false, RX_LANGUAGE, "en", FOLLOW_UP_DAYS, 7);

    private ClinicalSettingsRules() {
    }

    /** Effective values plus the level each came from ('doctor' | 'clinic' | 'nabd'). doctor may be empty (clinic view). */
    public record Resolved(Map<String, Object> values, Map<String, String> source) {
    }

    public static Resolved resolve(Map<String, Object> clinic, Map<String, Object> doctor) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, String> source = new LinkedHashMap<>();
        for (String f : FIELDS) {
            if (doctor.get(f) != null) {
                values.put(f, doctor.get(f));
                source.put(f, "doctor");
            } else if (clinic.get(f) != null) {
                values.put(f, clinic.get(f));
                source.put(f, "clinic");
            } else {
                values.put(f, NABD.get(f));
                source.put(f, "nabd");
            }
        }
        return new Resolved(values, source);
    }

    /**
     * Flattens and validates a partial PATCH body ({consultMinutes?, noteSections?, rxPrint?: {genericFirst?, language?},
     * defaultFollowUpDays?}). A field sent as null maps to null, meaning "clear it at this level"; absent fields are absent.
     */
    public static Map<String, Object> patch(Map<String, Object> body) {
        if (body == null) {
            throw invalid("A settings change needs a body.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : body.entrySet()) {
            Object v = e.getValue();
            switch (e.getKey()) {
                case CONSULT_MINUTES -> out.put(CONSULT_MINUTES, v == null ? null : intIn(v, 5, 120, "Consult duration must be 5 to 120 minutes."));
                case FOLLOW_UP_DAYS -> out.put(FOLLOW_UP_DAYS, v == null ? null : intIn(v, 0, 365, "Follow-up must be 0 to 365 days."));
                case NOTE_SECTIONS -> out.put(NOTE_SECTIONS, v == null ? null : sections(v));
                case "rxPrint" -> {
                    if (v == null) {
                        out.put(RX_GENERIC_FIRST, null);
                        out.put(RX_LANGUAGE, null);
                    } else if (v instanceof Map<?, ?> rx) {
                        for (Map.Entry<?, ?> r : rx.entrySet()) {
                            Object rv = r.getValue();
                            if ("genericFirst".equals(r.getKey())) {
                                if (rv != null && !(rv instanceof Boolean)) {
                                    throw invalid("genericFirst must be true or false.");
                                }
                                out.put(RX_GENERIC_FIRST, rv);
                            } else if ("language".equals(r.getKey())) {
                                if (rv != null && !LANGUAGES.contains(rv)) {
                                    throw invalid("Prescription language must be one of " + LANGUAGES + ".");
                                }
                                out.put(RX_LANGUAGE, rv);
                            } else {
                                throw invalid("Unknown prescription print option: " + r.getKey());
                            }
                        }
                    } else {
                        throw invalid("rxPrint must be an object.");
                    }
                }
                default -> throw invalid("Unknown setting: " + e.getKey());
            }
        }
        return out;
    }

    /** Applies a flattened patch to one level's stored map; returns the fields whose value actually changed. */
    public static List<String> apply(Map<String, Object> stored, Map<String, Object> patch) {
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            Object before = stored.get(e.getKey());
            if (e.getValue() == null) {
                if (stored.remove(e.getKey()) != null) {
                    changed.add(e.getKey());
                }
            } else if (!e.getValue().equals(before)) {
                stored.put(e.getKey(), e.getValue());
                changed.add(e.getKey());
            }
        }
        return changed;
    }

    /** Nested API shape: rxPrint grouped, plus source. */
    public static Map<String, Object> view(Resolved r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(CONSULT_MINUTES, r.values().get(CONSULT_MINUTES));
        out.put(NOTE_SECTIONS, r.values().get(NOTE_SECTIONS));
        Map<String, Object> rx = new LinkedHashMap<>();
        rx.put("genericFirst", r.values().get(RX_GENERIC_FIRST));
        rx.put("language", r.values().get(RX_LANGUAGE));
        out.put("rxPrint", rx);
        out.put(FOLLOW_UP_DAYS, r.values().get(FOLLOW_UP_DAYS));
        out.put("source", r.source());
        return out;
    }

    private static int intIn(Object v, int min, int max, String detail) {
        if (!(v instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()) || n.doubleValue() < min || n.doubleValue() > max) {
            throw invalid(detail);
        }
        return n.intValue();
    }

    /** A non-empty subset of the SOAP sections, returned in SOAP order. */
    private static List<String> sections(Object v) {
        if (!(v instanceof List<?> list) || list.isEmpty()) {
            throw invalid("Choose at least one note section.");
        }
        Set<Object> wanted = new LinkedHashSet<>(list);
        // List.of(..).containsAll throws on a null element, so reject nulls first (CLN-011-D1)
        if (wanted.contains(null) || !SOAP.containsAll(wanted)) {
            throw invalid("Note sections must be among " + SOAP + ".");
        }
        return SOAP.stream().filter(wanted::contains).toList();
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-clinical-settings", "Invalid clinical settings", detail);
    }
}
