package com.nabd.hms.clinical;

import com.nabd.hms.common.TenantContext;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.nabd.hms.clinical.AllergyModels.AllergyRow;

/**
 * CLN-035: POST /cds/rx-check on the Clinical Intelligence service. Fail-safe contract: this returns a result ONLY for a
 * well-formed 200 inside the budget; anything else (blank base-url, open circuit, timeout, 4xx/5xx, unreadable or unknown
 * answer) is {@link Optional#empty()} and the caller checks locally. It never returns "no findings" for a call it could not make.
 * The body is an allow-list built here: age band, sex, pregnancy status, coded allergy ids, medicine text/ids. No name,
 * phone, MRN, ABHA or national id exists in what this class can see. The service-to-service mTLS identity is the platform's
 * (ingress / cell trust), not configured in code. The call runs on a worker so the budget is a hard cap and the shared
 * client's no-open-transaction guard sees no transaction (the caller's own transaction waits at most the budget).
 */
@Component
class ClinicalIntelligenceClient {

    static final String PROVIDER = "clinical-intelligence";
    private static final Logger log = LoggerFactory.getLogger(ClinicalIntelligenceClient.class);
    private static final java.util.Set<String> KINDS = java.util.Set.of(RxSafetyChecks.KIND_ALLERGY, RxSafetyChecks.KIND_PREGNANCY, RxSafetyChecks.KIND_CONTROLLED);
    private static final java.util.Set<String> SEVERITIES = java.util.Set.of("severe", "moderate", "mild", "caution");

    /** findings are already mapped to the port's Finding; ruleVersions = ruleId to ruleVersion plus "kb". */
    record Result(List<RxSafetyService.Finding> findings, Map<String, String> ruleVersions, String requestHash) {
    }

