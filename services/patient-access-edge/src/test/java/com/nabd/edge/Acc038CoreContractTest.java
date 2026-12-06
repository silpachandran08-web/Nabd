package com.nabd.edge;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ACC-038 consumer contract (Pact file format, no extra dependency). The real {@link CoreClient} is driven against a server that answers from
 * api/contracts/patient-access-edge__core.pact.json; every request it sends must match a request in the file (method, path shape, mandatory
 * Idempotency-Key, body keys) and every answer in the file must parse into what the Edge reads. The Core side replays the same file in
 * Acc038PactProviderTest, so a Core change that breaks the Edge fails Core's build.
 */
class Acc038CoreContractTest {

    static final Path PACT = Path.of("../../api/contracts/patient-access-edge__core.pact.json");
    static final ObjectMapper JSON = new ObjectMapper();
    static final UUID TID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    static final String HASH = "a".repeat(64);

    static HttpServer server;
    static CoreClient client;
    static JsonNode pact;
    static final List<String> seen = new CopyOnWriteArrayList<>();      // "METHOD path key=<Idempotency-Key>|auth=<present> body"
    static volatile String answerFor = "";                             // the interaction description the next call is answered from

    @BeforeAll
    static void start() throws Exception {
        pact = JSON.readTree(Files.readString(PACT));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " key=" + ex.getRequestHeaders().getFirst("Idempotency-Key")
                    + "|auth=" + (ex.getRequestHeaders().getFirst("Authorization") != null) + " " + body);
            JsonNode i = interaction(answerFor);
            byte[] out = JSON.writeValueAsString(i.path("response").path("body")).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(i.path("response").path("status").asInt(), out.length == 0 ? -1 : out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        client = new CoreClient(new EdgeProperties("in", "http://127.0.0.1:" + server.getAddress().getPort(), "service-token-example", "", "", "", "", 20, 600, 30, 300, 2000,
                "edge-1", "", 120, List.of(), Map.of(), Map.of()), JSON);
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    static JsonNode interaction(String description) {
        for (JsonNode i : pact.path("interactions")) {
            if (description.equals(i.path("description").asString())) {
                return i;
            }
        }
        throw new IllegalArgumentException("no interaction: " + description);
    }

    /** The last request the client sent must match the interaction's request: method, path shape, mandatory headers, body keys. */
    static void assertSentMatches(String description) throws Exception {
        JsonNode req = interaction(description).path("request");
        String line = seen.get(seen.size() - 1);
        String path = req.path("path").asString().replace("{tid}", TID.toString()).replace("{phoneHash}", HASH);
        Pattern p = Pattern.compile("^" + Pattern.quote(req.path("method").asString() + " " + path) + " key=(\\S*)\\|auth=true (.*)$", Pattern.DOTALL);
        var m = p.matcher(line);
        assertTrue(m.matches(), "request " + line + " does not match " + req.path("method").asString() + " " + path);
        if (req.path("headers").has("Idempotency-Key")) {
            assertFalse(m.group(1).isBlank() || "null".equals(m.group(1)), "POST without Idempotency-Key: " + line);
        }
        if (req.has("body")) {
            JsonNode sent = JSON.readTree(m.group(2));
            for (String k : req.path("body").propertyNames()) {
                assertTrue(sent.has(k), "body key " + k + " missing: " + line);
            }
        }
    }

    @Test
    void householdOfAVerifiedPhoneParsesIntoMembers() throws Exception {
        answerFor = "the household of a verified phone";
        List<CoreClient.Member> members = client.household(TID, HASH);
        assertSentMatches(answerFor);
        assertEquals(1, members.size());
        JsonNode expected = interaction(answerFor).path("response").path("body").path("members").get(0);
        assertEquals(new CoreClient.Member(expected.path("patientRef").asString(), expected.path("firstName").asString(), expected.path("years").asInt(), expected.path("relation").asString()), members.get(0));
    }

    @Test
    void anUnknownPhoneIsAnEmptyHousehold() throws Exception {
        answerFor = "the household of a phone Core does not know";
        assertTrue(client.household(TID, HASH).isEmpty());
        assertSentMatches(answerFor);
    }

    @Test
    void addingAChildSendsTheKeyAndReadsThePatientRef() throws Exception {
        answerFor = "add a child from chat";
        String ref = client.addDependant(TID, HASH, UUID.randomUUID().toString(), "Aarav", LocalDate.now().minusYears(6), "male");
        assertSentMatches(answerFor);
        assertEquals(interaction(answerFor).path("response").path("body").path("patientRef").asString(), ref);
    }

    @Test
    void anAdultDobIsReportedAsNotAMinor() throws Exception {
        answerFor = "add an adult as a dependant is refused";
        assertThrows(CoreClient.NotAMinor.class, () -> client.addDependant(TID, HASH, UUID.randomUUID().toString(), "Old", LocalDate.now().minusYears(30), "male"));
        assertSentMatches(answerFor);
    }

    @Test
    void theBookingProfileParses() throws Exception {
        answerFor = "the booking profile of the clinic";
        CoreClient.Profile p = client.profile(TID);
        assertSentMatches(answerFor);
        assertEquals("Example Clinic", p.clinicName());
        assertEquals("Asia/Kolkata", p.timeZone());
        assertNotNull(p.doctors());
    }

    @Test
    void everyInteractionInTheFileIsExercisedByATestHere() {
        List<String> described = new ArrayList<>();
        pact.path("interactions").forEach(i -> described.add(i.path("description").asString()));
        assertEquals(5, described.size(), "add the new interaction to this class: " + described);
    }
}
