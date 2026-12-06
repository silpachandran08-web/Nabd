package com.nabd.hms.organization.privacy;

import com.nabd.hms.auth.api.BreakGlassBacklog;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.setup.SetupService;
import com.nabd.hms.organization.setup.dto.ConsentContactWriteRequest;
import com.nabd.hms.patient.api.PrivacyNotices;
import com.nabd.hms.patient.api.PrivacyRequests;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * IDC-025: the facility's grievance officer and the privacy metrics the compliance health card (ADM-033) reads. A facility is one
 * tenant (each clinic or hospital of a group is its own tenant); the officer is the setup consent contact, which the notice page prints.
 */
@Service
public class PrivacyService {

    /** The markets whose privacy law (DPDP India, PDPL Saudi Arabia) requires a named grievance contact. */
    static final Set<String> GRIEVANCE_REQUIRED = Set.of("IN", "SA");

    public record Metrics(double consentCoveragePct, int openDsr, int overdueDsr, int pendingBtgReviews, int noticeReackBacklog, boolean grievanceContactMissing) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenant;
    private final PrivacyNotices notices;
    private final PrivacyRequests requests;
    private final BreakGlassBacklog btg;
    private final SetupService setup;
    private final AuditService audit;
    private final ActorDirectory actors;

    PrivacyService(JdbcTemplate jdbc, TenantContext tenant, PrivacyNotices notices, PrivacyRequests requests, BreakGlassBacklog btg, SetupService setup,
                   AuditService audit, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.notices = notices;
        this.requests = requests;
        this.btg = btg;
        this.setup = setup;
        this.audit = audit;
        this.actors = actors;
    }

    /** True when the bound clinic's market needs a grievance officer and no name and email are saved. */
    boolean grievanceContactMissing() {
        return jdbc.queryForObject("SELECT region_code = ANY (?::text[]) AND (coalesce(btrim(consent_contact_name), '') = '' OR coalesce(btrim(consent_contact_email), '') = '') FROM tenants WHERE id = ?",
                Boolean.class, GRIEVANCE_REQUIRED.toArray(new String[0]), tenant.current());
    }

    private void requireFacility(UUID facilityId) {
        if (facilityId != null && !facilityId.equals(tenant.current())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "facility-not-found", "Facility not found", "No such facility.");
        }
    }

    @Transactional(readOnly = true)
    public Metrics metrics(UUID facilityId) {
        requireFacility(facilityId);
        PrivacyNotices.Stats s = notices.stats();
        PrivacyRequests.Health dsr = requests.health();
        double pct = s.patients() == 0 ? 100.0 : Math.round(s.consented() * 1000.0 / s.patients()) / 10.0; // no patients: nothing is uncovered
        return new Metrics(pct, dsr.open(), dsr.overdue(), btg.pendingReviews(), s.reackBacklog(), grievanceContactMissing());
    }

    /** Sets the officer. Idempotent: the same values give the same state. The audit row names the fields, not their values (no PII in the audit trail). */
    @Transactional
    public void setGrievanceContact(UUID staffId, String ip, UUID facilityId, ConsentContactWriteRequest req) {
        requireFacility(facilityId);
        UUID t = tenant.current();
        setup.updateConsentContact(t, staffId, req);
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElse(null);
        audit.record(t, "staff", staffId, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), ip, "organization.grievance_contact_set",
                "tenant", t, null, Map.of("fields", List.of("name", "email", "phone")));
    }
}
