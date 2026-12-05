package com.nabd.edge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** IDC-013: "Family" lists who may act for the phone's owner; Remove asks first, then Core revokes. IDC-010: Add starts the add-a-person steps. */
class FamilyFlowTest extends BookingTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ContactLanguage languages;
    @Autowired ObjectMapper json;

    private final String proxyId = UUID.randomUUID().toString();
    private final List<String> patches = new CopyOnWriteArrayList<>();
    private UUID tenant;
    private String hash;

    @AfterEach
    void reset() {
        UP.coreFirst = null;
    }

    private void setUp(String proxiesJson) {
        tenant = UUID.randomUUID();
        hash = "hash-" + UUID.randomUUID();
        UP.households.put(hash, new CopyOnWriteArrayList<>(List.of(FakeUpstreams.member("ref-me", "Asha", 36, "self"))));
        languages.save(tenant, "whatsapp", hash, "en");
        UP.coreFirst = ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/family/proxies")) {
                FakeUpstreams.reply(ex, 200, proxiesJson);
                return true;
            }
            if (path.contains("/family/proxies/")) {
                patches.add(path.substring(path.lastIndexOf('/') + 1) + " " + new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                FakeUpstreams.reply(ex, 200, "{}");
                return true;
            }
            return false;
        };
    }

    private void say(String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, hash, text, null);
        engine.process(tenant, id, "whatsapp", hash);
    }

    private JsonNode last() {
        return json.readTree(UP.sent.get(UP.sent.size() - 1));
    }

    private List<String> titles() {
        JsonNode m = last();
        List<String> t = new ArrayList<>();
        (m.has("rows") ? m.path("rows") : m.path("buttons")).forEach(b -> t.add(b.path("title").asString()));
        return t;
    }

    private void tap(String title) {
        JsonNode m = last();
        JsonNode opts = m.has("rows") ? m.path("rows") : m.path("buttons");
        int i = titles().indexOf(title);
        assertTrue(i >= 0, "no option " + title + " in " + titles());
        String id = FakeUpstreams.id();
        UP.inbound(id, hash, "", opts.get(i).path("id").asString());
        engine.process(tenant, id, "whatsapp", hash);
    }

    private String proxies(String status) {
        return "{\"proxies\":[{\"id\":\"" + proxyId + "\",\"caregiverFirstName\":\"Ravi\",\"relation\":\"spouse\",\"scope\":\"BOOK_ONLY\",\"status\":\"" + status + "\"}]}";
    }

    @Test
    void familyListsWhoCanActAndRemoveAsksThenRevokes() {
        setUp(proxies("active"));
        say("family");
        assertTrue(last().path("text").asString().contains("Ravi"), last().toString());
        assertTrue(titles().contains("Add a person") && titles().contains("Remove Ravi"), titles().toString());
        tap("Remove Ravi");
        assertTrue(patches.isEmpty(), "nothing changes before the confirm");
        assertTrue(titles().contains("Yes, remove"), titles().toString());
        tap("Yes, remove");
        assertEquals(1, patches.size());
        assertTrue(patches.get(0).startsWith(proxyId) && patches.get(0).contains("\"revoke\":true") && patches.get(0).contains("ref-me"), patches.get(0));
    }

    @Test
    void decliningTheConfirmChangesNothing() {
        setUp(proxies("active"));
        say("family");
        tap("Remove Ravi");
        tap("No, keep");
        assertTrue(patches.isEmpty());
        assertEquals("Nothing was changed.", last().path("text").asString());
    }

    @Test
    void aRevokedProxyIsNotListedAndNobodyElseShowsOnlyAdd() {
        setUp(proxies("revoked"));
        say("family");
        assertEquals(List.of("Add a person"), titles());
        assertFalse(last().path("text").asString().contains("Ravi"));
    }

    @Test
    void addAPersonStartsTheMemberSteps() {
        setUp(proxies("active"));
        say("family");
        tap("Add a person");
        assertEquals("Who would you like to add?", last().path("text").asString());
    }
}
