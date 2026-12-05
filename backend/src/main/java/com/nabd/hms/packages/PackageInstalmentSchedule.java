package com.nabd.hms.packages;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** FIN-026: the instalment schedule. Equal parts in minor units, the remainder on the first; day 0, then every intervalDays. */
final class PackageInstalmentSchedule {

    static final int MIN = 2;
    static final int MAX = 4;
    static final int DEFAULT_INTERVAL_DAYS = 30; // the story's own example (day 0/30/60/90); the clinic-level default is a pending decision

    record Part(int seq, LocalDate dueOn, long amountMinor) {
    }

    private PackageInstalmentSchedule() {
    }

    static List<Part> of(long totalMinor, int count, int intervalDays, LocalDate saleDate) {
        if (count < MIN || count > MAX || intervalDays < 1 || totalMinor < count) {
            throw new IllegalArgumentException("instalments must be 2..4, interval at least 1 day, each part at least one minor unit");
        }
        long each = totalMinor / count;
        long remainder = totalMinor - each * count;
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            parts.add(new Part(i + 1, saleDate.plusDays((long) i * intervalDays), i == 0 ? each + remainder : each));
        }
        return parts;
    }
}
