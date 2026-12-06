package com.nabd.hms.identity.registration;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.StaffPractitionerRefs;
import com.nabd.hms.identity.internal.IdentityPractitioners;
import com.nabd.hms.organization.api.LicenceSource;
import com.nabd.hms.organization.api.StaffLicences;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * IDC-037: verified registrations (verified once, in any facility, by the registry or by an operator) enter the clinic's licence register
 * as the doctor's clinician entry, which is what the ADM-032 lifecycle alerts the owner on and hides the doctor from booking on. Runs before
 * every lifecycle pass of the clinic and right after a verification. Idempotent. A registration with no end date is not a licence with an
 * expiry, so it adds nothing.
 */
@Component
class PractitionerLicenceSync implements LicenceSource {

    private final StaffPractitionerRefs staff;
    private final IdentityPractitioners practitioners;
    private final StaffLicences licences;
    private final TenantContext tenantContext;
    private final ClinicClock clock;

    PractitionerLicenceSync(StaffPractitionerRefs staff, IdentityPractitioners practitioners, StaffLicences licences, TenantContext tenantContext,
                            ClinicClock clock) {
        this.staff = staff;
        this.practitioners = practitioners;
        this.licences = licences;
        this.tenantContext = tenantContext;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void sync() {
        List<StaffPractitionerRefs.Holder> holders = staff.linked();
        if (holders.isEmpty()) {
            return;
        }
        String region = clock.region(tenantContext.current());
        if (region == null) {
            return;
        }
        List<UUID> ids = holders.stream().map(h -> UUID.fromString(h.ref())).distinct().toList();
        Map<UUID, List<IdentityPractitioners.Registration>> byPractitioner = practitioners.ofPractitioners(region, ids).stream()
                .collect(Collectors.groupingBy(IdentityPractitioners.Registration::practitionerId));
        for (StaffPractitionerRefs.Holder h : holders) {
            for (IdentityPractitioners.Registration r : byPractitioner.getOrDefault(UUID.fromString(h.ref()), List.of())) {
                if ("verified".equals(r.status()) && r.validUntil() != null) {
                    licences.syncClinicianRegistration(h.staffId(), h.name(), r.number(), r.registry(), r.validUntil());
                }
            }
        }
    }
}
