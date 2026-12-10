package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACC-006 in the chat: the offered times arrive as buttons; a tap books through Core; a taken time is answered with the remaining offered times. */
class Acc006ChangeOfferFlowTest extends EdgeTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ConversationStore store;
    @Autowired ButtonTokens tokens;
    @Autowired ObjectMapper json;
    @Autowired ChangeOfferIntent offers;
    @Autowired EtaNotifications notifications;

    UUID tenant, offer, appointment;
    String contact;
    Instant t1, t2, t3, t4;
    volatile String acceptAnswer;

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        offer = UUID.randomUUID();
        appointment = UUID.randomUUID();
        contact = "c" + UUID.randomUUID().toString().replace("-", "");
        Instant base = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        t1 = base;
        t2 = base.plus(30, ChronoUnit.MINUTES);
        t3 = base.plus(60, ChronoUnit.MINUTES);
        t4 = base.plus(90, ChronoUnit.MINUTES);
        UP.profiles.put(tenant.toString(), "{\"clinicName\":\"Zephyr Acc006 Clinic\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[]}");
        acceptAnswer = "200|{\"newAppointmentId\":\"" + UUID.randomUUID() + "\",\"status\":\"CONFIRMED\"}";
        UP.coreHook = (line, body) -> {
            if (line.startsWith("POST /change-offers/" + offer + "/accept")) {
                String[] a = acceptAnswer.split("\\|", 2);
                return new String[]{a[0], a[1]};
            }
            return null;
        };
        FlowHandler.Conversation c = store.load(tenant, "whatsapp", contact);
        store.commit(c, new FlowHandler.Outcome(c.state(), Map.of("who", "ref-asha"), null), "seed-" + UUID.randomUUID());
        notifications.track(tenant, appointment.toString(), contact, "ref-asha");
    }

    @org.junit.jupiter.api.AfterEach
    void resetCoreHook() {
        UP.coreHook = null; // the shared fake Core must not keep this test's script (it broke ConsentFlowTest/RegistrationFlowTest by consuming request bodies)
    }

    JsonNode last() {
        return json.readTree(UP.sent.get(UP.sent.size() - 1));
    }

    long calls(String prefix) {
        return UP.coreLog.stream().filter(l -> l.startsWith(prefix)).count();
    }

    void tap(String contactHash, String action) {
        String id = FakeUpstreams.id();
        UP.inbound(id, contactHash, "", tokens.issue(tenant, action, Duration.ofHours(1)));
        engine.process(tenant, id, "whatsapp", contactHash);
    }

    String btn(Instant s) {
        return "co:" + offer.toString().replace("-", "") + ":" + s.getEpochSecond();
    }

    void send() {
        assertTrue(offers.onOffer(tenant, appointment.toString(), offer.toString(), List.of(t1, t2, t3)));
        JsonNode m = last();
        assertEquals(3, m.path("buttons").size(), m.toString());
        assertFalse(m.path("text").asString().matches("(?is).*(diagnos|reason|doctor).*"), "dates and times only");
    }

    @Test
    void theOfferGoesToTheChatThatHoldsTheAppointment_andAnUnknownAppointmentIsLeftToTheDesk() {
        send();
        int before = UP.sent.size();
        assertFalse(offers.onOffer(tenant, UUID.randomUUID().toString(), offer.toString(), List.of(t1)));
        assertEquals(before, UP.sent.size(), "no chat on record: nothing is sent");
    }

    @Test
    void tappingATimeBooksItAtCoreOnce() {
        send();
        tap(contact, btn(t2));
        assertEquals(1, calls("POST /change-offers/" + offer + "/accept"));
        assertTrue(UP.coreLog.stream().anyMatch(l -> l.contains(t2.toString())));
        assertTrue(last().path("text").asString().contains("confirmed"), last().toString());
    }

    @Test
    void aTakenTimeIsAnsweredWithTheRemainingOfferedTimesOnly() {
        send();
        acceptAnswer = "409|{\"code\":\"SLOT_TAKEN\",\"nextAlternative\":\"" + t4 + "\"}";
        tap(contact, btn(t1));
        JsonNode m = last();
        assertTrue(m.path("text").asString().contains("just taken"), m.toString());
        assertEquals(2, m.path("buttons").size(), "t2 and t3 only: Core's accept() refuses a time outside the original offer (RC8-D3)");
        assertTrue(!m.path("buttons").toString().contains(String.valueOf(t4.getEpochSecond())), m.toString());
        acceptAnswer = "200|{\"newAppointmentId\":\"" + UUID.randomUUID() + "\",\"status\":\"CONFIRMED\"}";
        tap(contact, btn(t2));
        assertTrue(last().path("text").asString().contains("confirmed"), last().toString());
        assertEquals(2, calls("POST /change-offers/" + offer + "/accept"));
        tap(contact, btn(t4)); // the synthetic time was never offered
        assertEquals(2, calls("POST /change-offers/" + offer + "/accept"));
    }

    @Test
    void anExpiredOfferSaysSo() {
        send();
        acceptAnswer = "410|{\"code\":\"OFFER_EXPIRED\"}";
        tap(contact, btn(t1));
        assertTrue(last().path("text").asString().contains("no longer open"), last().toString());
    }

    @Test
    void aTimeThatWasNeverOfferedAndAnotherChatCannotBook() {
        send();
        tap(contact, btn(t4));
        String other = "c" + UUID.randomUUID().toString().replace("-", "");
        tap(other, btn(t1));
        assertEquals(0, calls("POST /change-offers/"), "no call for a time not offered or for a chat that never got the offer");
    }
}
