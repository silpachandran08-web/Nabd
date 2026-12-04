package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** FIN-030: "APPROVE EST-0012 1 2 4" on WhatsApp reaches Core with the phone hash and the item numbers; Core's refusals become plain replies. */
class Fin030EstimateFlowTest extends EdgeTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ObjectMapper json;

    UUID tenant;
    String contact;
    volatile String[] answer;

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        contact = "c" + UUID.randomUUID().toString().replace("-", "");
        answer = new String[]{"200", "{\"approvedAt\":\"2026-12-01T10:00:00Z\",\"bookingRequestIds\":[\"" + UUID.randomUUID() + "\",\"" + UUID.randomUUID() + "\",\"" + UUID.randomUUID() + "\"]}"};
        UP.coreLog.clear();
        UP.coreHook = (line, body) -> line.startsWith("POST /estimates/") ? answer : null;
    }

    String say(String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, contact, text, null);
        engine.process(tenant, id, "whatsapp", contact);
        return json.readTree(UP.sent.get(UP.sent.size() - 1)).path("text").asString();
    }

    @Test
    void approvingThreeItemsIsRelayedToCoreAndConfirmed() {
        String reply = say("Approve EST-0012 1 2 4");
        assertTrue(reply.contains("approved 3 items of EST-0012"), reply);
        assertTrue(UP.coreLog.stream().anyMatch(l -> l.startsWith("POST /estimates/EST-0012/approve") && l.contains("\"positions\":[1,2,4]") && l.contains(contact)),
                String.valueOf(UP.coreLog));
    }

    @Test
    void anExpiredEstimateIsRefusedWithAPlainReply() {
        answer = new String[]{"410", "{\"code\":\"ESTIMATE_EXPIRED\"}"};
        assertTrue(say("approve est-0012").contains("has expired"));
    }

    @Test
    void anAlreadyApprovedEstimateSaysSo() {
        answer = new String[]{"409", "{\"code\":\"ALREADY_APPROVED\"}"};
        assertTrue(say("approve est-0012").contains("already approved"));
    }
}
