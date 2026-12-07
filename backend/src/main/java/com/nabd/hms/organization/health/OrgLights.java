package com.nabd.hms.organization.health;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.organization.api.ComplianceLightProvider;
import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.organization.dpa.DpaService;
import com.nabd.hms.organization.dpa.dto.DpaStatusResponse;
import com.nabd.hms.organization.setup.SetupService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.nabd.hms.organization.api.ComplianceLightProvider.AMBER;
import static com.nabd.hms.organization.api.ComplianceLightProvider.GREEN;
import static com.nabd.hms.organization.api.ComplianceLightProvider.RED;
import static com.nabd.hms.organization.api.ComplianceLightProvider.UNKNOWN;

/** ADM-033: the lights whose data organization owns: licences (ADM-032), tax registration, DPA (ADM-002), data residency (region pin) and the breach drill (not built). */
final class OrgLights {

    private OrgLights() {
    }

    /** The pure rule of the licences light (public to the tests, no database): red when any licence expired or expires within 7 days, amber within 30 days or none registered. */
    static Light licences(int total, int expired, int within7, int within30) {
        int soon30 = within30 - within7;
        List<String> parts = new ArrayList<>();
        if (expired > 0) parts.add(expired + " expired");
        if (within7 > 0) parts.add(within7 + " expiring within 7 days");
        if (soon30 > 0) parts.add(soon30 + " expiring within 30 days");
        String status = expired > 0 || within7 > 0 ? RED : soon30 > 0 || total == 0 ? AMBER : GREEN;
        String summary = total == 0 ? "No licences registered yet" : parts.isEmpty() ? "All " + total + " licences are current" : String.join(", ", parts);
        return new Light("licences", status, summary, "/setup/licences");
    }

    @Component
    static class LicenceLight implements ComplianceLightProvider {
        private final SetupService setup;
        private final TenantContext tenant;

        LicenceLight(SetupService setup, TenantContext tenant) {
            this.setup = setup;
            this.tenant = tenant;
        }

        public String code() { return "licences"; }
        public String fixUrl() { return "/setup/licences"; }

        public Light light() {
            int[] c = setup.licenceExpiry(tenant.current());
            return licences(c[0], c[1], c[2], c[3]);
        }
    }

    @Component
    static class TaxLight implements ComplianceLightProvider {
        private final JdbcTemplate jdbc;
        private final TenantContext tenant;
        private final RegionRules regions;

        TaxLight(JdbcTemplate jdbc, TenantContext tenant, RegionRules regions) {
            this.jdbc = jdbc;
            this.tenant = tenant;
            this.regions = regions;
        }

        public String code() { return "tax_registration"; }
        public String fixUrl() { return "/setup/profile"; }

        /** Reads regions at each call (not through the 5-minute RegionRules snapshot) so a due date the market's owner sets shows at once. */
        public Light light() {
            Map<String, Object> r = jdbc.queryForMap("SELECT t.tax_id, t.region_code, g.einvoice_scheme, g.einvoice_onboarding_due FROM tenants t JOIN regions g ON g.code = t.region_code WHERE t.id = ?", tenant.current());
            String label = "GST".equals(regions.region(String.valueOf(r.get("region_code")).trim()).taxRegime()) ? "GSTIN" : "VAT registration number";
            if (r.get("tax_id") == null || r.get("tax_id").toString().isBlank()) {
                return new Light(code(), RED, "No " + label + " on file: add it before the first tax invoice", fixUrl());
            }
            if (r.get("einvoice_scheme") != null) { // the market asks for an e-invoicing onboarding; nothing in Core records that it was done (ADM-011 shortcut)
                Object due = r.get("einvoice_onboarding_due");
                String when = due == null ? "" : ", due " + (due instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(due.toString()));
                return new Light(code(), AMBER, r.get("einvoice_scheme") + " phase-2 onboarding is not done yet" + when, fixUrl());
            }
            return new Light(code(), GREEN, label + " on file", fixUrl());
        }
    }

    @Component
    static class DpaLight implements ComplianceLightProvider {
        private final DpaService dpa;

        DpaLight(DpaService dpa) {
            this.dpa = dpa;
        }

        public String code() { return "dpa"; }
        public String fixUrl() { return "/overview"; }

        public Light light() {
            DpaStatusResponse s = dpa.status();
            if (s.accepted() == null) {
                return new Light(code(), RED, "The data processing agreement is not signed: the clinic stays on demo data", fixUrl());
            }
            if (s.reacceptDueBy() != null) {
                return new Light(code(), AMBER, "A newer agreement must be accepted by " + s.reacceptDueBy().toString().substring(0, 10), fixUrl());
            }
            return new Light(code(), GREEN, "Agreement " + s.accepted().version() + " accepted on " + s.accepted().at().toString().substring(0, 10), fixUrl());
        }
    }

    @Component
    static class ResidencyLight implements ComplianceLightProvider {
        private final ClinicClock clock;
        private final TenantContext tenant;
        private final RegionRules regions;

        ResidencyLight(ClinicClock clock, TenantContext tenant, RegionRules regions) {
            this.clock = clock;
            this.tenant = tenant;
            this.regions = regions;
        }

        public String code() { return "data_residency"; }
        public String fixUrl() { return "/compliance"; }

        public Light light() {
            RegionRules.Region r = regions.region(clock.region(tenant.current()));
            // Opus #4: no per-cell residency attestation exists yet (hosting is Render/Neon), so never claim GREEN; wording is decision IN2-O9
            return new Light(code(), UNKNOWN, "Your clinic is set up for " + r.name() + " and the market cannot be changed. Where the data is stored has not been verified yet", fixUrl());
        }
    }

    /** PLT-051 (the platform's breach-drill record) is not built: there is nothing to read, so the light says so instead of guessing. */
    @Component
    static class BreachDrillLight implements ComplianceLightProvider {
        public String code() { return "breach_drill"; }
        public String fixUrl() { return "/compliance"; }

        public Light light() {
            return new Light(code(), UNKNOWN, "Breach drills are not recorded yet", fixUrl());
        }
    }
}
