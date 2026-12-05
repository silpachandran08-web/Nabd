package com.nabd.edge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ACC-051: free text that sounds like an emergency never searches; it gets the local emergency numbers. The phrase list is a DRAFT
 * resource (aggregator/emergency-phrases.txt) awaiting clinical sign-off per language; it errs towards redirecting.
 */
final class EmergencyDetector {

    private static final List<String> PHRASES = load();
    /** Public emergency numbers per region (this cell's region). */
    private static final Map<String, List<String>> NUMBERS = Map.of("in", List.of("112", "108"), "ae", List.of("999", "998"),
            "sa", List.of("997", "911"), "qa", List.of("999"));

    private EmergencyDetector() {
    }

    static boolean isEmergency(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String t = norm(text);
        return PHRASES.stream().anyMatch(t::contains);
    }

    static List<String> numbers(String region) {
        return NUMBERS.getOrDefault(region == null ? "" : region.toLowerCase(Locale.ROOT), List.of("112"));
    }

    private static String norm(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFC).toLowerCase(Locale.ROOT).replace('’', '\'');
    }

    private static List<String> load() {
        try (var in = EmergencyDetector.class.getResourceAsStream("/aggregator/emergency-phrases.txt")) {
            return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines()
                    .filter(l -> !l.isBlank() && !l.startsWith("#") && l.contains("|")).map(l -> norm(l.substring(l.indexOf('|') + 1).strip())).toList();
        } catch (IOException | NullPointerException e) {
            throw new IllegalStateException("emergency phrase list missing", e);
        }
    }
}
