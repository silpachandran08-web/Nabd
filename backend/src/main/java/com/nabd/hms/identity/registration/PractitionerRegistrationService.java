package com.nabd.hms.identity.registration;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.StaffPractitionerRefs;
import com.nabd.hms.identity.api.AbdmVerification;
import com.nabd.hms.identity.internal.IdentityPractitioners;
import com.nabd.hms.identity.link.LinkKeys;
import com.nabd.hms.identity.registration.PractitionerDtos.AddRequest;
import com.nabd.hms.identity.registration.PractitionerDtos.Added;
import com.nabd.hms.identity.registration.PractitionerDtos.BackfillResult;
import com.nabd.hms.identity.registration.PractitionerDtos.Linked;
import com.nabd.hms.identity.registration.PractitionerDtos.RegistrationView;
import com.nabd.hms.identity.registration.PractitionerDtos.StaffRegistrations;
import com.nabd.hms.identity.registration.PractitionerDtos.Verified;
import com.nabd.hms.identity.api.RegistrationReview;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * IDC-037: a doctor's council registrations are kept once per region in the identity plane and verified once, either against the registry
 * API (HPR, the only registry with one) or by a Nabd operator from an uploaded document. Every facility whose staff point at the same
 * Practitioner sees the verified state. A second facility may only join a registration somebody else already holds when the doctor's name
 * matches (keyed hash), otherwise the number is refused as already registered. NOT @Transactional: the registry call must not run in a
 * database transaction, so the tenant side (staff, audit, outbox) is {@link PractitionerTenantSide} and the identity plane commits on its own.
 * Registry numbers and names are never logged.
 */
@Service
public class PractitionerRegistrationService implements RegistrationReview {

    /** HPR answers are kept this long (NFR: registry calls cached 24 h, the key is the public registry id, no patient data). */
    static final Duration REGISTRY_CACHE = Duration.ofHours(24);
    private static final int QUEUE_LIMIT = 100;
    private static final int CACHE_MAX = 10_000;

    private final PractitionerTenantSide side;
    private final IdentityPractitioners idp;
    private final LinkKeys keys;
    private final AbdmVerification abdm;
    private final TenantScope tenantScope;
    private final Clock clock;
    private final Map<String, Instant> registryHits = new ConcurrentHashMap<>();

    PractitionerRegistrationService(PractitionerTenantSide side, IdentityPractitioners idp, LinkKeys keys, AbdmVerification abdm, TenantScope tenantScope,
                                    Clock clock) {
        this.side = side;
        this.idp = idp;
        this.keys = keys;
        this.abdm = abdm;
        this.tenantScope = tenantScope;
        this.clock = clock;
    }

    /** Gives a staff member her Practitioner (idempotent). A doctor may do it for herself; staff:edit for anyone. */
    public Linked link(UUID callerStaff, boolean admin, UUID staffId, String ip) {
        requireSelfOrAdmin(callerStaff, admin, staffId);
        PractitionerTenantSide.Ctx c = side.ctx();
        StaffPractitionerRefs.Holder h = side.staff(staffId);
        if (h.ref() != null) {
            return new Linked(staffId, UUID.fromString(h.ref()));
        }
        UUID id = idp.createPractitioner(c.region(), nameKey(c.region(), h.name()));
        side.link(staffId, id, callerStaff, ip, "identity.practitioner_linked");
        return new Linked(staffId, id);
    }

    public Added add(UUID callerStaff, boolean admin, UUID practitionerId, AddRequest req, String ip) {
        PractitionerTenantSide.Ctx c = side.ctx();
        List<StaffPractitionerRefs.Holder> holders = side.holdersOf(practitionerId.toString());
        if (holders.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!admin && holders.stream().noneMatch(h -> h.staffId().equals(callerStaff))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Not allowed", "Only the doctor herself or staff with edit rights may add a registration.");
        }
        if (req.validFrom() != null && req.validUntil() != null && req.validUntil().isBefore(req.validFrom())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-validity", "Invalid validity", "The registration ends before it starts.");
        }
        String number = req.number().strip();
        IdentityPractitioners.NewRegistration n = new IdentityPractitioners.NewRegistration(practitionerId, c.region(), req.registry(), number,
                req.specialty() == null ? null : req.specialty().strip(), req.validFrom(), req.validUntil(), req.documentRef(), c.tenant());
        try {
            UUID id = idp.insertRegistration(n);
            side.registrationAdded(callerStaff, ip, id, req.registry());
            return new Added(id, practitionerId, "pending");
        } catch (DuplicateKeyException e) {
            return join(c, callerStaff, ip, holders, practitionerId, req, number);
        }
    }

