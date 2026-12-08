package com.nabd.hms.exchange.abdm;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.exchange.api.ConsentBundles;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.identity.api.AbdmHipGateway;
import com.nabd.hms.identity.api.AbdmTenants;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.identity.api.PersonPatients;
import com.nabd.hms.queue.api.VisitEncounters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * IDC-058: the clinic as an ABDM HIP. (1) A consent notification is mirrored into the consent plane (GRANTED) or closes the mirror (REVOKED, EXPIRED)
 * the moment it arrives. (2) A health-information request is checked against the mirror (status, expiry, hiTypes, data date range, the HIU's key and
 * push URL), recorded and put in the review queue: the treating doctor releases it, or, once it escalated, the privacy officer. Nothing is released
 * without a person, and nothing is answered after the review window (it times out and the HIU is told it failed). (3) A released request is built by
 * the custodian adapter (IDC-044) from the artefact, encrypted (Fidelius) and pushed to the HIU; the gateway is told whether the transfer happened.
 * Every check is made again at every step: fail closed, never widen. No @Transactional on the class: the gateway and the HIU are called outside
 * any DB transaction, the database work runs in TenantScope.
 */
@Service
class AbdmHipService {

    private static final Logger log = LoggerFactory.getLogger(AbdmHipService.class);
    private static final Pattern CONSENT_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,100}$");
    private static final Pattern PURPOSE = Pattern.compile("^[a-z0-9_.-]{1,64}$");
    static final int MAX_CARE_CONTEXTS = 50;
    private static final int MAX_ATTEMPTS = 8;
    private static final JsonMapper JSON = new JsonMapper();

    private final AbdmTenants tenants;
    private final ConsentArtefacts artefacts;
    private final ConsentBundles bundles;
    private final HealthIds healthIds;
    private final PersonPatients personPatients;
    private final AbdmHipGateway gateway;
    private final HiuDataPush push;
    private final HiRequests repo;
    private final TenantScope scope;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final VisitEncounters visits;
    private final Duration reviewSla;
    private final Duration escalateAfter;
    private final ExecutorService replies = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "abdm-hip-reply");
        t.setDaemon(true);
        return t;
    });

    AbdmHipService(AbdmTenants tenants, ConsentArtefacts artefacts, ConsentBundles bundles, HealthIds healthIds, PersonPatients personPatients, AbdmHipGateway gateway,
                   HiuDataPush push, HiRequests repo, TenantScope scope, TenantContext tenantContext, ClinicClock clock, AuditService audit, ActorDirectory actors,
                   VisitEncounters visits,
                   @Value("${app.exchange.abdm.review-sla:PT15M}") Duration reviewSla, @Value("${app.exchange.abdm.escalate-after:PT5M}") Duration escalateAfter) {
        this.tenants = tenants;
        this.artefacts = artefacts;
        this.bundles = bundles;
        this.healthIds = healthIds;
        this.personPatients = personPatients;
        this.gateway = gateway;
        this.push = push;
        this.repo = repo;
        this.scope = scope;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.visits = visits;
        this.reviewSla = reviewSla;
        this.escalateAfter = escalateAfter;
    }

    // ---------------------------------------------------------------- 1. consent notification

    /** The callback has been authenticated. Unknown / disabled clinic: dropped. Otherwise the gateway is answered after the work, accepted or not. */
    void consentNotify(String hipHeader, String requestId, Map<String, Object> body) {
        Map<String, Object> n = obj(body, "notification");
        String consentId = str(n, "consentId");
        String hip = hipHeader != null && !hipHeader.isBlank() ? hipHeader.strip() : str(obj(obj(n, "consentDetail"), "hip"), "id");
        Optional<UUID> tenant = hip == null ? Optional.empty() : tenants.tenantForHip(hip);
        if (tenant.isEmpty()) {
            log.warn("abdm consent notification for an unknown or disabled facility id ignored");
            return;
        }
        boolean accepted;
        try {
            accepted = scope.run(tenant.get(), () -> processNotify(tenant.get(), hip, n));
        } catch (RuntimeException e) { // never the body: it holds the patient's ABHA address
            log.warn("abdm consent notification failed for tenant {} ({})", tenant.get(), e.getClass().getSimpleName()); // log-phi-ok: id and class only
            accepted = false;
        }
        boolean ok = accepted;
        if (consentId != null && requestId != null) {
            replies.execute(() -> {
                try {
                    gateway.acknowledgeConsent(requestId, consentId, ok);
                } catch (RuntimeException e) {
                    log.warn("abdm consent acknowledgement not delivered ({})", e.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
            });
        }
    }

    private boolean processNotify(UUID tenant, String hip, Map<String, Object> n) {
        String consentId = str(n, "consentId");
        String status = str(n, "status");
        if (consentId == null || !CONSENT_ID.matcher(consentId).matches() || status == null) return false;
        switch (status.toUpperCase(Locale.ROOT)) {
            case "GRANTED":
                return mirror(tenant, hip, consentId, obj(n, "consentDetail"));
            case "REVOKED":
                return close(tenant, consentId, "REVOKED");
            case "EXPIRED":
                return close(tenant, consentId, "EXPIRED");
            case "DENIED":
                return true; // nothing was ever granted: nothing to mirror
            default:
                return false;
        }
    }

    private boolean mirror(UUID tenant, String hip, String consentId, Map<String, Object> d) {
        Instant now = clock.now();
        if (d == null || (str(d, "consentId") != null && !consentId.equals(str(d, "consentId")))) return refuse(tenant, "consent-detail-missing");
        String detailHip = str(obj(d, "hip"), "id");
        if (detailHip != null && !detailHip.strip().equals(hip)) return refuse(tenant, "other-hip"); // granted to another facility
        Map<String, Object> perm = obj(d, "permission");
        Map<String, Object> range = obj(perm, "dateRange");
        Instant from = time(str(range, "from"));
        Instant to = time(str(range, "to"));
        Instant expiry = time(str(perm, "dataEraseAt"));
        if (from == null || to == null || expiry == null || !from.isBefore(to) || !expiry.isAfter(now)) return refuse(tenant, "consent-window");
        Set<String> hiTypes = new LinkedHashSet<>();
        for (Object t : list(d, "hiTypes")) if (t instanceof String s && AbdmScope.CATEGORY.containsKey(s)) hiTypes.add(s); // an unsupported hiType is dropped, never served
        List<String> careContexts = new ArrayList<>();
        for (Object c : list(d, "careContexts")) {
            String ref = c instanceof Map<?, ?> m && m.get("careContextReference") instanceof String s ? s.strip() : null;
            if (ref != null && isUuid(ref) && !careContexts.contains(ref)) careContexts.add(ref); // an unreadable reference narrows the consent, never widens it
        }
        if (hiTypes.isEmpty()) return refuse(tenant, "no-supported-hitype");
        if (careContexts.isEmpty() || careContexts.size() > MAX_CARE_CONTEXTS) return refuse(tenant, "care-contexts"); // no list = "everything": never assumed
        String purpose = str(obj(d, "purpose"), "code") == null ? null : str(obj(d, "purpose"), "code").toLowerCase(Locale.ROOT);
        if (purpose == null || !PURPOSE.matcher(purpose).matches()) return refuse(tenant, "purpose");
        String abhaAddress = str(obj(d, "patient"), "id");
        Optional<UUID> patient = abhaAddress == null ? Optional.empty() : healthIds.patientByAbhaAddress(abhaAddress);
        Optional<UUID> person = patient.flatMap(p -> personPatients.personOf(clock.region(tenant), tenant, p));
        if (person.isEmpty()) return refuse(tenant, "patient-not-linked"); // fail closed: no ABHA match, or the patient has no Nabd identity to bind the artefact to
        String hiuId = str(obj(d, "hiu"), "id");
        if (hiuId == null || hiuId.isBlank() || hiuId.length() > 100) return refuse(tenant, "hiu-unknown"); // the consent names who may ask; without it nobody can be checked
        AbdmScope sc = new AbdmScope(new ArrayList<>(hiTypes), from, to, expiry, hiuId.strip(), careContexts);
        ConsentArtefacts.Mirrored m = artefacts.mirrorExternal(new ConsentArtefacts.MirrorCmd(person.get(), consentId, purpose, AbdmScope.categories(hiTypes), expiry, sc.toJson()));
        audit.record(tenant, "system", null, "ABDM", "System", null, "exchange.abdm.consent_mirrored", "consent_artefact", m.id(), null,
                Map.of("created", m.created(), "hiTypes", sc.hiTypes()));
        return true;
    }

    private boolean close(UUID tenant, String consentId, String status) {
        Optional<ConsentArtefacts.External> ext = artefacts.externalOf(consentId);
        if (ext.isEmpty()) return true; // never mirrored (not for this clinic's records): nothing to close
        artefacts.closeExternal(ext.get().id(), status);
        repo.failOpenForConsent(consentId, clock.now());
        return true;
    }

    private boolean refuse(UUID tenant, String reason) {
        audit.record(tenant, "system", null, "ABDM", "System", null, "exchange.abdm.refused", "abdm_consent", null, null, Map.of("reason", reason));
        return false;
    }

    // ---------------------------------------------------------------- 2. health-information request

    void healthInformationRequest(String hipHeader, String hiuHeader, String requestId, Map<String, Object> body) {
        Optional<UUID> tenant = hipHeader == null || hipHeader.isBlank() ? Optional.empty() : tenants.tenantForHip(hipHeader.strip());
        if (tenant.isEmpty()) {
            log.warn("abdm health-information request for an unknown or disabled facility id ignored");
            return;
        }
        String transactionId = str(body, "transactionId");
        boolean accepted;
        try {
            accepted = scope.run(tenant.get(), () -> processRequest(tenant.get(), hiuHeader, body));
        } catch (RuntimeException e) {
            log.warn("abdm health-information request failed for tenant {} ({})", tenant.get(), e.getClass().getSimpleName()); // log-phi-ok: id and class only
            accepted = false;
        }
        boolean ok = accepted;
        if (transactionId != null && requestId != null) {
            replies.execute(() -> {
                try {
                    gateway.acknowledgeHealthInformationRequest(requestId, transactionId, ok);
                } catch (RuntimeException e) {
                    log.warn("abdm request acknowledgement not delivered ({})", e.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
            });
        }
    }

    private boolean processRequest(UUID tenant, String hiuHeader, Map<String, Object> body) {
        Instant now = clock.now();
        String transactionId = str(body, "transactionId");
        Map<String, Object> hi = obj(body, "hiRequest");
        String consentId = str(obj(hi, "consent"), "id");
        if (transactionId == null || transactionId.length() > 100 || consentId == null || consentId.length() > 100) return refuse(tenant, "invalid-request");
        Optional<HiRequests.Row> seen = repo.byTransaction(transactionId);
        if (seen.isPresent()) return seen.get().consentRef().equals(consentId); // a redelivery of the same request is acknowledged again; another consent's id is never reused
        Instant from = time(str(obj(hi, "dateRange"), "from"));
        Instant to = time(str(obj(hi, "dateRange"), "to"));
        String url = str(hi, "dataPushUrl");
        Map<String, Object> km = obj(hi, "keyMaterial");
        Map<String, Object> dh = obj(km, "dhPublicKey");
        Instant keyExpiry = time(str(dh, "expiry"));
        String key = str(dh, "keyValue");
        String nonce = str(km, "nonce");
        if (from == null || to == null || url == null || url.length() > 500 || key == null || key.length() > 400 || nonce == null || nonce.length() > 100 || keyExpiry == null
                || !"ECDH".equalsIgnoreCase(str(km, "cryptoAlg")) || !"Curve25519".equalsIgnoreCase(str(km, "curve")) || !keyExpiry.isAfter(now)) {
            return refuse(tenant, "invalid-request");
        }
        try {
            new FideliusCrypto(key, nonce); // the HIU's key and nonce must be usable before anything is queued
        } catch (IllegalArgumentException e) {
            return refuse(tenant, "invalid-key-material");
        }
        if (!push.acceptable(url)) return refuse(tenant, "data-push-url");
        ConsentArtefacts.External ext = artefacts.externalOf(consentId).orElse(null);
        if (ext == null) return refuse(tenant, "consent-unknown");
        AbdmScope sc = AbdmScope.fromJson(ext.scopeJson());
        Optional<String> reason = refusal(ext.status(), ext.validUntil(), sc, from, to, now);
        if (reason.isPresent()) return refuse(tenant, reason.get());
        if (sc.hiuId() == null || hiuHeader == null || !sc.hiuId().equals(hiuHeader.strip())) return refuse(tenant, "other-hiu"); // only the HIU the patient consented to may ask
        UUID patient = personPatients.patientAt(clock.region(tenant), ext.personId(), tenant).orElse(null);
        if (patient == null) return refuse(tenant, "patient-not-linked");
        if (repo.optedOut(patient)) return refuse(tenant, "hie-opt-out"); // IN3-D1: fail closed
        Instant due = now.plus(reviewSla);
        if (keyExpiry.isBefore(due)) due = keyExpiry; // an answer after the HIU's key has expired is worthless
        Instant escalate = now.plus(escalateAfter.compareTo(Duration.between(now, due).dividedBy(2)) < 0 ? escalateAfter : Duration.between(now, due).dividedBy(2));
        UUID id;
        try {
            id = repo.insert(transactionId, consentId, ext.id(), patient, sc.hiTypes(), from, to, url, key, nonce, keyExpiry, due, escalate);
        } catch (DuplicateKeyException race) {
            return true; // the same request arrived twice at once: the first row stands
        }
        audit.record(tenant, "system", null, "ABDM", "System", null, "exchange.abdm.hi_request_received", "abdm_hi_request", id, null, Map.of("hiTypes", sc.hiTypes()));
        return true;
    }

    /**
     * The one set of checks, made at intake, at release and at every push attempt: the artefact is open, neither its mirror nor ABDM's own expiry has passed,
     * there is at least one hiType, and the requested data range lies wholly inside the granted one. Empty = fine; otherwise the reason (never a patient value).
     */
    static Optional<String> refusal(String status, Instant mirrorValidUntil, AbdmScope sc, Instant from, Instant to, Instant now) {
        if (!Set.of("PATIENT_APPROVED", "DOCTOR_APPROVED", "ACTIVE").contains(status)) return Optional.of("consent-not-active");
        if (!now.isBefore(mirrorValidUntil) || !now.isBefore(sc.expiry())) return Optional.of("consent-expired");
        if (sc.hiTypes() == null || sc.hiTypes().isEmpty() || sc.careContexts() == null || sc.careContexts().isEmpty()) return Optional.of("no-scope");
        if (from == null || to == null || !from.isBefore(to) || from.isBefore(sc.from()) || to.isAfter(sc.to())) return Optional.of("outside-consent-range");
        return Optional.empty();
    }

    // ---------------------------------------------------------------- 3. review (the doctor, or the privacy officer once escalated)

    @Transactional(readOnly = true)
    List<HiRequests.Row> list(String status, UUID staff, boolean seeAll) {
        List<HiRequests.Row> rows = repo.list(status == null || status.isBlank() ? null : status, 100);
        return seeAll ? rows : rows.stream().filter(r -> treating(staff, r)).toList();
    }

    /** True when {@code staff} is the doctor of one of the care-context encounters the request's consent names. */
    private boolean treating(UUID staff, HiRequests.Row r) {
        ConsentArtefacts.External ext = artefacts.externalOf(r.consentRef()).orElse(null);
        if (ext == null) return false;
        for (String ctx : AbdmScope.fromJson(ext.scopeJson()).careContexts()) {
            if (isUuid(ctx) && visits.forVisit(UUID.fromString(ctx)).map(VisitEncounters.Encounter::doctorId).filter(staff::equals).isPresent()) return true;
        }
        return false;
    }

    @Transactional(readOnly = true)
    HiRequests.Row get(UUID id) {
        return repo.find(id, false).orElseThrow(ApiException::notFound);
    }

    /** @param officer the caller holds the privacy-officer permission (compliance:approve): allowed only on an escalated request */
    @Transactional
    Released release(UUID id, UUID staff, boolean officer) {
        UUID tenant = tenantContext.current();
        Instant now = clock.now();
        HiRequests.Row r = open(id, now);
        authorise(tenant, staff, r, officer);
        ConsentArtefacts.External ext = artefacts.externalOf(r.consentRef()).orElseThrow(() -> conflict("consent-not-valid", "The consent is no longer on record."));
        AbdmScope sc = AbdmScope.fromJson(ext.scopeJson());
        Optional<String> reason = refusal(ext.status(), ext.validUntil(), sc, r.from(), r.to(), now);
        if (reason.isPresent()) throw conflict("consent-not-valid", "The consent no longer allows this request (" + reason.get() + ").");
        if ("PATIENT_APPROVED".equals(ext.status())) artefacts.approve(ext.id(), "DOCTOR", staff, "ABDM_RELEASE", ext.bodyHash());
        if (!"ACTIVE".equals(ext.status())) artefacts.activate(ext.id());
        if (!repo.decide(id, "RELEASED", staff, now)) throw conflict("illegal-state", "The request is no longer waiting for review.");
        auditStaff(tenant, staff, "exchange.abdm.hi_request_released", id, Map.of("escalated", "ESCALATED".equals(r.status())));
        return new Released(repo.find(id, false).orElseThrow(), tenant);
    }

    /** The released request and the clinic it belongs to (the caller starts the push outside the transaction, for that clinic). */
    record Released(HiRequests.Row row, UUID tenant) {
    }

    @Transactional
    HiRequests.Row deny(UUID id, UUID staff, boolean officer) {
        UUID tenant = tenantContext.current();
        HiRequests.Row r = open(id, clock.now());
        authorise(tenant, staff, r, officer);
        if (!repo.decide(id, "DENIED", staff, clock.now())) throw conflict("illegal-state", "The request is no longer waiting for review.");
        auditStaff(tenant, staff, "exchange.abdm.hi_request_denied", id, Map.of());
        return repo.find(id, false).orElseThrow();
    }

    private HiRequests.Row open(UUID id, Instant now) {
        HiRequests.Row r = repo.find(id, true).orElseThrow(ApiException::notFound);
        if (!"AWAITING_REVIEW".equals(r.status()) && !"ESCALATED".equals(r.status())) throw conflict("illegal-state", "The request is no longer waiting for review.");
        if (!now.isBefore(r.reviewDueAt())) throw conflict("review-window-closed", "The review window of this request has closed.");
        return r;
    }

    /** The treating doctor (a clinician) reviews; the privacy officer only takes over after escalation. Anyone else: 403, whatever permission got them here. */
    private void authorise(UUID tenant, UUID staff, HiRequests.Row r, boolean officer) {
        boolean clinician = actors.findActor(tenant, staff).map(ActorDirectory.Actor::clinician).orElse(false);
        boolean takeover = officer && "ESCALATED".equals(r.status());
        if (!takeover && !(clinician && treating(staff, r))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "review-not-allowed", "Not allowed", "Only the treating doctor reviews this request, or the privacy officer once it escalated.");
        }
    }

    // ---------------------------------------------------------------- 4. the job: escalate, time out, push, notify

    /** One pass for one tenant; a failing step does not stop the others. */
    void runTenant(UUID tenant) {
        Instant now = clock.now();
        for (UUID id : scope.run(tenant, () -> repo.escalateDue(now))) {
            scope.run(tenant, () -> audit.record(tenant, "system", null, "ABDM", "System", null, "exchange.abdm.hi_request_escalated", "abdm_hi_request", id, null, Map.of()));
        }
        for (UUID id : scope.run(tenant, () -> repo.timeoutDue(now))) {
            scope.run(tenant, () -> audit.record(tenant, "system", null, "ABDM", "System", null, "exchange.abdm.hi_request_timed_out", "abdm_hi_request", id, null, Map.of()));
        }
        for (UUID id : scope.run(tenant, () -> repo.duePush(now, 20))) {
            try {
                pushOne(tenant, id);
            } catch (RuntimeException e) {
                log.warn("abdm push failed for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
        for (HiRequests.Row r : scope.run(tenant, () -> repo.toNotify(20))) {
            try {
                notifyTransfer(tenant, r);
            } catch (RuntimeException e) {
                log.warn("abdm transfer notification failed for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
    }

    /** Right after a release: the first push attempt, in the caller's thread but outside any transaction; a failure is left to the job's retries. */
    void startPush(UUID tenant, UUID id) {
        try {
            pushOne(tenant, id);
        } catch (RuntimeException e) {
            log.warn("abdm first push attempt failed for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
        }
    }

    private record Prepared(HiRequests.Row row, Map<String, String> bundles) {
    }

    void pushOne(UUID tenant, UUID id) {
        Instant now = clock.now();
        HiRequests.Row claimed = scope.run(tenant, () -> repo.find(id, false).flatMap(r -> repo.claim(id, now, now.plus(backoff(r.attempts() + 1))))).orElse(null);
        if (claimed == null) return; // not released, not due, or another replica has it
        Prepared p;
        try {
            p = scope.run(tenant, () -> prepare(tenant, claimed, now));
        } catch (ApiException e) {
            if (e.status() == HttpStatus.SERVICE_UNAVAILABLE) return; // the record reader is down: the claim already scheduled the next attempt
            failTerminal(tenant, id, e.status() == HttpStatus.GONE ? "consent-ended" : "bundle-failed");
            return;
        }
        if (p == null) return;
        try {
            // M1: a fresh key pair and nonce per bundle (AES-GCM never reuses a key/IV), one entry per page
            int n = p.bundles().size(), page = 0;
            for (Map.Entry<String, String> b : p.bundles().entrySet()) {
                byte[] plain = b.getValue().getBytes(StandardCharsets.UTF_8);
                FideliusCrypto.Encrypted e = new FideliusCrypto(claimed.hiuPublicKey(), claimed.hiuNonce()).encrypt(plain);
                push.push(claimed.dataPushUrl(), payload(claimed, e, List.of(entry(b.getKey(), e.content(), plain)), page++, n));
            }
        } catch (RuntimeException e) {
            log.warn("abdm push not accepted for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            if (claimed.attempts() >= MAX_ATTEMPTS || !clock.now().isBefore(claimed.hiuKeyExpiry())) failTerminal(tenant, id, "push-failed");
            return;
        }
        scope.run(tenant, () -> {
            repo.pushed(id, clock.now());
            audit.record(tenant, "system", null, "ABDM", "System", null, "exchange.abdm.hi_pushed", "abdm_hi_request", id, null, Map.of("careContexts", p.bundles().size()));
        });
    }

    /** One bundle per care context, each built by the custodian adapter from the artefact (it re-checks the artefact itself); the checks of {@link #refusal} first. */
    private Prepared prepare(UUID tenant, HiRequests.Row r, Instant now) {
        ConsentArtefacts.External ext = artefacts.externalOf(r.consentRef()).orElse(null);
        Optional<String> reason = ext == null ? Optional.of("consent-ended")
                : refusal(ext.status(), ext.validUntil(), AbdmScope.fromJson(ext.scopeJson()), r.from(), r.to(), now);
        if (reason.isEmpty() && !now.isBefore(r.hiuKeyExpiry())) reason = Optional.of("key-expired");
        if (reason.isEmpty() && repo.optedOut(r.patientId())) reason = Optional.of("hie-opt-out"); // opted out after intake: nothing leaves
        if (reason.isPresent()) {
            repo.fail(r.id(), reason.get(), now);
            return null;
        }
        AbdmScope sc = AbdmScope.fromJson(ext.scopeJson());
        Map<String, String> out = new LinkedHashMap<>();
        for (String ctx : sc.careContexts()) {
            ObjectNode b = bundles.buildBundle(new ConsentBundles.Scope(ext.id(), r.from(), r.to(), List.of(UUID.fromString(ctx))), r.id());
            if (hasClinicalContent(b)) out.put(ctx, b.toString());
        }
        if (out.isEmpty()) {
            repo.fail(r.id(), "no-records", now);
            return null;
        }
        if (!r.accessLogged()) { // the disclosure is logged before the first attempt to send it; a retry does not count again
            artefacts.recordAccess(ext.id(), r.decidedBy());
            repo.accessLogged(r.id());
        }
        return new Prepared(r, out);
    }

    private static boolean hasClinicalContent(ObjectNode bundle) {
        for (JsonNode e : bundle.get("entry")) {
            String t = e.get("resource").get("resourceType").asString();
            if (!Set.of("Patient", "Organization", "Provenance").contains(t)) return true;
        }
        return false;
    }

    private void failTerminal(UUID tenant, UUID id, String code) {
        scope.run(tenant, () -> repo.fail(id, code, clock.now()));
    }

    private void notifyTransfer(UUID tenant, HiRequests.Row r) {
        String hip = scope.run(tenant, () -> healthIds.facilityHfrId().orElse(null));
        if (hip == null) return;
        boolean ok = "PUSHED".equals(r.status());
        ConsentArtefacts.External ext = scope.run(tenant, () -> artefacts.externalOf(r.consentRef()).orElse(null));
        List<String> contexts = ext == null ? List.of() : AbdmScope.fromJson(ext.scopeJson()).careContexts();
        gateway.notifyTransfer(r.consentRef(), r.transactionId(), hip, ok, contexts, ok ? "Delivered" : "Not delivered: " + (r.failureCode() == null ? r.status().toLowerCase(Locale.ROOT) : r.failureCode()));
        scope.run(tenant, () -> repo.notified(r.id(), clock.now()));
    }

    private static Map<String, Object> entry(String careContext, String content, byte[] plain) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("content", content);
        e.put("media", "application/fhir+json");
        e.put("checksum", md5(plain));
        e.put("careContextReference", careContext);
        return e;
    }

    private static Map<String, Object> payload(HiRequests.Row r, FideliusCrypto.Encrypted k, List<Map<String, Object>> entries, int page, int pages) {
        Map<String, Object> dh = new LinkedHashMap<>();
        dh.put("expiry", r.hiuKeyExpiry().toString());
        dh.put("parameters", "Curve25519/32byte random key");
        dh.put("keyValue", k.senderPublicKey());
        Map<String, Object> km = new LinkedHashMap<>();
        km.put("cryptoAlg", "ECDH");
        km.put("curve", "Curve25519");
        km.put("dhPublicKey", dh);
        km.put("nonce", k.senderNonce());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("pageNumber", page);
        p.put("pageCount", pages);
        p.put("transactionId", r.transactionId());
        p.put("entries", entries);
        p.put("keyMaterial", km);
        return p;
    }

    private static Duration backoff(int attempt) {
        return Duration.ofSeconds(Math.min(600, 30L << Math.min(attempt, 5)));
    }

    // ---------------------------------------------------------------- helpers

    private void auditStaff(UUID tenant, UUID staff, String action, UUID id, Map<String, ?> after) {
        ActorDirectory.Actor a = actors.findActor(tenant, staff).orElse(null);
        audit.record(tenant, "staff", staff, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), null, action, "abdm_hi_request", id, null, after);
    }

    private static ApiException conflict(String slug, String detail) {
        return new ApiException(HttpStatus.CONFLICT, slug, "Cannot continue", detail);
    }

    /** Zone-less or unparsable times are refused (null): a consent window is never guessed. */
    static Instant time(String s) {
        if (s == null) return null;
        try {
            return OffsetDateTime.parse(s.strip()).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean isUuid(String s) {
        try {
            UUID.fromString(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(Map<String, Object> m, String k) {
        return m != null && m.get(k) instanceof Map<?, ?> o ? (Map<String, Object>) o : null;
    }

    private static String str(Map<String, Object> m, String k) {
        return m != null && m.get(k) instanceof String s && !s.isBlank() ? s : null;
    }

    private static List<?> list(Map<String, Object> m, String k) {
        return m != null && m.get(k) instanceof List<?> l ? l : List.of();
    }

    private static String md5(byte[] b) { // the checksum field of the ABDM data-push contract; not a security control
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
