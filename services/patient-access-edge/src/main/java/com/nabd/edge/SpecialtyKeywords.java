package com.nabd.edge;

import java.util.Locale;
import java.util.Map;

/**
 * ACC-051: free text is mapped only to a reviewed list of specialty keywords (never interpreted clinically: no symptom to diagnosis).
 * The value is a stem matched inside the doctor's specialty text. Extend the list through review only.
 */
final class SpecialtyKeywords {

    private static final Map<String, String> STEMS = Map.ofEntries(
            Map.entry("dermatologist", "dermat"), Map.entry("dermatology", "dermat"), Map.entry("skin doctor", "dermat"),
            Map.entry("dentist", "dent"), Map.entry("dental", "dent"),
            Map.entry("cardiologist", "cardio"), Map.entry("cardiology", "cardio"),
            Map.entry("pediatrician", "pediat"), Map.entry("paediatrician", "pediat"), Map.entry("children doctor", "pediat"),
            Map.entry("orthopedic", "ortho"), Map.entry("orthopaedic", "ortho"), Map.entry("orthopedist", "ortho"),
            Map.entry("gynecologist", "gyn"), Map.entry("gynaecologist", "gyn"),
            Map.entry("ophthalmologist", "ophthal"), Map.entry("eye doctor", "ophthal"),
            Map.entry("general physician", "general"), Map.entry("family doctor", "general"),
            Map.entry("त्वचा रोग", "dermat"), Map.entry("दंत", "dent"), Map.entry("हृदय रोग", "cardio"), Map.entry("बच्चों के डॉक्टर", "pediat"),
            Map.entry("طبيب جلدية", "dermat"), Map.entry("طبيب أسنان", "dent"), Map.entry("طبيب قلب", "cardio"), Map.entry("طبيب أطفال", "pediat"));

    private SpecialtyKeywords() {
    }

    /** ACC-054: the reviewed stem a specialty text contains (e.g. "Dermatology" -> "dermat"), else the lower-cased text, so demand and coverage share one key. */
    static String key(String specialty) {
        if (specialty == null || specialty.isBlank()) {
            return "any";
        }
        String t = specialty.toLowerCase(Locale.ROOT).trim();
        return STEMS.values().stream().filter(t::contains).findFirst().orElse(t.length() > 40 ? t.substring(0, 40) : t);
    }

    /** The specialty stem for a free-text query, or null when it names no reviewed specialty. */
    static String stem(String q) {
        if (q == null) {
            return null;
        }
        String t = q.toLowerCase(Locale.ROOT);
        return STEMS.entrySet().stream().filter(e -> t.contains(e.getKey())).map(Map.Entry::getValue).findFirst().orElse(null);
    }
}
