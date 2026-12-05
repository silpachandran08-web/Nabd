package com.nabd.hms.clinical;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IDC-028: the floor rules (Doc 07 §6.2). Pure: the department's specialty_code and ICD-10 codes found in diagnosis or
 * condition text give the categories a row must carry; a facility cannot remove them. Nothing here reads the database.
 */
final class SensitivityRules {

    static final List<String> CATEGORIES = List.of("mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence");

    /** departments.specialty_code (V41) is free text: matched after lower-casing, with spaces and hyphens as underscores. */
    private static final Map<String, String> SPECIALTY = Map.ofEntries(
            Map.entry("psychiatry", "mental_health"), Map.entry("psychology", "mental_health"), Map.entry("mental_health", "mental_health"),
            Map.entry("child_psychiatry", "mental_health"),
            Map.entry("sexual_health", "hiv_sti"), Map.entry("venereology", "hiv_sti"), Map.entry("std", "hiv_sti"), Map.entry("hiv", "hiv_sti"),
            Map.entry("ivf", "reproductive"), Map.entry("fertility", "reproductive"), Map.entry("reproductive_medicine", "reproductive"),
            Map.entry("addiction", "substance_use"), Map.entry("de_addiction", "substance_use"), Map.entry("substance_use", "substance_use"),
            Map.entry("genetics", "genetic"), Map.entry("medical_genetics", "genetic"));

    // shortcut: a condition now carries a structured chronic_conditions.icd10_code (the labeler reads it first), but notes keep a
    // free-text diagnosis and conditions recorded before the column have only text, so codes are still read as tokens out of
    // text (letter + 2 digits, optional .suffix); drop this once notes carry a coded diagnosis.
    private static final Pattern ICD = Pattern.compile("(?<![A-Za-z0-9])([A-Za-z])(\\d{2})(?:\\.[0-9A-Za-z]{1,4})?(?![A-Za-z0-9])");

    private SensitivityRules() {
    }

    static Set<String> forSpecialty(String specialtyCode) {
        Set<String> out = new TreeSet<>();
        if (specialtyCode != null) {
            String c = SPECIALTY.get(specialtyCode.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_"));
            if (c != null) out.add(c);
        }
        return out;
    }

    /** F = mental health (F10-F19 also substance use); B20-B24 and Z21 = HIV; O and Z30-Z39 = reproductive. */
    static Set<String> forIcdText(String text) {
        Set<String> out = new TreeSet<>();
        if (text == null || text.isBlank()) return out;
        Matcher m = ICD.matcher(text);
        while (m.find()) {
            char letter = Character.toUpperCase(m.group(1).charAt(0));
            int n = Integer.parseInt(m.group(2));
            switch (letter) {
                case 'F' -> {
                    out.add("mental_health");
                    if (n >= 10 && n <= 19) out.add("substance_use");
                }
                case 'B' -> {
                    if (n >= 20 && n <= 24) out.add("hiv_sti");
                }
                case 'Z' -> {
                    if (n == 21) out.add("hiv_sti");
                    if (n >= 30 && n <= 39) out.add("reproductive");
                }
                case 'O' -> out.add("reproductive");
                default -> {
                }
            }
        }
        return out;
    }

    static Set<String> floor(String specialtyCode, String icdText) {
        Set<String> out = forSpecialty(specialtyCode);
        out.addAll(forIcdText(icdText));
        return out;
    }
}
