package com.nabd.hms.patient.notice;

import com.nabd.hms.organization.api.ComplianceLightProvider;
import com.nabd.hms.patient.api.PrivacyNotices;
import org.springframework.stereotype.Component;

/** ADM-033: consent coverage = the share of patients whose latest data-processing consent is on the CURRENT notice version (IDC-025 stats). >= 95 green, 80 to under 95 amber, under 80 red. */
@Component
class ConsentCoverageLight implements ComplianceLightProvider {

    private final NoticeService notices;

    ConsentCoverageLight(NoticeService notices) {
        this.notices = notices;
    }

    /** The pure rule: no patients means nothing is uncovered. */
    static Light rule(int patients, int consented, int reackBacklog) {
        double pct = patients == 0 ? 100.0 : Math.round(Math.max(0, consented - reackBacklog) * 1000.0 / patients) / 10.0;
        String status = pct >= 95 ? GREEN : pct >= 80 ? AMBER : RED;
        return new Light("consent_coverage", status, pct + "% of patients have the current privacy notice", "/setup/privacy");
    }

    @Override
    public String code() {
        return "consent_coverage";
    }

    @Override
    public String fixUrl() {
        return "/setup/privacy";
    }

    @Override
    public Light light() {
        PrivacyNotices.Stats s = notices.stats();
        return rule(s.patients(), s.consented(), s.reackBacklog());
    }
}
