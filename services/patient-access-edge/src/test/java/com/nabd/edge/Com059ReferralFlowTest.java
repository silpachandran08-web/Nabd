package com.nabd.edge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** COM-059: "My referral code" in chat answers with the patient's own code and link, only on request; "REF-CODE" as a first message is remembered for registration. */
class Com059ReferralFlowTest extends EdgeTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ObjectMapper json;

    UUID tenant;
    String contact;
    volatile String[] household;

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        contact = "c" + UUID.randomUUID().toString().replace("-", "");
        household = new String[]{"200", "{\"members\":[{\"patientRef\":\"pref-7\",\"firstName\":\"Asha\",\"years\":30,\"relation\":\"self\"}]}"};
        UP.coreLog.clear();
        UP.referralLog.clear();
        UP.coreHook = (line, body) -> line.startsWith("GET /households/") ? household : null;
        UP.referralHook = (line, body) -> line.startsWith("GET /patients/pref-7/referral-code")
                ? new String[]{"200", "{\"code\":\"ABC2345\",\"link\":\"https://wa.me/919876543210?text=REF-ABC2345\"}"} : null;
    }

    @AfterEach
    void unhook() {
        UP.coreHook = null;
        UP.referralHook = null;
    }

    String say(String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, contact, text, null);
        engine.process(tenant, id, "whatsapp", contact);
        return json.readTree(UP.sent.get(UP.sent.size() - 1)).path("text").asString();
    }

    @Test
    void myReferralCodeGivesTheCodeAndTheShareLink() {
        String reply = say("My referral code");
        assertTrue(reply.contains("ABC2345") && reply.contains("https://wa.me/919876543210?text=REF-ABC2345"), reply);
        assertTrue(UP.referralLog.get(0).startsWith("GET /patients/pref-7/referral-code?tenantId=" + tenant), UP.referralLog.get(0));
    }

    @Test
    void withoutAClinicNumberTheCodeIsGivenToTypeAsRefCode() {
        UP.referralHook = (line, body) -> new String[]{"200", "{\"code\":\"ABC2345\"}"};
        String reply = say("referral code");
        assertTrue(reply.contains("REF-ABC2345") && !reply.contains("wa.me"), reply);
    }

    @Test
    void aClinicWithoutTheProgrammeSaysSo() {
        UP.referralHook = (line, body) -> new String[]{"403", "{\"code\":\"PROGRAMME_OFF\"}"};
        assertTrue(say("my referral code").contains("does not have a referral programme"));
    }

    @Test
    void anUnregisteredNumberIsAskedToRegisterFirst() {
        household = new String[]{"404", "{}"};
        assertTrue(say("my referral code").contains("register with the clinic first"));
        assertTrue(UP.referralLog.isEmpty());
    }

    @Test
    void aFirstMessageThatIsOnlyTheCodeIsRememberedForRegistration() {
        String reply = say("REF-abc2345");
        assertTrue(reply.contains("friend's invitation"), reply);
        assertEquals("ABC2345", superuser().queryForObject("select code from referral_captures where tenant_id = ?::uuid and contact_hash = ?", String.class, tenant.toString(), contact));
        assertTrue(UP.referralLog.isEmpty(), "nothing is sent to Core until the patient exists");
        say("REF-XYZ9876"); // a second code replaces the first: one per chat
        assertEquals("XYZ9876", superuser().queryForObject("select code from referral_captures where tenant_id = ?::uuid and contact_hash = ?", String.class, tenant.toString(), contact));
    }

    @Test
    void ordinaryTextIsNotTakenForACode() {
        say("hello");
        assertEquals(0, superuser().queryForObject("select count(*) from referral_captures where tenant_id = ?::uuid", Integer.class, tenant.toString()));
    }
}
