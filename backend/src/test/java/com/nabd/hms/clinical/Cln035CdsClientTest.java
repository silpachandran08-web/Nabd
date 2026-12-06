package com.nabd.hms.clinical;

import com.nabd.hms.common.TenantContext;
import com.nabd.hms.shared.integration.ExternalCallGuard;
import com.nabd.hms.shared.integration.IntegrationProperties;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static com.nabd.hms.clinical.AllergyModels.AllergyRow;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-035: the Clinical Intelligence client, the port's fallback and the signing stamp, against a local stand-in for
 * POST /cds/rx-check (NOT the real service: it is not in this repository). Pure JUnit, no database.
 */
class Cln035CdsClientTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalDate TODAY = LocalDate.of(2026, 1, 1);
    private static final PrescriptionRepository.PatientProfile PROFILE =
            new PrescriptionRepository.PatientProfile("female", LocalDate.of(1995, 6, 1), "pregnant");

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final AtomicInteger hits = new AtomicInteger();
    private volatile long delayMs;
    private volatile int status = 200;
    private volatile String answer;

    @BeforeEach
    void start() throws Exception {
        answer = reply("0", "pregnancy", "caution", "RX-PREG-1", "2.1", "Avoid in pregnancy");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cds/rx-check", ex -> {
            hits.incrementAndGet();
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ignored) {
                // the client gave up
            }
            respond(ex, status, answer);
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    static String reply(String ref, String kind, String severity, String ruleId, String version, String message) {
        return "{\"findings\":[{\"lineRef\":\"" + ref + "\",\"kind\":\"" + kind + "\",\"severity\":\"" + severity + "\",\"ruleId\":\"" + ruleId
                + "\",\"ruleVersion\":\"" + version + "\",\"message\":\"" + message + "\",\"source\":\"cds\"}],\"kbVersion\":\"KB-2026-01\"}";
    }

    private static void respond(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
        } catch (IOException gone) {
            // the client already timed out
        } finally {
            ex.close();
        }
    }

    private CdsRxSafetyService service(String baseUrl) {
        IntegrationProperties ip = new IntegrationProperties(2000, 5000, 5, 30,
                Map.of("clinical-intelligence", new IntegrationProperties.Provider(300, 700)));
        ResilientHttpClient http = new ResilientHttpClient(ip, new ExternalCallGuard(new MockEnvironment()), Clock.systemUTC());
        TenantContext tenant = Mockito.mock(TenantContext.class);
        Mockito.when(tenant.current()).thenReturn(UUID.fromString("00000000-0000-0000-0000-0000000000a1"));
        clientRef = new ClinicalIntelligenceClient(http, tenant, JSON, baseUrl, 800);
        return new CdsRxSafetyService(new LocalRulesRxSafetyService(), clientRef);
    }

    private ClinicalIntelligenceClient clientRef;

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private List<RxSafetyService.Finding> line(CdsRxSafetyService s, String drug) {
        return s.checkLine(drug, null, null, List.of(), PROFILE, SafetyDictionaryFixtures.IN, TODAY);
    }

    @Test
    void aFastServiceAnswersAndTheRunIsStampedRemote() {
        delayMs = 300;
        CdsRxSafetyService s = service(url());
        try (CdsRun run = CdsRun.begin()) {
            List<RxSafetyService.Finding> f = line(s, "Warfarin 5 mg");
            assertThat(f).filteredOn(x -> "Avoid in pregnancy".equals(x.message())).singleElement().satisfies(x -> {
                assertThat(x.kind()).isEqualTo("pregnancy");
                assertThat(x.message()).isEqualTo("Avoid in pregnancy");
                assertThat(x.requiresDecision()).isTrue(); // fail-safe: same as the local pregnancy rule
            });
            assertThat(run.source()).isEqualTo("mixed"); // local rules always run too
            assertThat(run.ruleVersions()).containsEntry("RX-PREG-1", "2.1").containsEntry("kb", "KB-2026-01");
            assertThat(run.requestHashes()).hasSize(1);
        }
    }

    @Test
    void aSlowServiceFallsBackToTheLocalRulesWithin900msAndIsStampedLocal() {
        delayMs = 3000;
        CdsRxSafetyService s = service(url());
        try (CdsRun run = CdsRun.begin()) {
            long t0 = System.nanoTime();
            List<RxSafetyService.Finding> f = line(s, "Warfarin 5 mg");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(ms).isLessThan(900);
            assertThat(f).isEqualTo(new LocalRulesRxSafetyService().checkLine("Warfarin 5 mg", null, null, List.of(), PROFILE, SafetyDictionaryFixtures.IN, TODAY));
            assertThat(run.source()).isEqualTo("local");
            assertThat(run.ruleVersions()).containsKey("localDictionary");
            // a slow service costs ONE budget per signing, not one per line
            int before = hits.get();
            line(s, "Paracetamol");
            assertThat(hits.get()).isEqualTo(before);
        }
    }

    @Test
    void fiveFailuresOpenTheCircuitAndNoRemoteCallIsMadeAfterwards() {
        status = 503;
        CdsRxSafetyService s = service(url());
        for (int i = 0; i < 5; i++) {
            assertThat(line(s, "Warfarin 5 mg")).as("fail-safe: the local finding, never nothing").isNotEmpty();
        }
        assertThat(hits.get()).isEqualTo(5);
        status = 200;
        assertThat(line(s, "Warfarin 5 mg")).isNotEmpty();
        assertThat(hits.get()).as("circuit open for 30 s: no call").isEqualTo(5);
    }

    @Test
    void anUnreadableOrUnknownAnswerIsNeverTrustedAndTheLocalRulesRun() {
        for (String bad : List.of("not json", "{}", "{\"findings\":[],\"kbVersion\":\"\"}",
                reply("0", "mystery", "severe", "R", "1", "x"), reply("9", "pregnancy", "severe", "R", "1", "x"),
                reply("0", "pregnancy", "extreme", "R", "1", "x"))) {
            answer = bad;
            try (CdsRun run = CdsRun.begin()) {
                assertThat(line(service(url()), "Warfarin 5 mg")).as(bad).isNotEmpty();
                assertThat(run.source()).as(bad).isEqualTo("local");
            }
        }
    }

    @Test
    void blankBaseUrlMeansLocalOnlyAndNoCall() {
        CdsRxSafetyService s = service("");
        try (CdsRun run = CdsRun.begin()) {
            assertThat(line(s, "Warfarin 5 mg")).isNotEmpty();
            assertThat(run.source()).isEqualTo("local");
        }
        assertThat(hits.get()).isZero();
    }

    @Test
    void aRemoteAnswerWithNoFindingsNeverHidesALocalSevereAllergy() {
        answer = "{\"findings\":[],\"kbVersion\":\"KB-2026-01\"}"; // the remote KB does not know the drug
        CdsRxSafetyService s = service(url());
        AllergyRow coded = new AllergyRow(UUID.randomUUID(), UUID.randomUUID(), "Penicillin", "severe", "anaphylaxis", true, null, Instant.EPOCH,
                "drug", null, null, null, null, null, false, "ING-PEN", null, List.of());
        try (CdsRun run = CdsRun.begin()) {
            List<RxSafetyService.Finding> f = s.checkLine("Moxclav 625", null, null, List.of(coded), null, SafetyDictionaryFixtures.IN, TODAY);
            assertThat(hits.get()).isEqualTo(1);
            assertThat(f).extracting(RxSafetyService.Finding::kind).contains("allergy");
            assertThat(run.source()).isEqualTo("mixed");
        }
    }

    @Test
    void aLineWithAnUncodedAllergyIsCheckedLocallyBecauseTheServiceMatchesIdsOnly() {
        CdsRxSafetyService s = service(url());
        AllergyRow uncoded = new AllergyRow(UUID.randomUUID(), UUID.randomUUID(), "Penicillin", "severe", "rash", true, null, Instant.EPOCH,
                "drug", null, null, null, null, null, false, null, null, List.of());
        try (CdsRun run = CdsRun.begin()) {
            List<RxSafetyService.Finding> f = s.checkLine("Moxclav 625", null, null, List.of(uncoded), null, SafetyDictionaryFixtures.IN, TODAY);
            assertThat(f).extracting(RxSafetyService.Finding::kind).contains("allergy");
            assertThat(run.source()).isEqualTo("local");
        }
        assertThat(hits.get()).isZero();
    }

    @Test
    void theRequestBodyIsAnAllowListWithNoPatientIdentifier() throws Exception {
        CdsRxSafetyService s = service(url());
        AllergyRow coded = new AllergyRow(UUID.randomUUID(), UUID.randomUUID(), "Asha Rao penicillin", "severe", "9800000001 MRN-77 ABHA 91-1234", true, null,
                Instant.EPOCH, "drug", null, null, null, null, null, false, "ING-1", "CLS-2", List.of());
        s.checkLine("Amoxicillin 500 mg", "Moxclav", new DrugCoding.Codes(Set.of("ING-9"), Set.of("CLS-3")), List.of(coded), PROFILE,
                SafetyDictionaryFixtures.IN, TODAY);
        assertThat(bodies).hasSize(1);
        JsonNode b = JSON.readTree(bodies.get(0));
        assertThat(b.propertyNames()).containsExactlyInAnyOrder("requestId", "tenantRef", "context", "lines");
        assertThat(b.path("context").propertyNames()).containsExactlyInAnyOrder("ageBand", "sex", "pregnancy", "allergies", "activeMeds");
        assertThat(b.path("context").path("ageBand").asString()).isEqualTo("30-39");
        assertThat(b.path("tenantRef").asString()).hasSize(64).doesNotContain("00000000-0000");
        for (JsonNode l : b.path("lines")) {
            assertThat(l.propertyNames()).isSubsetOf("ref", "text", "ingredientIds", "classIds");
        }
        assertThat(b.path("lines")).hasSize(2); // generic and brand text
        assertThat(bodies.get(0)).doesNotContain("Asha", "Rao", "9800000001", "MRN", "ABHA", "1995-06");
        assertThat(b.path("context").path("allergies").toString()).isEqualTo("[\"CLS-2\",\"ING-1\"]");
    }

    @Test
    void ageBands() {
        assertThat(ClinicalIntelligenceClient.ageBand(0)).isEqualTo("0-9");
        assertThat(ClinicalIntelligenceClient.ageBand(89)).isEqualTo("80-89");
        assertThat(ClinicalIntelligenceClient.ageBand(104)).isEqualTo("90+");
    }

    /** Shared fixtures run against the local rules and against the contract (stand-in answers built from the same expected
     * findings): kind, severity, message and requiresDecision survive the round trip identically. The real service is NOT
     * in this repository, so parity with ITS rules is not proven here. */
    @Test
    void sharedFixturesGiveIdenticalFindingsLocallyAndThroughTheContractMapping() {
        CdsRxSafetyService remote = service(url());
        List<String> drugs = List.of("Warfarin 5 mg", "Paracetamol 500mg", "Tramadol 50mg");
        for (String drug : drugs) {
            List<RxSafetyService.Finding> expected = new LocalRulesRxSafetyService().checkLine(drug, null, null, List.of(), PROFILE, SafetyDictionaryFixtures.IN, TODAY);
            answer = "{\"findings\":[" + String.join(",", expected.stream().map(f -> "{\"lineRef\":\"0\",\"kind\":\"" + f.kind() + "\",\"severity\":\"" + f.severity()
                    + "\",\"ruleId\":\"" + f.matched().replace("/", "-") + "\",\"ruleVersion\":\"1\",\"message\":\"" + f.message().replace("\"", "'")
                    + "\",\"source\":\"cds\"}").toList()) + "],\"kbVersion\":\"KB\"}";
            List<RxSafetyService.Finding> got = line(remote, drug);
            assertThat(got).as(drug).extracting(RxSafetyService.Finding::kind, RxSafetyService.Finding::severity, RxSafetyService.Finding::message, RxSafetyService.Finding::requiresDecision)
                    .containsExactlyElementsOf(expected.stream().map(f -> org.assertj.core.groups.Tuple.tuple(f.kind(), f.severity(), f.message().replace("\"", "'"), f.requiresDecision())).toList());
        }
    }
}
