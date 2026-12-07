package com.nabd.hms.insurance.internal;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.insurance.api.PreauthGateway;
import com.nabd.hms.insurance.api.PreauthGateway.Decision;
import com.nabd.hms.insurance.internal.InsuranceRepository.PayerRow;
import com.nabd.hms.insurance.internal.InsuranceRepository.PolicyRow;
import com.nabd.hms.insurance.internal.PreauthRepository.Row;
import com.nabd.hms.insurance.web.PreauthDtos.Created;
import com.nabd.hms.insurance.web.PreauthDtos.EnhancementCreated;
import com.nabd.hms.insurance.web.PreauthDtos.EnhancementRequest;
import com.nabd.hms.insurance.web.PreauthDtos.Event;
import com.nabd.hms.insurance.web.PreauthDtos.PackageCheck;
import com.nabd.hms.insurance.web.PreauthDtos.PackageCheckRequest;
import com.nabd.hms.insurance.web.PreauthDtos.PackageItem;
import com.nabd.hms.insurance.web.PreauthDtos.PackageList;
import com.nabd.hms.insurance.web.PreauthDtos.PackageRequest;
import com.nabd.hms.insurance.web.PreauthDtos.Preauth;
import com.nabd.hms.insurance.web.PreauthDtos.PreauthDetail;
import com.nabd.hms.insurance.web.PreauthDtos.PreauthList;
import com.nabd.hms.insurance.web.PreauthDtos.PreauthRequest;
import com.nabd.hms.insurance.web.PreauthDtos.ProcedureInput;
import com.nabd.hms.insurance.web.PreauthDtos.ProcedureView;
import com.nabd.hms.insurance.web.PreauthDtos.QueryResponseRequest;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.organization.api.RegionRules.Region;
import com.nabd.hms.patient.api.PatientSummaries;
import com.nabd.hms.queue.api.VisitQueries;
import com.nabd.hms.shared.integration.ExternalCallGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * FIN-037 (DEC-31): cashless pre-authorisation and enhancement through a claims middleware partner, from a visit.
 * <ul>
 * <li>The desk's requests only write rows (status draft = queued). {@link #processDue} (PreauthWorker, every few seconds) claims due rows
 *     in a short transaction, calls the partner with NO transaction open (ADR-02 guard), and stores the outcome in another one, so
 *     a slow or down partner never blocks the desk or treatment: the request stays queued and is retried with backoff (1 .. 60 min).</li>
 * <li>The insurer's answer arrives by the partner's signed webhook ({@link #receive}) or by poll; both end in {@link #apply}, which
 *     follows {@link PreauthStates} and stores each partner event once.</li>
 * <li>Currency and minor units come from the regions table (RegionRules), the decision-time target from regions.preauth_sla_minutes;
 *     the scheme from regions.preauth_scheme picks the adapter. Nothing here names a market.</li>
 * </ul>
 * Not built: IPD admissions (no admissions table exists yet: a pre-auth hangs off a visit), documents are referenced by id (the
 * partner fetches them; ids are not checked against the vault), patient demographics in the Claim (waits for the partner's profile).
 */
@Service
public class PreauthService implements com.nabd.hms.insurance.api.ApprovedPreauthSource {

    private static final Logger log = LoggerFactory.getLogger(PreauthService.class);
    private static final int BATCH = 10;
    private static final int MAX_BODY = 256 * 1024;

    /** Per-request lookups: a payer's package list and a patient's name are read once. */
    private static final class Views {
        final Map<UUID, Map<String, PreauthRepository.PackageRow>> packages = new HashMap<>();
        final Map<UUID, String> names = new HashMap<>();
    }

    private record Work(UUID id, String kind, PreauthGateway gateway, PreauthGateway.Submission submission, String externalRef, String communication) {
    }

    private final PreauthRepository repo;
    private final InsuranceRepository insurance;
    private final InsuranceService insuranceService;
    private final TenantContext tenantContext;
    private final TenantScope scope;
    private final ClinicClock clock;
    private final RegionRules regions;
    private final VisitQueries visits;
    private final PatientSummaries patients;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final EventPublisher events;
    private final ExternalCallGuard guard;
    private final List<PreauthGateway> gateways;
    private final ObjectMapper json;
    private final int pollMinutes;

    PreauthService(PreauthRepository repo, InsuranceRepository insurance, InsuranceService insuranceService, TenantContext tenantContext, TenantScope scope,
                   ClinicClock clock, RegionRules regions, VisitQueries visits, PatientSummaries patients, ActorDirectory actors, AuditService audit, EventPublisher events,
                   ExternalCallGuard guard, List<PreauthGateway> gateways, ObjectMapper json, @Value("${app.insurance.preauth.poll-minutes:5}") int pollMinutes) {
        this.repo = repo;
        this.insurance = insurance;
        this.insuranceService = insuranceService;
        this.tenantContext = tenantContext;
        this.scope = scope;
        this.clock = clock;
        this.regions = regions;
        this.visits = visits;
        this.patients = patients;
        this.actors = actors;
        this.audit = audit;
        this.events = events;
        this.guard = guard;
        this.gateways = gateways;
        this.json = json;
        this.pollMinutes = pollMinutes;
    }

    /** Minutes to wait after the n-th failed attempt: 1, 2, 4, 8, 16, 32, then every 60. */
    static Duration backoff(int attempts) {
        return Duration.ofMinutes(Math.min(60, 1L << Math.min(Math.max(attempts, 1) - 1, 6)));
    }

    private Optional<PreauthGateway> gateway(Region region) {
        String scheme = region.preauthScheme();
        return scheme == null ? Optional.empty() : gateways.stream().filter(g -> scheme.equals(g.scheme())).findFirst();
    }

    private Region region(UUID tenantId) {
        return regions.region(clock.region(tenantId));
    }

    // ---------------------------------------------------------------- desk actions

    /**
     * Queues a pre-auth for the partner. 404 visit; 409 PREAUTH_NOT_AVAILABLE (the clinic's market has no cashless scheme / adapter) and
     * OPEN_PREAUTH_EXISTS; 422 POLICY_UNKNOWN, POLICY_EXPIRED / POLICY_NOT_STARTED / POLICY_ENDED, MISSING_REQUIRED_DOCS, PAYER_NOT_ONBOARDED
     * (the insurer has no id the partner knows it by), PROCEDURE_CODE_REQUIRED (government scheme), INVALID_AMOUNT.
     */
    @Transactional
    public Created create(UUID staffId, String ip, PreauthRequest req) {
        UUID tenantId = tenantContext.current();
        Region region = region(tenantId);
        PreauthGateway gw = gateway(region).orElseThrow(PreauthService::notAvailable);
        VisitQueries.Visit visit = visits.visit(tenantId, req.visitId()).orElseThrow(() -> ApiException.notFound("Visit not found."));
        PolicyRow policy = insurance.findPolicy(tenantId, req.policyId()).filter(p -> p.patientId().equals(visit.patientId())).orElseThrow(() -> unprocessable(
                "policy-unknown", "POLICY_UNKNOWN", "Unknown policy", "That policy is not on this patient's file."));
        LocalDate day = visits.visitDate(tenantId, req.visitId()).orElseThrow(() -> ApiException.notFound("Visit not found."));
        String warning = InsuranceService.warning(policy, day);
        if (warning != null) {
            throw unprocessable("preauth-policy", warning, "Policy cannot be used", "This policy cannot cover the visit on " + day + " (" + warning.toLowerCase(Locale.ROOT).replace('_', ' ') + ").");
        }
        List<UUID> docs = documents(req.documentIds());
        if (docs.isEmpty()) {
            throw unprocessable("missing-required-docs", "MISSING_REQUIRED_DOCS", "Documents needed", "Attach the documents the insurer needs (for example the policy card and the doctor's note) before sending.");
        }
        PayerRow payer = insurance.findPayer(tenantId, policy.payerId()).orElseThrow(() -> ApiException.notFound("Insurer not found."));
        if (gw.payerIdentifier(payer.identifiers()).isEmpty()) {
            throw unprocessable("payer-not-onboarded", "PAYER_NOT_ONBOARDED", "Insurer not set up", "This insurer has no identifier the claims partner knows it by. Add it to the insurer first.");
        }
        List<PreauthClaimFhir.Procedure> procedures = procedures(req.procedures());
        boolean government = "government_scheme".equals(payer.kind());
        if (government && procedures.stream().anyMatch(p -> p.code() == null)) {
            throw unprocessable("procedure-code-required", "PROCEDURE_CODE_REQUIRED", "Package code needed", "Every procedure needs its package code for a government scheme.");
        }
        long requested = minor(req.estimatedAmount(), region.minorUnits());
        Instant now = clock.now();
        UUID id;
        try {
            id = repo.insert(tenantId, visit.patientId(), req.visitId(), policy.id(), policy.payerId(), null, diagnosis(req.diagnosisCodes()), procedures, null, requested,
                    region.currency(), docs, sla(region, now), now, staffId);
        } catch (DuplicateKeyException e) {
            throw openExists();
        }
        repo.addEvent(tenantId, id, "created", null, null, docs, null, staffId, now);
        record(tenantId, staffId, ip, "insurance.preauth_created", id, Map.of("visitId", req.visitId(), "policyId", policy.id(), "requestedMinor", requested, "currency", region.currency()));
        List<String> outside = government ? outside(tenantId, payer.id(), procedures) : List.of();
        return new Created(id, "draft", null, outside);
    }

    /** An enhancement of an approved (or partly approved) pre-auth. 404; 409 PREAUTH_NOT_APPROVED, OPEN_PREAUTH_EXISTS; 422 INVALID_AMOUNT. */
    @Transactional
    public EnhancementCreated enhance(UUID staffId, String ip, UUID parentId, EnhancementRequest req) {
        UUID tenantId = tenantContext.current();
        Region region = region(tenantId);
        gateway(region).orElseThrow(PreauthService::notAvailable);
        Row parent = repo.lock(tenantId, parentId).orElseThrow(() -> ApiException.notFound("Pre-authorisation not found."));
        if (parent.parentId() != null || !PreauthStates.APPROVED.contains(parent.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "preauth-not-approved", "Pre-authorisation not approved", "An enhancement needs an approved pre-authorisation to build on.",
                    Map.of("code", "PREAUTH_NOT_APPROVED"));
        }
        long extra = minor(req.additionalAmount(), region.minorUnits());
        Instant now = clock.now();
        UUID id;
        try {
            id = repo.insert(tenantId, parent.patientId(), parent.visitId(), parent.policyId(), parent.payerId(), parent.id(), parent.diagnosisCodes(), parent.procedures(),
                    req.reason().trim(), extra, parent.currency(), documents(req.documentIds()), sla(region, now), now, staffId);
        } catch (DuplicateKeyException e) {
            throw openExists();
        }
        repo.addEvent(tenantId, id, "created", null, req.reason().trim(), documents(req.documentIds()), null, staffId, now);
        repo.addEvent(tenantId, parent.id(), "enhancement_requested", null, null, List.of(), null, staffId, now);
        record(tenantId, staffId, ip, "insurance.preauth_enhancement_requested", id, Map.of("parentId", parent.id(), "requestedMinor", extra, "currency", parent.currency()));
        return new EnhancementCreated(id, "draft");
    }

    /** The desk's answer to the insurer's open question, queued for the partner. 404; 409 NO_OPEN_QUERY (the request is not waiting on a query). */
    @Transactional
    public void answerQuery(UUID staffId, String ip, UUID id, QueryResponseRequest req) {
        UUID tenantId = tenantContext.current();
        Row row = repo.lock(tenantId, id).orElseThrow(() -> ApiException.notFound("Pre-authorisation not found."));
        if (!"queried".equals(row.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "no-open-query", "No open query", "The insurer has no open question on this request.", Map.of("code", "NO_OPEN_QUERY"));
        }
        List<UUID> added = documents(req.documentIds());
        List<UUID> all = new ArrayList<>(new LinkedHashSet<>(row.documentIds()));
        added.forEach(d -> { if (!all.contains(d)) all.add(d); });
        Instant now = clock.now();
        if (repo.requeueAfterQuery(tenantId, id, all, now) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "no-open-query", "No open query", "The insurer has no open question on this request.", Map.of("code", "NO_OPEN_QUERY"));
        }
        repo.addEvent(tenantId, id, "query_response", null, req.text().trim(), added, null, staffId, now);
        record(tenantId, staffId, ip, "insurance.preauth_query_answered", id, Map.of("documents", added.size()));
    }

    /** Withdraws a request that never reached the partner. 404; 409 PREAUTH_NOT_CANCELLABLE once the partner has it (the insurer's decision stands). */
    @Transactional
    public void cancel(UUID staffId, String ip, UUID id) {
        UUID tenantId = tenantContext.current();
        Row row = repo.lock(tenantId, id).orElseThrow(() -> ApiException.notFound("Pre-authorisation not found."));
        Instant now = clock.now();
        if (!"draft".equals(row.status()) || row.externalRef() != null || repo.moveTo(tenantId, id, "draft", "cancelled", null, null, null, now) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "preauth-not-cancellable", "Cannot cancel", "This request has already reached the insurer's partner, so it can no longer be cancelled here.",
                    Map.of("code", "PREAUTH_NOT_CANCELLABLE"));
        }
        repo.addEvent(tenantId, id, "cancelled", null, null, List.of(), null, staffId, now);
        record(tenantId, staffId, ip, "insurance.preauth_cancelled", id, Map.of());
    }

    // ---------------------------------------------------------------- reads

    @Transactional
    public PreauthList list(String status, UUID patientId, UUID visitId) {
        UUID tenantId = tenantContext.current();
        if (status != null && !PreauthStates.ALL.contains(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-status", "Unknown status", "That is not a pre-authorisation status.");
        }
        Instant now = clock.now();
        Views cache = new Views();
        return new PreauthList(repo.list(tenantId, status, patientId, visitId).stream().map(r -> view(tenantId, r, now, cache)).toList(), now);
    }

    /** FIN-038 port: the chain's root when it or an enhancement is approved in this tenant; the amount is the whole chain's approved total. */
    @Override
    @Transactional
    public Optional<Approved> approved(UUID tenantId, UUID preauthId) {
        Row row = repo.find(tenantId, preauthId).orElse(null);
        if (row == null) return Optional.empty();
        Row root = row.parentId() == null ? row : repo.find(tenantId, row.parentId()).orElse(null);
        if (root == null || root.externalRef() == null || !PreauthStates.APPROVED.contains(root.status())) return Optional.empty();
        List<Row> chain = new ArrayList<>(List.of(root));
        chain.addAll(repo.children(tenantId, root.id()));
        long total = chain.stream().filter(r -> PreauthStates.APPROVED.contains(r.status())).mapToLong(r -> r.approvedMinor() == null ? 0 : r.approvedMinor()).sum();
        return Optional.of(new Approved(root.id(), root.payerId(), root.patientId(), root.externalRef(), total, root.currency()));
    }

    @Transactional
    public PreauthDetail detail(UUID id) {
        UUID tenantId = tenantContext.current();
        Row row = repo.find(tenantId, id).orElseThrow(() -> ApiException.notFound("Pre-authorisation not found."));
        Row root = row.parentId() == null ? row : repo.find(tenantId, row.parentId()).orElse(row);
        List<Row> chain = new ArrayList<>(List.of(root));
        chain.addAll(repo.children(tenantId, root.id()));
        Instant now = clock.now();
        Views cache = new Views();
        long approved = chain.stream().filter(r -> PreauthStates.APPROVED.contains(r.status())).mapToLong(r -> r.approvedMinor() == null ? 0 : r.approvedMinor()).sum();
        long requested = chain.stream().filter(r -> PreauthStates.APPROVED.contains(r.status())).mapToLong(Row::requestedMinor).sum();
        Long share = PreauthStates.APPROVED.contains(root.status()) ? Math.max(0, requested - approved) : null;
        List<Event> evs = repo.events(tenantId, row.id()).stream().map(e -> new Event(e.id(), e.kind(), e.message(), e.documentIds(), e.approvedMinor(), e.actorId(), e.createdAt())).toList();
        return new PreauthDetail(row.patientId(), view(tenantId, row, now, cache), chain.stream().filter(r -> r.parentId() != null).map(r -> view(tenantId, r, now, cache)).toList(), evs, approved, requested, share, now);
    }

    /** Package check before submission: for a government-scheme payer each procedure is in or outside the payer's package list. */
    @Transactional
    public PackageCheck check(PackageCheckRequest req) {
        UUID tenantId = tenantContext.current();
        PolicyRow policy = insurance.findPolicy(tenantId, req.policyId()).orElseThrow(() -> unprocessable("policy-unknown", "POLICY_UNKNOWN", "Unknown policy", "That policy is not on file."));
        PayerRow payer = insurance.findPayer(tenantId, policy.payerId()).orElseThrow(() -> ApiException.notFound("Insurer not found."));
        List<PreauthClaimFhir.Procedure> procs = procedures(req.procedures());
        boolean government = "government_scheme".equals(payer.kind());
        List<ProcedureView> views = procedureViews(tenantId, payer.id(), government, procs, new Views());
        return new PackageCheck(government, views, views.stream().filter(v -> Boolean.FALSE.equals(v.inPackage())).map(v -> v.code() == null ? v.description() : v.code()).toList());
    }

    @Transactional
    public PackageList packages(UUID payerId) {
        UUID tenantId = tenantContext.current();
        insurance.findPayer(tenantId, payerId).orElseThrow(() -> ApiException.notFound("Insurer not found."));
        return new PackageList(repo.packages(tenantId, payerId).stream().map(p -> new PackageItem(p.id(), p.code(), p.name(), p.rateMinor())).toList());
    }

    /** One package of a government-scheme payer, loaded by the clinic from the scheme's own list. 409 duplicate-package. */
    @Transactional
    public PackageItem addPackage(UUID staffId, String ip, UUID payerId, PackageRequest req) {
        UUID tenantId = tenantContext.current();
        PayerRow payer = insurance.findPayer(tenantId, payerId).filter(PayerRow::active).orElseThrow(() -> ApiException.notFound("Insurer not found."));
        if (!"government_scheme".equals(payer.kind())) {
            throw unprocessable("not-government-scheme", "NOT_GOVERNMENT_SCHEME", "Not a government scheme", "Package lists belong to government-scheme payers.");
        }
        long rate = minor(req.rate(), region(tenantId).minorUnits());
        UUID id;
        try {
            id = repo.insertPackage(tenantId, payerId, req.code().trim(), req.name().trim(), rate, staffId);
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "duplicate-package", "Package already listed", "This insurer already has a package with this code.", Map.of("code", "DUPLICATE_PACKAGE"));
        }
        record(tenantId, staffId, ip, "insurance.package_added", id, Map.of("payerId", payerId, "code", req.code().trim()));
        return new PackageItem(id, req.code().trim(), req.name().trim(), rate);
    }

    // ---------------------------------------------------------------- the partner worker

    /** Sends the queued requests and polls the submitted ones of one clinic; returns the number of partner calls made. */
    public int processDue(UUID tenantId) {
        List<Work> work = scope.run(tenantId, () -> claim(tenantId));
        for (Work w : work) {
            guard.assertNoTransaction("preauth-partner"); // T-054: the partner call never holds a DB connection
            try {
                switch (w.kind()) {
                    case "submit" -> {
                        String ref = w.gateway().submit(w.submission()).externalRef();
                        scope.run(tenantId, () -> accepted(tenantId, w, ref, "submitted"));
                    }
                    case "respond" -> {
                        w.gateway().respond(w.externalRef(), w.communication());
                        scope.run(tenantId, () -> accepted(tenantId, w, w.externalRef(), "resubmitted"));
                    }
                    default -> w.gateway().status(w.externalRef()).ifPresent(d -> scope.run(tenantId, () -> applyById(tenantId, w.id(), d)));
                }
            } catch (PreauthGateway.Refused e) {
                scope.run(tenantId, () -> repo.failed(tenantId, w.id(), "Refused by the partner", null, clock.now()));
                log.warn("pre-auth {} refused by the partner (tenant {})", w.id(), tenantId);
            } catch (RuntimeException e) {
                if (!"poll".equals(w.kind())) scope.run(tenantId, () -> repo.lastError(tenantId, w.id(), "Partner unavailable, will retry", clock.now())); // claim() already set the next attempt
                log.warn("pre-auth {} not sent, will retry (tenant {}): {}", w.id(), tenantId, e.getClass().getSimpleName()); // log-phi-ok: ids and an exception class name
            }
        }
        return work.size();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    List<Work> claim(UUID tenantId) {
        Instant now = clock.now();
        Optional<PreauthGateway> gw = gateway(region(tenantId));
        List<Work> out = new ArrayList<>();
        for (Row r : repo.lockDue(tenantId, now, BATCH)) {
            int attempts = r.attempts() + 1;
            repo.scheduleRetry(tenantId, r.id(), attempts, now.plus(backoff(attempts)), now);
            if (gw.isEmpty()) continue; // no adapter for this market any more: stays queued with its backoff
            out.add(r.externalRef() == null ? submitWork(tenantId, r, gw.get(), now) : respondWork(tenantId, r, gw.get(), now));
        }
        for (Row r : repo.lockPollDue(tenantId, now, BATCH)) {
            repo.schedulePoll(tenantId, r.id(), now.plus(Duration.ofMinutes(pollMinutes)), now);
            gw.ifPresent(g -> out.add(new Work(r.id(), "poll", g, null, r.externalRef(), null)));
        }
        return out;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    private Work submitWork(UUID tenantId, Row r, PreauthGateway gw, Instant now) {
        PolicyRow policy = insurance.findPolicy(tenantId, r.policyId()).orElseThrow();
        PayerRow payer = insurance.findPayer(tenantId, r.payerId()).orElseThrow();
        String parentRef = r.parentId() == null ? null : repo.find(tenantId, r.parentId()).map(Row::externalRef).orElse(null);
        BigDecimal total = BigDecimal.valueOf(r.requestedMinor(), region(tenantId).minorUnits());
        String claim = PreauthClaimFhir.claim(json, r.id(), r.patientId(), gw.payerIdentifier(payer.identifiers()).orElse(""), insuranceService.memberId(tenantId, policy),
                r.diagnosisCodes(), r.procedures(), total, r.currency(), r.documentIds(), r.reason(), parentRef, now);
        return new Work(r.id(), "submit", gw, new PreauthGateway.Submission(r.id().toString(), claim, parentRef), null, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    private Work respondWork(UUID tenantId, Row r, PreauthGateway gw, Instant now) {
        PreauthRepository.EventRow answer = repo.events(tenantId, r.id()).stream().filter(e -> "query_response".equals(e.kind())).reduce((a, b) -> b).orElseThrow();
        return new Work(r.id(), "respond", gw, null, r.externalRef(), PreauthClaimFhir.communication(json, r.externalRef(), answer.message(), answer.documentIds(), now));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void accepted(UUID tenantId, Work w, String ref, String kind) {
        Instant now = clock.now();
        if (repo.submitted(tenantId, w.id(), w.gateway().partner(), ref, now.plus(Duration.ofMinutes(pollMinutes)), now) == 0) return; // cancelled meanwhile: keep what is there
        repo.addEvent(tenantId, w.id(), kind, null, null, List.of(), null, null, now);
        audit.record(tenantId, "system", null, "Claims partner", "System", null, "insurance.preauth_" + kind, "preauth", w.id(), null, Map.of("partner", w.gateway().partner()));
    }

    // ---------------------------------------------------------------- the insurer's answer

    /**
     * The partner's signed webhook. 401 BAD_SIGNATURE for an unknown partner, no configured key or a wrong signature (nothing about the
     * request is read before the HMAC of the raw body checks out). A signed body that is not a decision, or names no request, is
     * acknowledged and ignored. Redelivery is harmless: each partner event id is stored once.
     */
    public void receive(String partner, byte[] body, String signature) {
        PreauthGateway gw = gateways.stream().filter(g -> g.partner().equals(partner)).findFirst().orElse(null);
        if (gw == null || body == null || body.length > MAX_BODY) throw badSignature();
        Optional<byte[]> secret = gw.webhookSecret();
        if (secret.isEmpty() || signature == null || !MessageDigest.isEqual(hmacHex(secret.get(), body).getBytes(StandardCharsets.UTF_8),
                signature.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw badSignature();
        }
        Decision d;
        try {
            d = gw.parse(body);
        } catch (RuntimeException e) {
            return;
        }
        UUID tenantId = repo.tenantForRef(partner, d.externalRef()).orElse(null);
        if (tenantId == null) return;
        scope.run(tenantId, () -> {
            Row row = repo.findByRef(tenantId, partner, d.externalRef()).orElse(null);
            if (row != null) apply(tenantId, row, d);
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void applyById(UUID tenantId, UUID id, Decision d) {
        repo.lock(tenantId, id).ifPresent(row -> apply(tenantId, row, d));
    }

    /** One insurer outcome onto a locked row, following the state machine; whatever cannot be applied is kept as an 'ignored' event. */
    @Transactional(propagation = Propagation.MANDATORY)
    void apply(UUID tenantId, Row row, Decision d) {
        Instant now = clock.now();
        Region region = region(tenantId);
        String key = d.eventId();
        if (!"submitted".equals(row.status()) && !"queried".equals(row.status())) {
            repo.addEvent(tenantId, row.id(), "ignored", key, "request not awaiting a decision", List.of(), null, null, now);
            return;
        }
        Long approved = null;
        if (PreauthStates.needsAmount(d.outcome())) {
            if (d.approvedAmount() == null || (d.currency() != null && !d.currency().equalsIgnoreCase(row.currency()))) {
                repo.addEvent(tenantId, row.id(), "ignored", key, "approved amount missing or in another currency", List.of(), null, null, now);
                return;
            }
            try {
                approved = d.approvedAmount().movePointRight(region.minorUnits()).longValueExact();
            } catch (ArithmeticException e) {
                repo.addEvent(tenantId, row.id(), "ignored", key, "approved amount not exact", List.of(), null, null, now);
                return;
            }
        }
        String target = PreauthStates.forOutcome(d.outcome(), row.requestedMinor(), approved);
        if (!PreauthStates.allowed(row.status(), target)) {
            repo.addEvent(tenantId, row.id(), "ignored", key, "no such step from " + row.status(), List.of(), null, null, now);
            return;
        }
        String message = "queried".equals(target) && d.queryText() != null ? (d.queryText().length() > 2000 ? d.queryText().substring(0, 2000) : d.queryText()) : null;
        if (!repo.addEvent(tenantId, row.id(), target, key, message, List.of(), approved, null, now)) return; // already stored: a redelivery
        long stored = "rejected".equals(target) ? 0 : approved == null ? 0 : approved;
        repo.moveTo(tenantId, row.id(), row.status(), target, PreauthStates.decided(target) ? Long.valueOf(stored) : null, message, PreauthStates.decided(target) ? now : null, now);
        if (PreauthStates.decided(target)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("preauthId", row.id());
            data.put("status", target);
            if (!"rejected".equals(target)) data.put("approvedMinor", stored);
            events.publish(tenantId, DomainEventType.INSURANCE_PREAUTH_DECIDED, row.id(), data);
        }
        audit.record(tenantId, "system", null, "Claims partner", "System", null, "insurance.preauth_" + target, "preauth", row.id(), Map.of("status", row.status()),
                Map.of("status", target, "approvedMinor", stored)); // ids, status and amount only
    }

    // ---------------------------------------------------------------- helpers

    private Preauth view(UUID tenantId, Row r, Instant now, Views cache) {
        boolean open = PreauthStates.OPEN.contains(r.status());
        Long share = PreauthStates.decided(r.status()) ? Math.max(0, r.requestedMinor() - (r.approvedMinor() == null ? 0 : r.approvedMinor())) : null;
        return new Preauth(r.id(), r.patientId(), cache.names.computeIfAbsent(r.patientId(), id -> patients.find(id).map(PatientSummaries.Summary::name).orElse(null)), r.visitId(), r.policyId(), r.payerName(), r.payerKind(), r.parentId(), r.externalRef(), r.status(), r.diagnosisCodes(),
                procedureViews(tenantId, r.payerId(), "government_scheme".equals(r.payerKind()), r.procedures(), cache), r.reason(), r.requestedMinor(), r.approvedMinor(), r.currency(),
                r.documentIds(), r.queryText(), r.slaDueAt(), open && r.slaDueAt() != null && now.isAfter(r.slaDueAt()), r.attempts(), r.lastError(), share, r.decidedAt(), r.createdAt());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    private List<ProcedureView> procedureViews(UUID tenantId, UUID payerId, boolean government, List<PreauthClaimFhir.Procedure> procs,
                                               Views cache) {
        if (!government) return procs.stream().map(p -> new ProcedureView(p.code(), p.description(), null, null, null)).toList();
        Map<String, PreauthRepository.PackageRow> pkgs = cache.packages.computeIfAbsent(payerId, k -> {
            Map<String, PreauthRepository.PackageRow> m = new HashMap<>();
            repo.packages(tenantId, payerId).forEach(p -> m.put(p.code().toLowerCase(Locale.ROOT), p));
            return m;
        });
        return procs.stream().map(p -> {
            PreauthRepository.PackageRow pk = p.code() == null ? null : pkgs.get(p.code().toLowerCase(Locale.ROOT));
            return new ProcedureView(p.code(), p.description(), pk != null, pk == null ? null : pk.name(), pk == null ? null : pk.rateMinor());
        }).toList();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    private List<String> outside(UUID tenantId, UUID payerId, List<PreauthClaimFhir.Procedure> procs) {
        return procedureViews(tenantId, payerId, true, procs, new Views()).stream().filter(v -> Boolean.FALSE.equals(v.inPackage())).map(ProcedureView::code).toList();
    }

    private static List<PreauthClaimFhir.Procedure> procedures(List<ProcedureInput> in) {
        return in.stream().map(p -> new PreauthClaimFhir.Procedure(p.code() == null || p.code().isBlank() ? null : p.code().trim(), p.description().trim())).toList();
    }

    private static List<String> diagnosis(List<String> codes) {
        return codes.stream().map(c -> c.trim().toUpperCase(Locale.ROOT)).distinct().toList();
    }

    private static List<UUID> documents(List<UUID> ids) {
        return ids == null ? List.of() : List.copyOf(new LinkedHashSet<>(ids));
    }

    private static Instant sla(Region region, Instant now) {
        return region.preauthSlaMinutes() == null ? null : now.plus(Duration.ofMinutes(region.preauthSlaMinutes()));
    }

    /** Major units to the region's minor units; a value finer than the currency's smallest unit is refused. */
    static long minor(BigDecimal major, int minorUnits) {
        try {
            return major.movePointRight(minorUnits).longValueExact();
        } catch (ArithmeticException e) {
            throw unprocessable("invalid-amount", "INVALID_AMOUNT", "Check the amount", "The amount has more decimals than the currency allows.");
        }
    }

    private static ApiException notAvailable() {
        return new ApiException(HttpStatus.CONFLICT, "preauth-not-available", "Cashless pre-authorisation not available",
                "Cashless pre-authorisation is not set up for your clinic's market.", Map.of("code", "PREAUTH_NOT_AVAILABLE"));
    }

    private static ApiException openExists() {
        return new ApiException(HttpStatus.CONFLICT, "open-preauth-exists", "Already requested", "There is already an open pre-authorisation for this.", Map.of("code", "OPEN_PREAUTH_EXISTS"));
    }

    private static ApiException badSignature() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "bad-signature", "Bad signature", "The webhook signature is missing or wrong.", Map.of("code", "BAD_SIGNATURE"));
    }

    private static ApiException unprocessable(String slug, String code, String title, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, slug, title, detail, Map.of("code", code));
    }

    private static String hmacHex(byte[] secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void record(UUID tenantId, UUID staffId, String ip, String action, UUID id, Object after) {
        String[] actor = actors.findActor(tenantId, staffId).map(a -> new String[]{a.name(), a.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, actor[0], actor[1], ip, action, "preauth", id, null, after);
    }
}
