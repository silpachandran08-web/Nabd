package com.nabd.hms.platform.incident;

import java.time.Duration;
import java.time.Instant;

/**
 * PLT-051: the regulator clocks of an incident case. They start at detection (not at declaration). India: CERT-In report within 6 h,
 * Data Protection Board within 72 h (DPDP). KSA / UAE / Qatar have no clock yet: their rules arrive with their cells (DECISIONS_PENDING).
 * A clock turns red once 75% of its window has gone.
 */
final class IncidentClocks {

    static final Duration CERT_IN = Duration.ofHours(6);
    static final Duration DPDP_BOARD = Duration.ofHours(72);
    static final String KEY_CERT_IN = "cert_in";
    static final String KEY_DPDP = "dpdp_board";

    private IncidentClocks() {
    }

    /** Clock key to its due time for a market; empty for a market with no clock yet. */
    static java.util.Map<String, Instant> forRegion(String region, Instant detectedAt) {
        return "IN".equals(region)
                ? java.util.Map.of(KEY_CERT_IN, detectedAt.plus(CERT_IN), KEY_DPDP, detectedAt.plus(DPDP_BOARD))
                : java.util.Map.of();
    }

    /** running | red (75% elapsed or more) | overdue | met | met_late. */
    static String state(Instant detectedAt, Instant dueAt, Instant now, Instant metAt) {
        if (metAt != null) {
            return metAt.isAfter(dueAt) ? "met_late" : "met";
        }
        if (!now.isBefore(dueAt)) {
            return "overdue";
        }
        long total = Duration.between(detectedAt, dueAt).toMillis();
        long elapsed = Duration.between(detectedAt, now).toMillis();
        return elapsed * 4 >= total * 3 ? "red" : "running";
    }
}
