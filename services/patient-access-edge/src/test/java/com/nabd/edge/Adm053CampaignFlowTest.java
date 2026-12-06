package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADM-053: "CMP-IG-Oct" as a first message is remembered (one per chat, replaced by a newer link) and travels with the next booking to Core; ordinary text is not a tag. */
class Adm053CampaignFlowTest extends EdgeTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ObjectMapper json;
    @Autowired CampaignCaptures captures;
    @Autowired CoreClient core;

    UUID tenant;
    String contact;

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        contact = "c" + UUID.randomUUID().toString().replace("-", "");
    }

    String say(String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, contact, text, null);
        engine.process(tenant, id, "whatsapp", contact);
        return json.readTree(UP.sent.get(UP.sent.size() - 1)).path("text").asString();
    }

    String captured() {
        return superuser().query("select tag from campaign_captures where tenant_id = ?::uuid and contact_hash = ?", (rs, i) -> rs.getString(1), tenant.toString(), contact)
                .stream().findFirst().orElse(null);
    }

    @Test
    void aFirstMessageThatIsOnlyTheTagIsRemembered() {
        assertTrue(say("CMP-IG-Oct").contains("Send 'Hi'"));
        assertEquals("ig-oct", captured());
        assertEquals("ig-oct", captures.find(tenant, contact).orElseThrow());
        say("cmp-tt-1"); // a newer link replaces it: one per chat
        assertEquals("tt-1", captured());
    }

    @Test
    void ordinaryTextAndNonTagsAreNotCaptured() {
        say("hello");
        say("CMP-");
        say("cmp-a");
        say("please book cmp-ig-oct for me");
        assertEquals(null, captured());
    }

    @Test
    void anotherChatDoesNotSeeTheTagAndForgetClearsIt() {
        say("CMP-IG-Oct");
        assertTrue(captures.find(tenant, "someone-else").isEmpty());
        assertTrue(captures.find(UUID.randomUUID(), contact).isEmpty());
        captures.forget(tenant, contact);
        assertEquals(null, captured());
    }

    @Test
    void theTagTravelsWithTheBookingToCore() {
        UP.bookCalls.clear();
        core.bookFor(tenant, "k-" + UUID.randomUUID(), "pref-1", UUID.randomUUID(), Instant.parse("2030-01-01T10:00:00Z"), List.of(), null, null, "IG-Oct");
        core.bookFor(tenant, "k-" + UUID.randomUUID(), "pref-1", UUID.randomUUID(), Instant.parse("2030-01-01T10:15:00Z"), List.of(), null, null);
        assertTrue(UP.bookCalls.get(0).contains("\"campaignTag\":\"IG-Oct\""), UP.bookCalls.get(0));
        assertTrue(!UP.bookCalls.get(1).contains("campaignTag"), UP.bookCalls.get(1));
    }
}
