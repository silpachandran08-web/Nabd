package com.nabd.hms.consent;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.Jcs;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.consent.internal.ConsentSigner;
import com.nabd.hms.consent.internal.ConsentStore;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * IDC-040: the consent artefact lifecycle. The state machine, the chain and the privileges are in the consent plane (db/consent/migrations V2);
 * this service builds the canonical body, hashes it and signs it (ConsentSigner), checks that the caller's facility is a party, audits
 * every change in the tenant plane and publishes the three events. The consent plane and the tenant plane are two databases: the artefact change
 * commits first, the audit row and the outbox event follow in the caller's transaction (a crash between them loses the audit row, never the
 * artefact; shortcut: no cross-database outbox, upgrade if a consumer needs exactly-once from the artefact itself).
 * Which purposes and categories exist is a product and legal decision this layer does not make: both are opaque tokens.
 */
@Component
@Transactional
public class ConsentArtefactService implements ConsentArtefacts {

    static final Pattern TOKEN = Pattern.compile("^[a-z0-9_.-]{1,40}$");
    static final Pattern PURPOSE = Pattern.compile("^[a-z0-9_.-]{1,64}$");
    static final Pattern CHANNEL = Pattern.compile("^[A-Z][A-Z_]{1,19}$");
    static final int MAX_CATEGORIES = 30;
    static final Duration CAP = Duration.ofDays(180);
    private static final JsonMapper JSON = new JsonMapper();

    private final ConsentStore store;
    private final ConsentSigner signer;
    private final ClinicClock clock;
    private final TenantContext tenantContext;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;

    ConsentArtefactService(ConsentStore store, ConsentSigner signer, ClinicClock clock, TenantContext tenantContext, AuditService audit, EventPublisher events,
                   ActorDirectory actors) {
        this.store = store;
        this.signer = signer;
        this.clock = clock;
        this.tenantContext = tenantContext;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
    }

    @Override
    public Created request(UUID staffId, RequestCmd c) {
        UUID tenant = tenantContext.current();
        Instant now = clock.now().truncatedTo(ChronoUnit.SECONDS);
        String region = clock.region(tenant);
        if (c == null || c.personId() == null || c.providingTenantId() == null || c.purposeCode() == null || !PURPOSE.matcher(c.purposeCode()).matches()) {
            throw bad("invalid-consent", "A person, a providing facility and a purpose are required.");
        }
        if (region == null || !region.equals(clock.region(c.providingTenantId()))) {
            throw bad("cross-region-forbidden", "The providing facility must be in the same region.");
        }
        List<String> categories = categories(c.categories());
        Instant validUntil = c.validUntil() == null ? null : c.validUntil().truncatedTo(ChronoUnit.SECONDS);
        if (validUntil == null || !validUntil.isAfter(now) || validUntil.isAfter(now.plus(CAP))) {
            throw bad("validity-out-of-range", "A consent is valid for at most 180 days from now.");
        }
        String storage = c.storageMode() == null ? "VIEW" : c.storageMode();
        if (!storage.equals("VIEW") && !storage.equals("STORE")) throw bad("invalid-consent", "storageMode is VIEW or STORE.");
        Instant erase = c.dataEraseAt() == null ? null : c.dataEraseAt().truncatedTo(ChronoUnit.SECONDS);
        if (storage.equals("STORE") && erase == null) throw bad("erase-date-required", "A stored copy needs the date it is erased.");
        Instant review = c.reviewDueAt() == null ? null : c.reviewDueAt().truncatedTo(ChronoUnit.SECONDS);
        if (c.breakGlass() && (review == null || !review.isAfter(now))) throw bad("review-date-required", "A break-the-glass access needs a future review date.");
        if (c.maxAccessCount() != null && c.maxAccessCount() < 1) throw bad("invalid-consent", "maxAccessCount must be at least 1.");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revision", 1);
        body.put("region", region);
        body.put("personId", c.personId().toString());
        body.put("requestingTenantId", tenant.toString());
        body.put("providingTenantId", c.providingTenantId().toString());
        body.put("purpose", c.purposeCode());
        body.put("categories", categories);
        body.put("validUntil", validUntil.toString());
        body.put("storageMode", storage);
        body.put("dataEraseAt", erase == null ? null : erase.toString());
        body.put("maxAccessCount", c.maxAccessCount());
        body.put("breakGlass", c.breakGlass());
        body.put("reviewDueAt", review == null ? null : review.toString());
        String hash = ConsentSigner.hashOf(body);
        ConsentStore.Created created = store.request(tenant, new ConsentStore.NewArtefact(region, c.personId(), tenant, c.providingTenantId(), c.purposeCode(),
                categories, validUntil, c.breakGlass(), review, storage, erase, c.maxAccessCount(), staffId, Jcs.canonical(body), hash, now));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("region", region);
        data.put("artefactId", created.id());
        data.put("publicRef", created.publicRef());
        data.put("personId", c.personId());
        data.put("requestingTenantId", tenant);
        data.put("providingTenantId", c.providingTenantId());
        events.publish(tenant, DomainEventType.CONSENT_ARTEFACT_REQUESTED, created.id(), data);
        auditStaff(tenant, staffId, "consent.artefact.requested", created.id(), Map.of("publicRef", created.publicRef(), "bodyHash", hash, "categories", categories));
        return new Created(created.id(), created.publicRef(), hash);
    }

