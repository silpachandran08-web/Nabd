package com.nabd.hms.identity.registration;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.iam.api.StaffPractitionerRefs;
import com.nabd.hms.identity.internal.IdentityPractitioners;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-037: everything the registration flow does in the caller's TENANT transaction (staff rows, audit, outbox, the licence register), kept
 * apart from {@link PractitionerRegistrationService} so the registry call and the identity-plane writes never run inside it.
 */
@Service
@Transactional
class PractitionerTenantSide {

    record Ctx(UUID tenant, String region, LocalDate today) {
    }

    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final StaffPractitionerRefs staff;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final PractitionerLicenceSync licences;

    PractitionerTenantSide(TenantContext tenantContext, ClinicClock clock, StaffPractitionerRefs staff, ActorDirectory actors, AuditService audit,
                           EventPublisher events, PractitionerLicenceSync licences) {
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.staff = staff;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.licences = licences;
    }

    Ctx ctx() {
        UUID tenant = tenantContext.current();
        String region = clock.region(tenant);
        if (region == null) {
            throw ApiException.notFound();
        }
        return new Ctx(tenant, region, clock.today(tenant));
    }

    StaffPractitionerRefs.Holder staff(UUID staffId) {
        return staff.find(staffId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "staff-not-found", "Staff not found", "Staff not found"));
    }

    /** The staff of this clinic that point at the Practitioner (empty when none: the Practitioner is not this clinic's to touch). */
    List<StaffPractitionerRefs.Holder> holdersOf(String practitionerId) {
        return staff.linked().stream().filter(h -> practitionerId.equals(h.ref())).toList();
    }

    List<StaffPractitionerRefs.Holder> linked() {
        return staff.linked();
    }

    List<StaffPractitionerRefs.Unlinked> unlinked() {
        return staff.unlinkedWithNumbers();
    }

    void link(UUID staffId, UUID practitionerId, UUID actorId, String ip, String action) {
        if (!staff.link(staffId, practitionerId.toString())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "staff-not-found", "Staff not found", "Staff not found");
        }
        record(actorId, ip, action, "staff", staffId, Map.of("practitionerLinked", true));
    }

    /** Re-points every holder in this clinic from the Practitioner it created to the one that already holds the registration. */
    void relink(List<UUID> staffIds, UUID practitionerId, UUID actorId, String ip) {
        for (UUID id : staffIds) {
            link(id, practitionerId, actorId, ip, "identity.practitioner_joined");
        }
    }

    void registrationAdded(UUID actorId, String ip, UUID registrationId, String registry) {
        record(actorId, ip, "identity.registration_added", "practitioner_registration", registrationId, Map.of("registry", registry));
    }

    /** A registration became verified (by the registry API through a clinic user): audit, the outbox event, and the clinic's register at once. */
    void verifiedHere(IdentityPractitioners.Registration reg, UUID actorId, String ip) {
        record(actorId, ip, "identity.registration_verified", "practitioner_registration", reg.id(), Map.of("registry", reg.registry(), "method", "REGISTRY_API"));
        publish(tenantContext.current(), reg);
        licences.sync();
    }

    /** The outbox event of a verification, in the clinic that asked for it (an operator's review has no clinic of its own). */
    void publish(UUID tenant, IdentityPractitioners.Registration reg) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("region", reg.region());
        data.put("practitionerId", reg.practitionerId());
        data.put("registry", reg.registry());
        data.put("validUntil", reg.validUntil() == null ? null : reg.validUntil().toString());
        events.publish(tenant, DomainEventType.IDENTITY_REGISTRATION_VERIFIED, reg.id(), data);
    }

    private void record(UUID actorId, String ip, String action, String entity, UUID entityId, Map<String, Object> after) {
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor a = actors.findActor(tenant, actorId).orElse(null);
        audit.record(tenant, "staff", actorId, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), ip, action, entity, entityId, null, after);
    }
}
