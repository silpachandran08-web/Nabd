package com.nabd.hms.clinical;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * CLN-060: India Telemedicine Practice Guidelines 2020 drug lists applied to a teleconsult prescription line. Pure.
 * The lists are dictionary CONTENT (kind tele_rx_category, CSO-approved and versioned like every other list); only the rule
 * matrix lives here:
 * <pre>
 *   List O       any modality, first consult or follow-up
 *   List A       video (first consult or follow-up), or any modality on a follow-up
 *   List B       follow-up only
 *   Prohibited   never
 *   unclassified never (fail closed: a medicine on no list, or no list loaded at all, is a hard stop, not a pass)
 * </pre>
 * A hard stop is a finding with tier {@link #HARD_STOP}: it cannot be overridden and blocks signing. A combination line
 * ("a + b") is judged per component and the most restrictive result wins. Unknown modality is treated as audio and an unknown
 * consult type as a first consult: the caller passes what it knows, this class never assumes the lenient value.
 */
final class TeleRxRules {

    private TeleRxRules() {
    }

    static final String KIND = "tele_rx";
    static final String HARD_STOP = "hard_stop";
    static final String VIDEO = "video";
    static final String FIRST = "first";
    static final String FOLLOW_UP = "follow_up";
    /** India TPG 2020 defines a follow-up as within six months of the previous consult. NEEDS CSO REVIEW (see story report Decisions). */
    static final int FOLLOW_UP_MONTHS = 6;

    /** modality: video | audio | text (null = unknown, treated as audio); consultType: first | follow_up (null = first). */
    record Context(String modality, String consultType, boolean listsApply) {
        Context(String modality, String consultType) {
            this(modality, consultType, true);
        }

        boolean video() {
            return VIDEO.equals(modality);
        }

        boolean followUp() {
            return FOLLOW_UP.equals(consultType);
        }
    }

    /** The tele-Rx tier-less finding for a line, or null when the line is allowed (or the region has no TPG rules). */
    static RxSafetyService.Finding evaluate(SafetyDictionary dict, String drugName, String brandName, String genericName, Context ctx) {
        if (!ctx.listsApply()) {
            return null; // GCC MOH rules are content per market and none is supplied yet (report Decisions)
        }
        String all = AllergyDrugClasses.normalise(join(drugName, brandName, genericName));
        // Prohibited anywhere in any of the line's texts beats every other result.
        String hit = firstHit(dict.teleRx().get("prohibited"), all);
        if (hit != null) {
            return stop("Prohibited on a teleconsult (TPG 2020 prohibited list: Schedule X and narcotic / psychotropic medicines)", hit);
        }
        // A coded line is judged on its generic names (the drug master's ingredients); a free-text line on what was typed.
        for (String part : parts(genericName != null && !genericName.isBlank() ? genericName : drugName)) {
            String list = classify(dict, AllergyDrugClasses.normalise(part));
            if (list == null) {
                return stop("Not on any tele-Rx list in the active dictionary (" + dict.label() + "); it cannot be prescribed on a teleconsult (TPG 2020)", part);
            }
            if ("prohibited".equals(list)) {
                return stop("Prohibited on a teleconsult (TPG 2020 prohibited list: Schedule X and narcotic / psychotropic medicines)", part);
            }
            boolean ok = switch (list) {
                case "list_o" -> true;
                case "list_a" -> ctx.video() || ctx.followUp();
                case "list_b" -> ctx.followUp();
                default -> false;
            };
            if (!ok) {
                String via = ctx.modality() == null ? "audio" : ctx.modality();
                return stop("Not permitted on " + via + " for a " + (ctx.followUp() ? "follow-up" : "first consult")
                        + " (TPG 2020 List " + list.substring(list.length() - 1).toUpperCase(Locale.ROOT) + ")", part);
            }
        }
        return null;
    }

    /** CLN-060 (Opus #3): an AYUSH line skips lists O/A/B but never the Prohibited list; its free-text remedy name is checked as typed. */
    static RxSafetyService.Finding evaluateProhibitedOnly(SafetyDictionary dict, String drugName, String brandName, Context ctx) {
        if (!ctx.listsApply()) {
            return null;
        }
        String hit = firstHit(dict.teleRx().get("prohibited"), AllergyDrugClasses.normalise(join(drugName, brandName)));
        return hit == null ? null
                : stop("Prohibited on a teleconsult (TPG 2020 prohibited list: Schedule X and narcotic / psychotropic medicines)", hit);
    }

    /** CLN-060 audit reason from a hard-stop finding's message: prohibited | unlisted | list_a | list_b | other. No drug text. */
    static String reason(String message) {
        if (message == null) {
            return "other";
        }
        if (message.startsWith("Prohibited")) {
            return "prohibited";
        }
        if (message.startsWith("Not on any")) {
            return "unlisted";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("TPG 2020 List ([A-Z])\\)").matcher(message);
        return m.find() ? "list_" + m.group(1).toLowerCase(Locale.ROOT) : "other";
    }

    /** The most restrictive list the (normalised) text is on, or null when it is on none. */
    private static String classify(SafetyDictionary dict, String text) {
        for (String list : List.of("prohibited", "list_b", "list_a", "list_o")) {
            if (firstHit(dict.teleRx().get(list), text) != null) {
                return list;
            }
        }
        return null;
    }

    private static String firstHit(SafetyDictionary.Terms t, String normalisedText) {
        if (t == null) {
            return null;
        }
        for (String s : t.stems()) {
            if (normalisedText.contains(AllergyDrugClasses.normalise(s))) {
                return s;
            }
        }
        for (String term : t.terms()) {
            if (AllergyDrugClasses.containsWholeWord(normalisedText, List.of(AllergyDrugClasses.normalise(term)))) {
                return term;
            }
        }
        return null;
    }

    /** "a + b", "a / b", "a, b", "a with b", "a and b": each component on its own. */
    static List<String> parts(String text) {
        List<String> out = new ArrayList<>();
        for (String p : (text == null ? "" : text).split("\\s*(\\+|/|,|;|&|\\bwith\\b|\\band\\b)\\s*")) {
            if (!p.isBlank()) {
                out.add(p.trim());
            }
        }
        if (out.isEmpty()) {
            out.add(text == null ? "" : text.trim());
        }
        return out;
    }

    private static RxSafetyService.Finding stop(String message, String matched) {
        return new RxSafetyService.Finding(KIND, "severe", message, matched.trim(), false, null, HARD_STOP);
    }

    private static String join(String... s) {
        StringBuilder b = new StringBuilder();
        for (String x : s) {
            if (x != null) {
                b.append(' ').append(x);
            }
        }
        return b.toString();
    }

    /** Whether a tier string marks a hard stop. */
    static boolean isHardStop(String tier) {
        return HARD_STOP.equals(tier);
    }
}
