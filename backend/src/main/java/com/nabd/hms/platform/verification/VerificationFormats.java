package com.nabd.hms.platform.verification;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PLG-LIVE: format checks only (checksum, pattern, state prefix); whether the registration is real is the operator's call.
 * GSTIN: 15 characters, mod-36 check digit, the first two digits are the GST state code the owner names.
 */
final class VerificationFormats {

    static final Set<String> KINDS = Set.of("nmc_reg", "state_council_reg", "drug_licence", "lab_reg", "gstin", "pan", "cea_reg");
    private static final Pattern GSTIN = Pattern.compile("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$");
    private static final Pattern PAN = Pattern.compile("^[A-Z]{5}[0-9]{4}[A-Z]$");
    private static final Pattern STATE_CODE = Pattern.compile("^[0-9]{2}$");
    /** shortcut: council and licence numbers differ per state; a loose shape (letters, digits, / - .) until the regulator formats are loaded as reference data. */
    private static final Pattern LOOSE = Pattern.compile("^[A-Z0-9][A-Z0-9/.\\- ]{2,39}$");
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private VerificationFormats() {
    }

    /** @return the problem (a short field message, never the number), or empty when the shape is valid; {@code number} is already upper-cased and trimmed */
    static Optional<String> problem(String kind, String number, String state) {
        return switch (kind) {
            case "gstin" -> gstin(number, state);
            case "pan" -> PAN.matcher(number).matches() ? Optional.empty() : Optional.of("A PAN is 5 letters, 4 digits and a letter.");
            default -> LOOSE.matcher(number).matches() ? Optional.empty() : Optional.of("The number has 3 to 40 letters, digits, '/', '-', '.' or spaces.");
        };
    }

    private static Optional<String> gstin(String n, String state) {
        if (!GSTIN.matcher(n).matches() || n.charAt(14) != checkChar(n)) {
            return Optional.of("This GSTIN does not pass its check digit.");
        }
        if (state == null || !STATE_CODE.matcher(state).matches() || !n.startsWith(state)) {
            return Optional.of("The GST state code must be the first two digits of the GSTIN.");
        }
        return Optional.empty();
    }

    static char checkChar(String gstin) {
        int sum = 0;
        for (int i = 0; i < 14; i++) {
            int v = ALPHABET.indexOf(gstin.charAt(i)) * (i % 2 == 0 ? 1 : 2);
            sum += v / 36 + v % 36;
        }
        return ALPHABET.charAt((36 - sum % 36) % 36);
    }

    static String normal(String s) {
        return s == null ? null : s.strip().toUpperCase(Locale.ROOT);
    }
}