    @Override
    public Mirrored mirrorExternal(MirrorCmd c) {
        UUID tenant = tenantContext.current();
        Instant now = clock.now().truncatedTo(ChronoUnit.SECONDS);
        String region = clock.region(tenant);
        if (c == null || c.personId() == null || c.externalRef() == null || c.externalRef().isBlank() || c.externalRef().length() > 100 || c.scopeJson() == null
                || c.purposeCode() == null || !PURPOSE.matcher(c.purposeCode()).matches() || region == null) {
            throw bad("invalid-consent", "A person, the ABDM consent id, a purpose and its scope are required.");
        }
        List<String> categories = categories(c.categories());
        Instant validUntil = c.validUntil() == null ? null : c.validUntil().truncatedTo(ChronoUnit.SECONDS);
        if (validUntil == null || !validUntil.isAfter(now)) throw bad("validity-out-of-range", "The consent has already expired.");
        Instant cap = now.plus(CAP);
        if (validUntil.isAfter(cap)) validUntil = cap; // narrowing only: the mirror lapses earlier than ABDM's expiry, never later
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revision", 1);
        body.put("region", region);
        body.put("personId", c.personId().toString());
        body.put("requestingTenantId", tenant.toString());
        body.put("providingTenantId", tenant.toString());
        body.put("purpose", c.purposeCode());
        body.put("categories", categories);
        body.put("validUntil", validUntil.toString());
        body.put("storageMode", "VIEW");
        body.put("source", "ABDM");
        body.put("externalRef", c.externalRef());
        body.put("scope", JSON.readValue(c.scopeJson(), Map.class));
        String hash = ConsentSigner.hashOf(body);
        ConsentStore.Mirrored m = store.mirrorExternal(tenant, region, c.personId(), c.externalRef(), c.purposeCode(), categories, validUntil, c.scopeJson(), Jcs.canonical(body), hash, now);
        if (m.created()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("region", region);
            data.put("artefactId", m.id());
            data.put("externalRef", c.externalRef());
            data.put("source", "ABDM");
            events.publish(tenant, DomainEventType.CONSENT_ARTEFACT_MIRRORED, m.id(), data);
            auditStaff(tenant, null, "consent.artefact.mirrored", m.id(), Map.of("publicRef", m.publicRef(), "bodyHash", hash, "categories", categories));
        }
        return new Mirrored(m.id(), m.publicRef(), hash, m.created());
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Optional<External> externalOf(String externalRef) {
        return store.findExternal(tenantContext.current(), externalRef).map(e -> new External(e.id(), e.publicRef(), e.personId(), e.status(), e.categories(), e.validUntil(),
                e.bodyHash(), e.scopeJson()));
    }

    @Override
    public String closeExternal(UUID id, String status) {
        UUID tenant = tenantContext.current();
        party(tenant, id);
        String result = store.closeExternal(tenant, id, status, clock.now());
        audit.record(tenant, "system", null, "ABDM", "System", null, "consent.artefact." + status.toLowerCase(java.util.Locale.ROOT), "consent_artefact", id, null, Map.of("source", "ABDM"));
        return result;
    }

    @Override
    public String approve(UUID id, String capacity, UUID approverRef, String channel, String bodyHash) {
        UUID tenant = tenantContext.current();
        ConsentStore.Row r = party(tenant, id);
        capacity(capacity, r, tenant);
        if (approverRef == null || channel == null || !CHANNEL.matcher(channel).matches() || bodyHash == null) throw bad("invalid-approval", "An approver, a channel and the body hash are required.");
        String status = store.approve(tenant, id, capacity, approverRef, channel, bodyHash, clock.now());
        audit(tenant, capacity, approverRef, "consent.artefact.approved", id, Map.of("capacity", capacity, "status", status, "bodyHash", bodyHash));
        return status;
    }

    @Override
    public String deny(UUID id, String capacity, UUID approverRef, String channel) {
        UUID tenant = tenantContext.current();
        ConsentStore.Row r = party(tenant, id);
        capacity(capacity, r, tenant);
        if (approverRef == null || channel == null || !CHANNEL.matcher(channel).matches()) throw bad("invalid-approval", "An approver and a channel are required.");
        String status = store.deny(tenant, id, capacity, approverRef, channel, clock.now());
        audit(tenant, capacity, approverRef, "consent.artefact.denied", id, Map.of("capacity", capacity));
        return status;
    }

    @Override
    public String cancel(UUID id, UUID staffId) {
        UUID tenant = tenantContext.current();
        ConsentStore.Row r = party(tenant, id);
        if (!r.requestingTenantId().equals(tenant)) throw ApiException.notFound(); // only the requesting facility withdraws its request
        String status = store.cancel(tenant, id, staffId, clock.now());
        auditStaff(tenant, staffId, "consent.artefact.cancelled", id, Map.of("publicRef", r.publicRef()));
        return status;
    }

    @Override
    public String narrow(UUID id, UUID staffId, List<String> requested) {
        UUID tenant = tenantContext.current();
        ConsentStore.Row r = party(tenant, id);
        if (!r.providingTenantId().equals(tenant)) throw ApiException.notFound(); // the facility holding the record narrows what it releases
        List<String> categories = categories(requested);
        Map<String, Object> body = bodyOf(r);
        body.put("categories", categories);
        body.put("revision", ((Number) body.get("revision")).intValue() + 1);
        String hash = ConsentSigner.hashOf(body);
        ConsentSigner.Signed signed = "ACTIVE".equals(r.status()) ? signer.sign(body) : null;
        store.narrow(tenant, id, categories, staffId, Jcs.canonical(body), hash, signed == null ? null : signed.jws(), signed == null ? null : signed.kid(), clock.now());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("region", r.region());
        data.put("artefactId", id);
        data.put("categories", categories);
        events.publish(tenant, DomainEventType.CONSENT_ARTEFACT_NARROWED, id, data);
        auditStaff(tenant, staffId, "consent.artefact.narrowed", id, Map.of("from", r.categories(), "to", categories, "bodyHash", hash));
        return hash;
    }

    @Override
    public Activated activate(UUID id) {
        UUID tenant = tenantContext.current();
        ConsentStore.Row r = party(tenant, id);
        Map<String, Object> body = bodyOf(r);
        if (!ConsentSigner.hashOf(body).equals(r.bodyHash())) throw new IllegalStateException("consent body does not match its stored hash"); // tampering, never a client error
        ConsentSigner.Signed signed = signer.sign(body);
        Instant validUntil = store.activate(tenant, id, r.bodyHash(), signed.jws(), signed.kid(), clock.now());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("region", r.region());
        data.put("artefactId", id);
        data.put("validUntil", validUntil.truncatedTo(ChronoUnit.SECONDS).toString());
        events.publish(tenant, DomainEventType.CONSENT_ARTEFACT_ACTIVATED, id, data);
        audit.record(tenant, "system", null, "Consent service", "System", null, "consent.artefact.activated", "consent_artefact", id, null, Map.of("publicRef", r.publicRef(), "kid", signed.kid()));
        return new Activated(r.publicRef(), validUntil, signed.jws(), signed.kid());
    }

    @Override
    public String revoke(UUID id, String actorType, UUID actorRef) {
        UUID tenant = tenantContext.current();
        party(tenant, id);
        if (!"staff".equals(actorType) && !"patient".equals(actorType)) throw bad("invalid-actor", "actorType is staff or patient.");
        String status = store.revoke(tenant, id, actorType, actorRef, clock.now());
        audit(tenant, "patient".equals(actorType) ? "PATIENT" : "STAFF", actorRef, "consent.artefact.revoked", id, Map.of("actorType", actorType));
        return status;
    }

    @Override
    public String expire(UUID id) {
        UUID tenant = tenantContext.current();
        party(tenant, id);
        String status = store.expire(tenant, id, clock.now());
        audit.record(tenant, "system", null, "Consent service", "System", null, "consent.artefact.expired", "consent_artefact", id, null, Map.of());
        return status;
    }

    @Override
    public int recordAccess(UUID id, UUID actorRef) {
        UUID tenant = tenantContext.current();
        party(tenant, id);
        return store.recordAccess(tenant, id, actorRef, clock.now());
    }

    @Override
    @Transactional(readOnly = true)
    public Standing standing(UUID id) {
        ConsentStore.Row r = party(tenantContext.current(), id);
        return new Standing(r.id(), r.publicRef(), r.region(), r.personId(), r.requestingTenantId(), r.providingTenantId(), r.status(), r.categories(),
                r.validUntil(), r.maxAccessCount(), r.accessCount());
    }

    public record Detail(ConsentStore.Row row, List<ConsentStore.ApprovalRow> approvals, UUID tenant) {
    }

    public record Listed(List<ConsentStore.Row> items, String nextCursor, UUID tenant) {
    }

    @Transactional(readOnly = true)
    public Detail get(UUID id) {
        UUID tenant = tenantContext.current();
        return new Detail(party(tenant, id), store.approvals(tenant, id), tenant);
    }

    /** Newest first, 25 a page (max 100); the cursor is opaque. role = requester | provider | approver, or absent for any party. */
    @Transactional(readOnly = true)
    public Listed list(UUID staffId, String role, String status, String cursor, Integer limit) {
        UUID tenant = tenantContext.current();
        if (role != null && !List.of("requester", "provider", "approver").contains(role)) throw bad("invalid-filter", "role is requester, provider or approver.");
        if (status != null && !List.of("REQUESTED", "PATIENT_APPROVED", "DOCTOR_APPROVED", "ACTIVE", "EXPIRED", "REVOKED", "DENIED", "CANCELLED").contains(status)) {
            throw bad("invalid-filter", "Unknown status.");
        }
        int n = limit == null ? 25 : Math.max(1, Math.min(100, limit));
        Instant afterAt = null;
        UUID afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] p = new String(java.util.Base64.getUrlDecoder().decode(cursor), java.nio.charset.StandardCharsets.UTF_8).split("\\|");
                afterAt = Instant.EPOCH.plus(Long.parseLong(p[0]), ChronoUnit.MICROS);
                afterId = UUID.fromString(p[1]);
            } catch (RuntimeException e) {
                throw bad("invalid-cursor", "The cursor is not valid.");
            }
        }
        List<ConsentStore.Row> rows = store.list(tenant, staffId, role, status, afterAt, afterId, n);
        String next = null;
        if (rows.size() > n) {
            rows = new ArrayList<>(rows.subList(0, n));
            ConsentStore.Row last = rows.get(n - 1);
            long micros = ChronoUnit.MICROS.between(Instant.EPOCH, last.createdAt());
            next = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString((micros + "|" + last.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return new Listed(rows, next, tenant);
    }

    /** The artefact, only when the caller's facility is a party (row policy), else 404: no difference between missing and not yours. */
    ConsentStore.Row party(UUID tenant, UUID id) {
        return store.find(tenant, id).orElseThrow(ApiException::notFound);
    }

    private static void capacity(String capacity, ConsentStore.Row r, UUID tenant) {
        if (!"PATIENT".equals(capacity) && !"DOCTOR".equals(capacity)) throw bad("invalid-approval", "capacity is PATIENT or DOCTOR.");
        if ("DOCTOR".equals(capacity) && !r.providingTenantId().equals(tenant)) throw ApiException.notFound(); // the doctor of the providing facility decides
    }

    private static List<String> categories(List<String> in) {
        if (in == null || in.isEmpty() || in.size() > MAX_CATEGORIES) throw bad("invalid-categories", "Give 1 to " + MAX_CATEGORIES + " categories.");
        LinkedHashSet<String> set = new LinkedHashSet<>(in);
        for (String s : set) {
            if (s == null || !TOKEN.matcher(s).matches()) throw bad("invalid-categories", "A category is 1 to 40 characters of a-z, 0-9, dot, dash or underscore.");
        }
        List<String> sorted = new ArrayList<>(set);
        Collections.sort(sorted);
        return sorted;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> bodyOf(ConsentStore.Row r) {
        return new LinkedHashMap<>(JSON.readValue(r.body(), Map.class));
    }

    private void auditStaff(UUID tenant, UUID staffId, String action, UUID id, Map<String, ?> after) {
        ActorDirectory.Actor a = staffId == null ? null : actors.findActor(tenant, staffId).orElse(null);
        audit.record(tenant, staffId == null ? "system" : "staff", staffId, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), null, action, "consent_artefact", id, null, after);
    }

    private void audit(UUID tenant, String capacity, UUID approverRef, String action, UUID id, Map<String, ?> after) {
        if ("DOCTOR".equals(capacity) || "STAFF".equals(capacity)) {
            auditStaff(tenant, approverRef, action, id, after);
        } else { // the patient decides through her own channel, not a staff session
            audit.record(tenant, "system", null, "Patient", "Patient", null, action, "consent_artefact", id, null, after);
        }
    }

    private static ApiException bad(String slug, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, slug, "Invalid consent", detail);
    }
}