    /** The number is held already: the same doctor in another facility joins it, anybody else is refused. */
    private Added join(PractitionerTenantSide.Ctx c, UUID callerStaff, String ip, List<StaffPractitionerRefs.Holder> holders, UUID mine, AddRequest req, String number) {
        IdentityPractitioners.Registration held = idp.byNumber(c.region(), req.registry(), number)
                .orElseThrow(() -> exists());
        if (held.practitionerId().equals(mine)) {
            throw exists();
        }
        String mineKey = idp.nameKey(c.region(), mine).orElse(null);
        String heldKey = idp.nameKey(c.region(), held.practitionerId()).orElse(null);
        if (mineKey == null || !mineKey.equals(heldKey)) {
            throw exists();
        }
        side.relink(holders.stream().map(StaffPractitionerRefs.Holder::staffId).toList(), held.practitionerId(), callerStaff, ip);
        idp.deleteIfEmpty(c.region(), mine);
        return new Added(held.id(), held.practitionerId(), held.status());
    }

    private static ApiException exists() {
        return new ApiException(HttpStatus.CONFLICT, "registration-exists", "Registration exists", "This registration number is already registered.");
    }

    /** REGISTRY_API through a clinic user (HPR only). Idempotent: a verified registration answers with its first verification. */
    public Verified verifyViaRegistry(UUID callerStaff, String method, UUID registrationId, String ip) {
        if (!"REGISTRY_API".equals(method)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "operator-review-only", "Operator review only", "A document is reviewed by a Nabd operator, not by the clinic.");
        }
        PractitionerTenantSide.Ctx c = side.ctx();
        IdentityPractitioners.Registration reg = idp.byId(registrationId).filter(r -> r.region().equals(c.region())).orElseThrow(ApiException::notFound);
        if (side.holdersOf(reg.practitionerId().toString()).isEmpty()) {
            throw ApiException.notFound(); // another facility's doctor: indistinguishable from unknown
        }
        Verified done = alreadyDecided(reg);
        if (done != null) {
            return done;
        }
        if (!"HPR".equals(reg.registry())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "registry-mismatch", "No registry check", "This registry has no online check; upload the document for review.");
        }
        if (!registryKnows(reg.number())) { // remote call: outside every transaction
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "registry-mismatch", "Registration not found", "This number is not in the registry.");
        }
        Instant now = clock.instant();
        if (idp.markVerified(reg.id(), "REGISTRY_API", callerStaff, now, null)) {
            side.verifiedHere(idp.byId(registrationId).orElseThrow(), callerStaff, ip);
        }
        return alreadyDecided(idp.byId(registrationId).orElseThrow());
    }

    @Override
    public Decision verify(UUID operatorId, UUID registrationId, String note) {
        IdentityPractitioners.Registration reg = idp.byId(registrationId).orElseThrow(ApiException::notFound);
        Verified done = alreadyDecided(reg);
        if (done != null) {
            return decision(reg, false);
        }
        if (reg.documentRef() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "document-missing", "No document", "Nothing was uploaded for this registration.");
        }
        boolean changed = idp.markVerified(reg.id(), "DOCUMENT_REVIEW", operatorId, clock.instant(), note == null || note.isBlank() ? null : note.strip());
        IdentityPractitioners.Registration now = idp.byId(registrationId).orElseThrow();
        if (changed) {
            tenantScope.run(now.createdByTenant(), () -> side.publish(now.createdByTenant(), now)); // the facility that asked hears of it
        }
        return decision(now, changed);
    }

    @Override
    public List<Item> queue() {
        return idp.pendingWithDocument(QUEUE_LIMIT).stream().map(r -> new Item(r.id(), r.region(), r.registry(), r.number(), r.specialty(), r.validFrom(),
                r.validUntil(), r.documentRef(), r.createdAt())).toList();
    }

    private static Decision decision(IdentityPractitioners.Registration r, boolean changed) {
        return new Decision(r.id(), r.method(), r.verifiedAt(), r.createdByTenant(), r.registry(), changed);
    }

    /** Every staff member of this clinic with her registrations, as the staff screen shows them (verified state is the Practitioner's, whichever facility verified it). */
    public List<StaffRegistrations> staffRegistrations() {
        PractitionerTenantSide.Ctx c = side.ctx();
        List<StaffPractitionerRefs.Holder> holders = side.linked();
        var byPractitioner = idp.ofPractitioners(c.region(), holders.stream().map(h -> UUID.fromString(h.ref())).distinct().toList()).stream()
                .collect(Collectors.groupingBy(IdentityPractitioners.Registration::practitionerId));
        List<StaffRegistrations> out = new ArrayList<>();
        for (StaffPractitionerRefs.Holder h : holders) {
            UUID pid = UUID.fromString(h.ref());
            out.add(new StaffRegistrations(h.staffId(), pid, byPractitioner.getOrDefault(pid, List.of()).stream().map(r -> view(r, c)).toList()));
        }
        return out;
    }

    /** Creates a Practitioner for every staff member of this clinic with a number on the row; registrations stay pending for review. Dry run changes nothing. */
    public BackfillResult backfill(boolean dryRun, UUID callerStaff, String ip) {
        PractitionerTenantSide.Ctx c = side.ctx();
        int practitioners = 0;
        int registrations = 0;
        int skipped = 0;
        List<StaffPractitionerRefs.Unlinked> todo = side.unlinked();
        for (StaffPractitionerRefs.Unlinked u : todo) {
            if (dryRun) {
                practitioners++;
                registrations += (u.hprId() == null ? 0 : 1) + (u.professionalRegistrationNo() == null ? 0 : 1);
                continue;
            }
            int[] made = {0};
            UUID pid = idp.inTx(() -> {
                UUID id = idp.createPractitioner(c.region(), nameKey(c.region(), u.name()));
                made[0] += add(id, c, "HPR", u.hprId());
                made[0] += add(id, c, "UNSPECIFIED", u.professionalRegistrationNo());
                return id;
            });
            side.link(u.staffId(), pid, callerStaff, ip, "identity.practitioner_backfilled");
            practitioners++;
            registrations += made[0];
            skipped += (u.hprId() == null ? 0 : 1) + (u.professionalRegistrationNo() == null ? 0 : 1) - made[0];
        }
        return new BackfillResult(dryRun, todo.size(), practitioners, registrations, skipped);
    }

    /** One backfilled registration; a number held by somebody else already is skipped (it is that doctor's to claim through the normal flow). */
    private int add(UUID practitionerId, PractitionerTenantSide.Ctx c, String registry, String number) {
        if (number == null || number.isBlank()) {
            return 0;
        }
        if (!"UNSPECIFIED".equals(registry) && idp.byNumber(c.region(), registry, number.strip()).isPresent()) {
            return 0;
        }
        idp.insertRegistration(new IdentityPractitioners.NewRegistration(practitionerId, c.region(), registry, number.strip(), null, null, null, null, c.tenant()));
        return 1;
    }

    private boolean registryKnows(String number) {
        String key = number.toLowerCase(Locale.ROOT);
        Instant until = registryHits.get(key);
        Instant now = clock.instant();
        if (until != null && until.isAfter(now)) {
            return true;
        }
        if (!abdm.hprIdExists(number)) {
            return false;
        }
        if (registryHits.size() >= CACHE_MAX) {
            registryHits.clear();
        }
        registryHits.put(key, now.plus(REGISTRY_CACHE)); // only positive answers are kept: a number added to the registry later is found at once
        return true;
    }

    private static Verified alreadyDecided(IdentityPractitioners.Registration r) {
        if ("verified".equals(r.status())) {
            return new Verified(r.id(), r.method(), r.verifiedAt());
        }
        if ("rejected".equals(r.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "registration-rejected", "Registration rejected", "This registration was rejected.");
        }
        return null;
    }

    private static RegistrationView view(IdentityPractitioners.Registration r, PractitionerTenantSide.Ctx c) {
        String state = r.status();
        if ("verified".equals(state) && r.validUntil() != null && r.validUntil().isBefore(c.today())) {
            state = "expired";
        }
        String n = r.number();
        String hint = n.length() <= 4 ? n : "••••" + n.substring(n.length() - 4);
        return new RegistrationView(r.id(), r.registry(), hint, r.specialty(), r.validFrom(), r.validUntil(), state, r.method(), r.verifiedAt());
    }

    private String nameKey(String region, String name) {
        String normal = name == null ? "" : name.toLowerCase(Locale.ROOT).replaceFirst("^(dr|doctor)\\b[.\\s]*", "").replaceAll("[^\\p{L}\\p{N}]+", "");
        return keys.blind("PRACTITIONER_NAME", region, normal);
    }

    private static void requireSelfOrAdmin(UUID caller, boolean admin, UUID staffId) {
        if (!admin && !caller.equals(staffId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Not allowed", "Only the doctor herself or staff with edit rights may do this.");
        }
    }
}
