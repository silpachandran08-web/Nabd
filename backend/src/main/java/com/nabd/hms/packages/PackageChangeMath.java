package com.nabd.hms.packages;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/** FIN-029: pure money rules of a package change. Minor units throughout. */
final class PackageChangeMath {

    private PackageChangeMath() {
    }

    record Credit(long taxableMinor, long taxMinor) {
        long totalMinor() {
            return taxableMinor + taxMinor;
        }
    }

    /**
     * The credit the new invoice can use: all of it when the new total is at least the credit (upgrade), else the new total
     * (downgrade); the rest goes back through the refund flow.
     */
    static long applied(long creditMinor, long newTotalMinor) {
        return Math.min(creditMinor, newTotalMinor);
    }

    /** The per-line credit scaled down to {@code appliedMinor} (pro rata on each line's total, tax rounded half-up, remainder on the last line). Sums to exactly appliedMinor. */
    static List<Credit> scale(List<Credit> lines, long appliedMinor) {
        long total = lines.stream().mapToLong(Credit::totalMinor).sum();
        if (appliedMinor >= total) {
            return lines;
        }
        long[] part = PackageSplit.allocate(appliedMinor, lines.stream().mapToLong(Credit::totalMinor).toArray());
        List<Credit> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Credit c = lines.get(i);
            long tax = c.totalMinor() == 0 ? 0 : BigDecimal.valueOf(c.taxMinor()).multiply(BigDecimal.valueOf(part[i]))
                    .divide(BigDecimal.valueOf(c.totalMinor()), 0, RoundingMode.HALF_UP).longValueExact();
            tax = Math.min(tax, part[i]);
            out.add(new Credit(part[i] - tax, tax));
        }
        return out;
    }
}
