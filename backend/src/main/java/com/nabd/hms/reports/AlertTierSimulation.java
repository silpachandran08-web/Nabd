package com.nabd.hms.reports;

import java.util.List;
import java.util.Map;

/**
 * CLN-034: what a tier change would have done to a past window. Pure. The projection keeps the observed counts per (kind,
 * severity) and only moves them between tiers: an alert that becomes advisory no longer asks for a decision, so it leaves the
 * override rate; an alert that becomes interruptive adds to the interruptive load. Observed overrides are assumed to stay the
 * same under the new tier (shortcut: no behavioural response modelled; the CSO reads this as a projection, not a forecast).
 */
final class AlertTierSimulation {

    static final String INTERRUPTIVE = "interruptive";
    static final String ADVISORY = "advisory";

    private AlertTierSimulation() {
    }

    record Result(double interruptivePer20Rx, double overrideRate, long interruptive, long decisionAlerts, long rx) {
    }

    /** @param changes "kind:severity" -> new tier */
    static Result project(List<AlertAnalyticsRepository.Base> base, Map<String, String> changes, long rx) {
        long interruptive = 0;
        long shown = 0;
        long overridden = 0;
        for (AlertAnalyticsRepository.Base b : base) {
            String tier = changes.getOrDefault(b.kind() + ":" + b.severity(), b.tier());
            if (!ADVISORY.equals(tier)) {
                shown += b.shown();
                overridden += b.overridden();
            }
            if (INTERRUPTIVE.equals(tier)) {
                interruptive += b.shown();
            }
        }
        return new Result(rx == 0 ? 0 : round(interruptive * 20.0 / rx), shown == 0 ? 0 : round((double) overridden / shown), interruptive, shown, rx);
    }

    private static double round(double v) {
        return Math.round(v * 10000) / 10000.0;
    }
}
