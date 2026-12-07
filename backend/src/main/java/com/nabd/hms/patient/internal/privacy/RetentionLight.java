package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.organization.api.ComplianceLightProvider;
import org.springframework.stereotype.Component;

/** ADM-033: the retention light is the market default, read-only (PLT-049): green with the plain-words explanation that it cannot be shortened; amber while the market has no period. */
@Component
class RetentionLight implements ComplianceLightProvider {

    private final RetentionService retention;

    RetentionLight(RetentionService retention) {
        this.retention = retention;
    }

    static Light rule(String market, int classes) {
        return classes == 0
                ? new Light("retention", AMBER, "No retention periods are set for your market yet", "/compliance")
                : new Light("retention", GREEN, "Market default for " + market + ": " + classes + " kinds of record kept for the legal period. It is read-only and cannot be shortened", "/compliance");
    }

    @Override
    public String code() {
        return "retention";
    }

    @Override
    public String fixUrl() {
        return "/compliance";
    }

    @Override
    public Light light() {
        RetentionService.Overview o = retention.overview();
        return rule(o.market(), o.policies().size());
    }
}
