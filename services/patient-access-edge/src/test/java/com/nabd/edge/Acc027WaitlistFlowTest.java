package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACC-027 in the chat: join from the booking flow's "no free day" dead end, the offer message, take / no thanks / expired / taken. */
class Acc027WaitlistFlowTest extends EdgeTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ConversationStore store;
    @Autowired ButtonTokens tokens;
    @Autowired ObjectMapper json;
    @Autowired WaitlistIntent waitlist;

    UUID tenant, doctor, entry;
    String contact;
    volatile String acceptAnswer;

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        doctor = UUID.randomUUID();
        entry = UUID.randomUUID();
        contact = "c" + UUID.randomUUID().toString().replace("-", "");
        UP.profiles.put(tenant.toString(), "{\"clinicName\":\"Waitlist\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[{\"doctorId\":\"" + doctor + "\",\"name\":\"Dr Shah W\"}]}");
        acceptAnswer = "200|{\"appointmentId\":\"" + UUID.randomUUID() + "\",\"status\":\"CONFIRMED\"}";
        UP.coreHook = (line, body) -> {
            if (line.startsWith("POST /waitlist/offers/" + entry + "/accept")) {
                String[] a = acceptAnswer.split("\\|", 2);
                return new String[]{a[0], a[1]};
            }
            if (line.startsWith("POST /waitlist/offers/" + entry + "/decline")) {
                return new String[]{"204", ""};
            }
            if (line.startsWith("POST /waitlist")) {
                return new String[]{"201", "{\"waitlistEntryId\":\"" + entry + "\",\"position\":2}"};
            }
            return null;
        };
        FlowHandler.Conversation c = store.load(tenant, "whatsapp", contact);
        store.commit(c, new FlowHandler.Outcome(c.state(), Map.of("who", "ref-asha", "doctorId", doctor.toString()), null), "seed-" + UUID.randomUUID());
    }

    void tap(String action) {
        String id = FakeUpstreams.id();
        UP.inbound(id, contact, "", tokens.issue(tenant, action, Duration.ofHours(1)));
        engine.process(tenant, id, "whatsapp", contact);
    }

    JsonNode last() {
        return json.readTree(UP.sent.get(UP.sent.size() - 1));
    }

    long calls(String prefix) {
        return UP.coreLog.stream().filter(l -> l.startsWith(prefix)).count();
    }

    void join() {
        tap("wl:j");
        assertTrue(last().path("text").asString().contains("number 2"), last().toString());
    }

    void offer() {
        waitlist.onOfferMade(tenant, entry.toString(), Instant.now().plus(Duration.ofHours(2)), Instant.now().plus(Duration.ofMinutes(15)));
        JsonNode m = last();
        assertTrue(m.path("text").asString().contains("slot has opened"), m.toString());
        assertEquals(2, m.path("buttons").size());
    }

    @Test
    void joinConfirmsInChatAndOffersGoToTheSameChat() {
        join();
        assertEquals(1, calls("POST /waitlist "), "one join call");
        assertTrue(UP.coreLog.stream().anyMatch(l -> l.contains("\"doctorId\":\"" + doctor + "\"") && l.contains("ref-asha")));
        offer();
    }

    @Test
    void anOfferForADeskEntryIsNotSent() {
        int before = UP.sent.size();
        waitlist.onOfferMade(tenant, UUID.randomUUID().toString(), Instant.now().plusSeconds(7200), Instant.now().plusSeconds(900));
        assertEquals(before, UP.sent.size());
    }

    @Test
    void takingTheOfferBooksIt() {
        join();
        offer();
        tap("wl:t:" + entry.toString().replace("-", ""));
        assertEquals(1, calls("POST /waitlist/offers/" + entry + "/accept"));
        assertTrue(last().path("text").asString().contains("confirmed"), last().toString());
    }

    @Test
    void anExpiredOfferSaysSoAndKeepsTheEntry() {
        join();
        offer();
        acceptAnswer = "410|{\"code\":\"OFFER_EXPIRED\"}";
        tap("wl:t:" + entry.toString().replace("-", ""));
        assertTrue(last().path("text").asString().contains("expired"), last().toString());
    }

    @Test
    void aLostRaceSaysAlreadyTakenAndStillOnTheWaitlist() {
        join();
        offer();
        acceptAnswer = "409|{\"code\":\"OFFER_TAKEN\"}";
        tap("wl:t:" + entry.toString().replace("-", ""));
        String t = last().path("text").asString();
        assertTrue(t.contains("already taken") && t.contains("still on the waitlist"), t);
    }

    @Test
    void noThanksDeclinesAtCore() {
        join();
        offer();
        tap("wl:n:" + entry.toString().replace("-", ""));
        assertEquals(1, calls("POST /waitlist/offers/" + entry + "/decline"));
        assertTrue(last().path("text").asString().contains("stay on the waitlist"));
    }

    @Test
    void anotherChatCannotTakeTheOffer() {
        join();
        offer();
        String other = "c" + UUID.randomUUID().toString().replace("-", "");
        String id = FakeUpstreams.id();
        UP.inbound(id, other, "", tokens.issue(tenant, "wl:t:" + entry.toString().replace("-", ""), Duration.ofHours(1)));
        engine.process(tenant, id, "whatsapp", other);
        assertEquals(0, calls("POST /waitlist/offers/"), "no call for a chat that never joined");
    }
}
