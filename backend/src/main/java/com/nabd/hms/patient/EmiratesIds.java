package com.nabd.hms.patient;

import java.util.Optional;
import java.util.regex.Pattern;

/** ACC-036: Emirates ID number rules. 784-YYYY-NNNNNNN-C: 15 digits, the last is a Luhn check digit over the first 14. */
public final class EmiratesIds {

    private static final Pattern FORMAT = Pattern.compile("^784-?\\d{4}-?\\d{7}-?\\d$");

    private EmiratesIds() {
    }

    /** The 15 canonical digits when the number has the right shape and a correct check digit; empty otherwise. */
    public static Optional<String> normalise(String raw) {
        if (raw == null || !FORMAT.matcher(raw.strip()).matches()) {
            return Optional.empty();
        }
        String digits = raw.replaceAll("\\D", "");
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) { // Luhn: from the right, double every second digit
            int d = digits.charAt(digits.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        return sum % 10 == 0 ? Optional.of(digits) : Optional.empty();
    }
}
