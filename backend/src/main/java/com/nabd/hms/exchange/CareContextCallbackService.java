package com.nabd.hms.exchange;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.exchange.CareContextRepository.Offer;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.exchange.internal.hie.HieTransport.Message;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.api.PatientSummaries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * IDC-057 patient-initiated linking (ABDM M2, HIP side): discover, link/init and link/confirm callbacks. Each is acknowledged by the controller (202) and
 * answered to the gateway afterwards through {@link HieTransport} (operation on-discover / on-init / on-confirm). Matching is by exact ABHA only (number and/or
 * address of this clinic's patient, nothing fuzzy; ids that disagree match nobody). A clinic with ABDM off or unverified is never resolved (the callback is
 * dropped), an opted-out patient and an unknown ABHA get the same "no match" answer. What a patient may link is her own care contexts that are not linked yet.
 * A link reference is random, bound to one patient and the references offered, expires and works once. No @Transactional here: the clinic is resolved first, then
 * the work runs in TenantScope, then the answer goes out. Never logs a body, a name or an identifier.
 * shortcut: authenticationType MEDIATE (the gateway authenticates the patient) and the body shapes follow the published v3 contract, not a sandbox recording (DEP-05).
 */
@Service
class CareContextCallbackService {

    static final Duration LINK_TTL = Duration.ofMinutes(15);
    static final String HI_TYPE = "OPConsultation";
    private static final int MAX_REFS = 50;
    private static final Logger log = LoggerFactory.getLogger(CareContextCallbackService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    record Identifier(String type, String value) {
    }

    private final CareContextRepository repo;
    private final LabExchangeRepository optOuts;
    private final JdbcTemplate jdbc;
    private final HealthIds healthIds;
    private final PatientRefs patientRefs;
    private final PatientSummaries patients;
    private final TenantScope scope;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final HieTransport transport;
    private final ObjectMapper json;
    private final ExecutorService replies = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "abdm-care-context-reply");
        t.setDaemon(true);
        return t;
    });

    CareContextCallbackService(CareContextRepository repo, LabExchangeRepository optOuts, JdbcTemplate jdbc, HealthIds healthIds, PatientRefs patientRefs,
                               PatientSummaries patients, TenantScope scope, TenantContext tenantContext, ClinicClock clock, AuditService audit, EventPublisher events,
                               HieTransport transport, ObjectMapper json) {
        this.repo = repo;
        this.optOuts = optOuts;
        this.jdbc = jdbc;
        this.healthIds = healthIds;
        this.patientRefs = patientRefs;
        this.patients = patients;
        this.scope = scope;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.transport = transport;
        this.json = json;
    }

    /** @return the body answered to the gateway; empty when no enabled, verified clinic owns the facility id (the callback is acknowledged and dropped) */
    Optional<Map<String, Object>> discover(String hipId, String requestId, String transactionId, String abhaAddress, List<Identifier> verified) {
        return run("on-discover", hipId, requestId, transactionId, () -> discoverIn(abhaAddress, verified));
    }

    @Transactional
    Map<String, Object> discoverIn(String abhaAddress, List<Identifier> verified) {
        String number = verified.stream().filter(i -> i != null && i.type() != null && i.value() != null && isNumber(i.type())).map(Identifier::value).findFirst().orElse(null);
        String address = abhaAddress != null && !abhaAddress.isBlank() ? abhaAddress : verified.stream().filter(i -> i != null && i.type() != null && i.value() != null
                && "ABHA_ADDRESS".equalsIgnoreCase(i.type())).map(Identifier::value).findFirst().orElse(null);
        UUID patient = healthIds.patientByAbha(number, address).orElse(null);
        if (patient == null || optOuts.optedOut(tenantContext.current(), patient)) return noMatch();
        List<Offer> offers = repo.offers(tenantContext.current(), patient);
        if (offers.isEmpty()) return noMatch();
        List<Map<String, Object>> contexts = new ArrayList<>();
        offers.forEach(o -> contexts.add(Map.of("referenceNumber", o.reference(), "display", o.display())));
        String display = patients.find(patient).map(p -> mask(p.name())).orElse("Patient");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("patient", Map.of("referenceNumber", patientRefs.refFor(patient), "display", display, "careContexts", contexts, "hiType", HI_TYPE, "count", contexts.size()));
        record(patient, "exchange.abdm_discovered", Map.of("careContexts", contexts.size()));
        return out;
    }

    Optional<Map<String, Object>> init(String hipId, String requestId, String transactionId, String abhaAddress, String patientRef, List<String> references) {
        return run("on-init", hipId, requestId, transactionId, () -> initIn(requestId, abhaAddress, patientRef, references));
    }

    @Transactional
    Map<String, Object> initIn(String requestId, String abhaAddress, String patientRef, List<String> references) {
        UUID tenant = tenantContext.current();
        if (patientRef == null || abhaAddress == null || references == null || references.isEmpty() || references.size() > MAX_REFS || references.stream().anyMatch(r -> r == null || r.isBlank() || r.length() > 100)) {
            return failure("invalid-link");
        }
        UUID patient = patientRefs.patientIdFor(patientRef).orElse(null);
        String address = patient == null ? null : healthIds.ofPatient(patient).abhaAddress();
        if (patient == null || address == null || !address.equalsIgnoreCase(abhaAddress.strip()) || optOuts.optedOut(tenant, patient)) return failure("no-match");
        String[] refs = references.stream().map(String::strip).distinct().toArray(String[]::new);
        if (repo.offersAmong(tenant, patient, refs).size() != refs.length) return failure("no-match"); // an unknown, foreign or already linked reference
        String linkRef = HexFormat.of().formatHex(randomBytes());
        Instant now = clock.now();
        if (!repo.insertLinkRequest(tenant, requestId, linkRef, patient, refs, now.plus(LINK_TTL))) { // a repeated init: the same reference again
            linkRef = repo.linkRefOf(tenant, requestId).orElse(linkRef);
        }
        return new LinkedHashMap<>(Map.of("link", Map.of("referenceNumber", linkRef, "authenticationType", "MEDIATE",
                "meta", Map.of("communicationMedium", "MOBILE", "communicationExpiry", now.plus(LINK_TTL).toString()))));
    }

    Optional<Map<String, Object>> confirm(String hipId, String requestId, String transactionId, String linkRef, String token) {
        return run("on-confirm", hipId, requestId, transactionId, () -> confirmIn(linkRef, token));
    }

    @Transactional
    Map<String, Object> confirmIn(String linkRef, String token) {
        UUID tenant = tenantContext.current();
        if (linkRef == null || linkRef.isBlank() || linkRef.length() > 100 || token == null || token.isBlank()) return failure("invalid-link");
        Instant now = clock.now();
        CareContextRepository.LinkRequest req = repo.useLinkRequest(tenant, linkRef.strip(), now).orElse(null); // single use, expires
        if (req == null || optOuts.optedOut(tenant, req.patientId())) return failure("no-match");
        List<Offer> linked = repo.linkAmong(tenant, req.patientId(), req.references(), now);
        if (linked.isEmpty()) return failure("no-match");
        List<Map<String, Object>> contexts = new ArrayList<>();
        for (Offer o : linked) {
            contexts.add(Map.of("referenceNumber", o.reference(), "display", o.display()));
            audit.record(tenant, "system", null, "Health exchange", "system", null, "exchange.care_context_linked", "encounter", o.encounterId(), null, Map.of("by", "patient"));
            events.publish(tenant, DomainEventType.IDENTITY_ABDM_CARE_CONTEXT_LINKED, o.id(), Map.of("encounterId", o.encounterId()));
        }
        return new LinkedHashMap<>(Map.of("patient", Map.of("referenceNumber", patientRefs.refFor(req.patientId()), "careContexts", contexts)));
    }

    private Optional<Map<String, Object>> run(String operation, String hipId, String requestId, String transactionId, java.util.function.Supplier<Map<String, Object>> work) {
        UUID tenant = jdbc.queryForObject("SELECT abdm_tenant_for_hfr(?)", UUID.class, hipId);
        if (tenant == null) {
            log.warn("abdm care-context callback for an unknown or disabled facility id ignored");
            return Optional.empty();
        }
        Map<String, Object> body;
        try {
            body = scope.run(tenant, work);
        } catch (RuntimeException e) { // identifiers only: the cause may hold patient values
            log.warn("abdm {} failed for tenant {} ({})", operation, tenant, e.getClass().getSimpleName()); // log-phi-ok: exception class name
            body = failure("unavailable");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("operation", operation);
        out.put("transactionId", transactionId);
        out.putAll(body);
        out.put("response", Map.of("requestId", requestId));
        Map<String, Object> reply = out;
        replies.execute(() -> answer(tenant, requestId, reply));
        return Optional.of(reply);
    }

    private void answer(UUID tenant, String requestId, Map<String, Object> body) {
        try {
            transport.send(new Message(tenant, "abdm", "application/json", requestId, json.writeValueAsString(body)));
        } catch (RuntimeException e) {
            log.warn("abdm care-context answer not delivered ({})", e.getClass().getSimpleName()); // the gateway callback is not retried by the patient app // log-phi-ok: exception class name
        }
    }

    private void record(UUID patient, String action, Map<String, Object> after) {
        UUID tenant = tenantContext.current();
        audit.record(tenant, "system", null, "Health exchange", "system", null, action, "patient", patient, null, after);
    }

    private static Map<String, Object> noMatch() {
        return failure("no-match");
    }

    /** The same answer for an unknown ABHA, an opted-out patient and nothing to link, so the callback does not reveal which. */
    private static Map<String, Object> failure(String reason) {
        return new LinkedHashMap<>(Map.of("error", Map.of("code", 1000, "message", "no-match".equals(reason) ? "No matching care contexts." : "The request could not be completed.")));
    }

    private static boolean isNumber(String type) {
        String t = type.toUpperCase(Locale.ROOT);
        return "ABHA_NUMBER".equals(t) || "HEALTH_NUMBER".equals(t);
    }

    /** "Asha Rao" -> "A*** R***": enough for the patient to recognise her own record in the ABHA app, not a name sent out in clear. */
    static String mask(String name) {
        if (name == null || name.isBlank()) return "Patient";
        StringBuilder sb = new StringBuilder();
        for (String w : name.strip().split("\\s+")) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(w, 0, w.offsetByCodePoints(0, 1)).append("***");
        }
        return sb.toString();
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return b;
    }
}
