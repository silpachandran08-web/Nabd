package com.nabd.edge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** COM-058: 'complain' in chat: category by tap, the words in one call to Core, the public reference shown at once; the words are never kept here. */
class Com058ComplaintFlowTest extends EdgeTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ObjectMapper json;

    UUID tenant;
    String contact;
    volatile String[] household;
    volatile java.util.function.Function<String, String[]> complaint = body -> new String[]{"201", "{\"complaintRef\":\"CMP-1A2B3C4D\"}"};

    java.util.List<String> posts() {
        return UP.coreLog.stream().filter(l -> l.startsWith("POST /complaints")).toList();
    }

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        contact = "c" + UUID.randomUUID().toString().replace("-", "");
        household = new String[]{"200", "{\"members\":[{\"patientRef\":\"pref-7\",\"firstName\":\"Asha\",\"years\":30,\"relation\":\"self\"}]}"};
        UP.coreLog.clear();
        complaint = body -> new String[]{"201", "{\"complaintRef\":\"CMP-1A2B3C4D\"}"}; // one test instance serves every test
                UP.coreHook = (line, body) -> line.startsWith("GET /households/") ? household : line.startsWith("POST /complaints") ? complaint.apply(body) : null;
    }

    @AfterEach
    void unhook() {
        UP.coreHook = null;
    }

    String say(String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, contact, text, null);
        engine.process(tenant, id, "whatsapp", contact);
        return json.readTree(UP.sent.get(UP.sent.size() - 1)).path("text").asString();
    }

    /** Taps the button of the last reply with this title (the payload is the signed token the Edge put there). */
    String tap(String title) {
        var buttons = json.readTree(UP.sent.get(UP.sent.size() - 1)).path("buttons");
        String payload = null;
        for (var b : buttons) {
            if (title.equals(b.path("title").asString())) {
                payload = b.path("id").asString();
            }
        }
        assertTrue(payload != null, "no button " + title);
        String id = FakeUpstreams.id();
        UP.inbound(id, contact, "", payload);
        engine.process(tenant, id, "whatsapp", contact);
        return json.readTree(UP.sent.get(UP.sent.size() - 1)).path("text").asString();
    }

    @Test
    void complainAsksForTheCategoryThenTheWordsAndShowsTheReference() {
        assertTrue(say("I want to complain").contains("What is your complaint about"));
        assertTrue(tap("Billing").contains("tell us what happened"));
        String reply = say("The bill had a charge I did not agree to");
        assertTrue(reply.contains("CMP-1A2B3C4D") && reply.contains("keep the reference"), reply);
        assertEquals(1, posts().size());
        String call = posts().get(0);
        assertTrue(call.contains("\"patientRef\":\"pref-7\"") && call.contains("\"category\":\"billing\"") && call.contains("The bill had a charge") && call.contains("key=complaint:"), call);
        assertTrue(call.startsWith("POST /complaints"), call);
        assertFalse(superuser().queryForObject("select context::text from conversations where tenant_id = ?::uuid and contact_hash = ?", String.class, tenant.toString(), contact).contains("charge"));
    }

    @Test
    void aPrivacyConcernIsSentAsPrivacyAndAnUnknownTapAsksAgain() {
        say("complaint");
        assertTrue(say("hello").contains("tap one of the buttons"));
        tap("Privacy concern");
        say("Someone saw my file");
        assertTrue(posts().get(0).contains("\"category\":\"privacy\""));
    }

    @Test
    void anUnregisteredNumberIsAskedToRegisterFirstAndCoreIsNotCalled() {
        household = new String[]{"404", "{}"};
        assertTrue(say("complaint").contains("register with the clinic first"));
        assertTrue(posts().isEmpty());
    }

    @Test
    void emptyAndTooLongTextAreAskedAgainAndCoreRefusalIsToldPlainly() {
        say("complain");
        tap("Service or staff");
        assertTrue(say("   ").contains("Please type what happened"));
        assertTrue(say("x".repeat(1001)).contains("too long"));
        assertTrue(posts().isEmpty());
        complaint = body -> new String[]{"404", "{}"};
        assertTrue(say("The waiting room was dirty").contains("contact the clinic"));
    }
}
