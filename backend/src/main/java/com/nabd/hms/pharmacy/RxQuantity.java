package com.nabd.hms.pharmacy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PHL-014: the quantity a prescription line asks for, worked out from its sig: units per dose x doses per day x days ("1 tab BD x 5 days"
 * = 10). A proposal only, the pharmacist can change it, and the Rx gate still caps what is dispensed at the prescribed quantity.
 * shortcut: English abbreviations only (OD, BD, TDS, QID, HS, "twice a day", a 1-0-1 pattern); anything else gives no proposal, so the
 * line falls back to the prescribed quantity. Upgrade when the doctor app sends structured sigs.
 */
final class RxQuantity {

    private static final Pattern NUMBER = Pattern.compile("(\\d+(?:\\.\\d+)?)(?:\\s*/\\s*(\\d+))?");
    private static final Pattern DURATION = Pattern.compile("(\\d+)\\s*(day|d|week|wk|w|month|mo|m)?", Pattern.CASE_INSENSITIVE);

    private RxQuantity() {
    }

    /** @return units to dispense (rounded up), or null when the sig cannot be read (as needed, unknown wording, no duration) */
    static Integer propose(String dosage, String frequency, String duration, String sigPattern) {
        BigDecimal perDay = unitsPerDay(dosage, frequency, sigPattern);
        Integer days = days(duration);
        return perDay == null || days == null ? null : perDay.multiply(BigDecimal.valueOf(days)).setScale(0, RoundingMode.CEILING).intValueExact();
    }

    /** PHL-031: whole days a quantity lasts at the sig's daily dose (30 tablets at 1 a day = 30), or null when the dose cannot be read. */
    static Integer supplyDays(int qty, String dosage, String frequency, String sigPattern) {
        BigDecimal perDay = unitsPerDay(dosage, frequency, sigPattern);
        return perDay == null || qty <= 0 ? null : BigDecimal.valueOf(qty).divide(perDay, 0, RoundingMode.FLOOR).intValue();
    }

    private static BigDecimal unitsPerDay(String dosage, String frequency, String sigPattern) {
        if (sigPattern != null && sigPattern.matches("\\s*\\d+(\\.\\d+)?(\\s*-\\s*\\d+(\\.\\d+)?)+\\s*")) { // 1-0-1: units at each time of day
            BigDecimal sum = BigDecimal.ZERO;
            for (String p : sigPattern.split("-")) sum = sum.add(new BigDecimal(p.trim()));
            return sum.signum() > 0 ? sum : null;
        }
        BigDecimal dose = number(dosage);
        Integer times = timesPerDay(frequency);
        return dose == null || times == null ? null : dose.multiply(BigDecimal.valueOf(times));
    }

    private static BigDecimal number(String s) {
        if (s == null) return null;
        Matcher m = NUMBER.matcher(s);
        if (!m.find()) return null;
        BigDecimal n = new BigDecimal(m.group(1));
        if (m.group(2) != null) { // "1/2 tab"
            BigDecimal d = new BigDecimal(m.group(2));
            if (d.signum() == 0) return null;
            n = n.divide(d, 4, RoundingMode.HALF_UP);
        }
        return n.signum() > 0 ? n : null;
    }

    private static Integer timesPerDay(String f) {
        if (f == null) return null;
        String s = f.toLowerCase(Locale.ROOT).replace(".", "").trim();
        if (s.matches(".*\\b(sos|prn|as needed|if needed|when required)\\b.*")) return null;
        if (s.matches(".*\\b(qid|qds|four times|4 times|q6h)\\b.*")) return 4;
        if (s.matches(".*\\b(tds|tid|thrice|three times|3 times|q8h)\\b.*")) return 3;
        if (s.matches(".*\\b(bd|bid|bds|twice|two times|2 times|q12h)\\b.*")) return 2;
        if (s.matches(".*\\b(od|qd|hs|daily|once|nocte|at night|morning)\\b.*")) return 1;
        return null;
    }

    /** @return the duration of a sig in days ("5 days", "2 weeks"), or null when it cannot be read */
    static Integer days(String d) {
        if (d == null) return null;
        Matcher m = DURATION.matcher(d.trim());
        if (!m.find()) return null;
        int n = Integer.parseInt(m.group(1));
        String unit = m.group(2) == null ? "d" : m.group(2).toLowerCase(Locale.ROOT);
        int mult = unit.startsWith("w") ? 7 : unit.startsWith("m") ? 30 : 1;
        return n > 0 ? n * mult : null;
    }
}
