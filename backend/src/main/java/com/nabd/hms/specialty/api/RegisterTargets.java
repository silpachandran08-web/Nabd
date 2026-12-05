package com.nabd.hms.specialty.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * CLN-046: the chronic registers' out-of-range rules and the glucose unit conversion, pure so the vitals save, the trend endpoint and the register
 * list all flag the same way. A target is a clinic-configured number (register_definitions.targets, set by the CSO): nothing is built in, a key that
 * is not configured is never flagged. Shape: bp {systolicMin,systolicMax,diastolicMin,diastolicMax}; glucose {fasting|random|post_prandial:{min,max}}
 * in mg/dL; hba1c {min,max} in percent.
 */
public final class RegisterTargets {

    /** 1 mmol/L of glucose = 18.016 mg/dL (molar mass 180.16 g/mol); mg/dL to mmol/L is rounded to 2 decimals, the other way is exact. */
    public static final BigDecimal MG_DL_PER_MMOL_L = new BigDecimal("18.016");

    private RegisterTargets() {
    }

    public static BigDecimal toMgDl(BigDecimal value, String unit) {
        return value == null || !"mmol_l".equals(unit) ? value : value.multiply(MG_DL_PER_MMOL_L);
    }

    public static BigDecimal fromMgDl(BigDecimal mgDl, String unit) {
        return mgDl == null || !"mmol_l".equals(unit) ? mgDl : mgDl.divide(MG_DL_PER_MMOL_L, 2, RoundingMode.HALF_UP);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> targets, String key) {
        return targets != null && targets.get(key) instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static BigDecimal num(Map<String, Object> m, String key) {
        return m != null && m.get(key) instanceof Number n ? new BigDecimal(n.toString()) : null;
    }

    private static boolean outside(BigDecimal v, BigDecimal min, BigDecimal max) {
        return v != null && ((min != null && v.compareTo(min) < 0) || (max != null && v.compareTo(max) > 0));
    }

    public static boolean bpOut(Map<String, Object> targets, Integer systolic, Integer diastolic) {
        Map<String, Object> bp = section(targets, "bp");
        return bp != null && (outside(systolic == null ? null : BigDecimal.valueOf(systolic), num(bp, "systolicMin"), num(bp, "systolicMax"))
                || outside(diastolic == null ? null : BigDecimal.valueOf(diastolic), num(bp, "diastolicMin"), num(bp, "diastolicMax")));
    }

    /** No context: compare with the widest configured band (never flags a value in range for every context, never hides one outside all). */
    public static boolean glucoseOut(Map<String, Object> targets, BigDecimal mgDl, String context) {
        if (context != null) {
            Map<String, Object> g = section(targets, "glucose");
            Map<String, Object> band = g == null ? null : section(g, context);
            return band != null && outside(mgDl, num(band, "min"), num(band, "max"));
        }
        Map<String, Object> glucose = section(targets, "glucose");
        BigDecimal lo = null, hi = null;
        for (Object o : glucose == null ? List.of() : glucose.values()) {
            if (!(o instanceof Map<?, ?>)) {
                continue;
            }
            @SuppressWarnings("unchecked") Map<String, Object> b = (Map<String, Object>) o;
            BigDecimal mn = num(b, "min"), mx = num(b, "max");
            lo = mn == null ? lo : lo == null || mn.compareTo(lo) < 0 ? mn : lo;
            hi = mx == null ? hi : hi == null || mx.compareTo(hi) > 0 ? mx : hi;
        }
        return (lo != null || hi != null) && outside(mgDl, lo, hi);
    }

    public static boolean hba1cOut(Map<String, Object> targets, BigDecimal percent) {
        Map<String, Object> band = section(targets, "hba1c");
        return band != null && outside(percent, num(band, "min"), num(band, "max"));
    }

    /** Flag texts for a vitals row (values as stored: glucose in its own unit). */
    public static List<String> flags(Map<String, Object> targets, Integer systolic, Integer diastolic, BigDecimal glucose, String unit, String context) {
        List<String> flags = new ArrayList<>();
        if (bpOut(targets, systolic, diastolic)) {
            flags.add("BP " + systolic + "/" + diastolic + " outside the register target");
        }
        if (glucoseOut(targets, toMgDl(glucose, unit), context)) {
            flags.add("Glucose " + glucose.stripTrailingZeros().toPlainString() + " " + ("mmol_l".equals(unit) ? "mmol/L" : "mg/dL") + (context == null ? "" : " (" + context + ")") + " outside the register target");
        }
        return flags;
    }
}