    private final ResilientHttpClient http;
    private final TenantContext tenant;
    private final ObjectMapper json;
    private final String baseUrl;
    private final long budgetMs;
    private final RestClient client;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
            Executors.defaultThreadFactory());

    @Autowired
    ClinicalIntelligenceClient(ResilientHttpClient http, TenantContext tenant, ObjectMapper json,
                               @Value("${app.clinical-intelligence.base-url:}") String baseUrl,
                               @Value("${app.clinical-intelligence.budget-ms:800}") long budgetMs) {
        this.http = http;
        this.tenant = tenant;
        this.json = json;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.budgetMs = budgetMs;
        this.client = this.baseUrl.isEmpty() ? null : http.builder(PROVIDER).build();
        pool.setThreadFactory(r -> {
            Thread t = Executors.defaultThreadFactory().newThread(r);
            t.setDaemon(true);
            return t;
        });
    }

    boolean enabled() {
        return client != null;
    }

    /** The whole call, or empty = "use the local rules". Never throws. */
    Optional<Result> check(List<String> lineTexts, DrugCoding.Codes codes, List<AllergyRow> allergies,
                           PrescriptionRepository.PatientProfile profile, LocalDate today) {
        if (client == null || http.isOpen(PROVIDER)) {
            return Optional.empty();
        }
        try {
            UUID tenantId = tenant.current();
            Map<String, Object> body = body(tenantRef(tenantId), lineTexts, codes, allergies, profile, today);
            String hash = sha256(json.writeValueAsString(body));
            Map<String, Object> sent = new LinkedHashMap<>();
            sent.put("requestId", UUID.randomUUID().toString());
            sent.putAll(body);
            Future<String> call = pool.submit(() -> client.post().uri(baseUrl + "/cds/rx-check")
                    .contentType(MediaType.APPLICATION_JSON).body(sent).retrieve().body(String.class));
            String answer;
            try {
                answer = call.get(budgetMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                call.cancel(true);
                return Optional.empty();
            } catch (ExecutionException e) {
                return Optional.empty(); // 4xx/5xx, IO error, open circuit: the shared client already counted it
            }
            return parse(answer, lineTexts.size(), hash);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (RuntimeException e) {
            log.warn("reason=cds_unavailable: {}", e.getClass().getSimpleName()); // class only: nothing from the request // log-phi-ok: exception class name
            return Optional.empty();
        }
    }

    /** The allow-listed request body without requestId (so the hash is stable and the id is not part of it). */
    static Map<String, Object> body(String tenantRef, List<String> lineTexts, DrugCoding.Codes codes, List<AllergyRow> allergies,
                                    PrescriptionRepository.PatientProfile profile, LocalDate today) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("ageBand", profile == null || profile.dob() == null ? "unknown" : ageBand(Period.between(profile.dob(), today).getYears()));
        ctx.put("sex", profile == null || profile.gender() == null ? "unknown" : profile.gender());
        ctx.put("pregnancy", profile == null || profile.pregnancyStatus() == null ? "unknown" : profile.pregnancyStatus());
        TreeSet<String> allergyIds = new TreeSet<>();
        for (AllergyRow a : allergies) {
            if (a.allergenIngredientId() != null) {
                allergyIds.add(a.allergenIngredientId());
            }
            if (a.allergenClassId() != null) {
                allergyIds.add(a.allergenClassId());
            }
        }
        ctx.put("allergies", new ArrayList<>(allergyIds));
        ctx.put("activeMeds", List.of()); // shortcut: interactions stay local (RxInteractionRules), so no active-medicine ids leave; send them when the service owns DDI
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < lineTexts.size(); i++) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("ref", String.valueOf(i));
            line.put("text", lineTexts.get(i));
            if (i == 0 && codes != null) { // ids of the coded product (ref 0 = the generic/drug line)
                line.put("ingredientIds", new TreeSet<>(codes.ingredientIds()));
                line.put("classIds", new TreeSet<>(codes.classIds()));
            }
            lines.add(line);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenantRef", tenantRef);
        body.put("context", ctx);
        body.put("lines", lines);
        return body;
    }

    /** Ten-year bands; the service contract names "age band" without values (decision pending), these are the placeholder. */
    static String ageBand(int years) {
        if (years < 0) {
            return "unknown";
        }
        return years >= 90 ? "90+" : (years / 10 * 10) + "-" + (years / 10 * 10 + 9);
    }

    static String tenantRef(UUID tenantId) {
        return sha256("tenant:" + tenantId);
    }

    private Optional<Result> parse(String answer, int lineCount, String hash) {
        try {
            JsonNode root = json.readTree(answer);
            JsonNode found = root.path("findings");
            if (!found.isArray() || !root.path("kbVersion").isString() || root.path("kbVersion").asString().isBlank()) {
                return Optional.empty();
            }
            List<RxSafetyService.Finding> out = new ArrayList<>();
            Map<String, String> versions = new TreeMap<>();
            versions.put("kb", root.path("kbVersion").asString());
            for (JsonNode f : found) {
                String kind = f.path("kind").asString("");
                String severity = f.path("severity").asString("");
                String ruleId = f.path("ruleId").asString("");
                String ruleVersion = f.path("ruleVersion").asString("");
                String message = f.path("message").asString("");
                int ref = f.path("lineRef").asString("").matches("\\d{1,3}") ? Integer.parseInt(f.path("lineRef").asString()) : -1;
                if (!KINDS.contains(kind) || !SEVERITIES.contains(severity) || ruleId.isBlank() || ruleVersion.isBlank()
                        || message.isBlank() || ref < 0 || ref >= lineCount) {
                    return Optional.empty(); // a finding this build cannot place: do not guess, check locally
                }
                versions.put(ruleId, ruleVersion);
                boolean decide = !RxSafetyChecks.KIND_ALLERGY.equals(kind) || "severe".equals(severity); // same rule as the local checks
                if (out.stream().noneMatch(x -> x.kind().equals(kind) && RxSafetyService.sameMatch(x.matched(), ruleId))) {
                    out.add(new RxSafetyService.Finding(kind, severity, message, ruleId, decide));
                }
            }
            return Optional.of(new Result(out, versions, hash));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String sha256(String s) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
