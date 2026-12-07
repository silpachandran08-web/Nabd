package com.nabd.edge;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** COM-054: the recall message's Book button opens booking for the recall's doctor, with the days around the due date first. */
class Com054RecallBookTest extends BookingTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ButtonTokens tokens;
    @Autowired ContactLanguage languages;
    @Autowired ObjectMapper json;

    record Clinic(UUID tenant, UUID doctor, String hash) {
    }

    private Clinic clinic() {
        UUID t = UUID.randomUUID(), d = UUID.randomUUID();
        String hash = "hash-" + UUID.randomUUID();
        UP.profiles.put(t.toString(), "{\"clinicName\":\"Alpha\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[{\"doctorId\":\"" + d + "\",\"name\":\"Dr Shah\"}]}");
        List<String> m = new CopyOnWriteArrayList<>();
        m.add(FakeUpstreams.member("ref-me", "Asha", 36, "self"));
        UP.households.put(hash, m);
        UP.rawSessions.put(d.toString(), BookingFlowTest.sessions("Asia/Kolkata", 12, 2)); // days +3 .. +14
        languages.save(t, "whatsapp", hash, "en");
        return new Clinic(t, d, hash);
    }

    private LocalDate day(int plus) {
        return BookingFlowTest.BASE.plus(Duration.ofDays(plus)).atZone(ZoneId.of("Asia/Kolkata")).toLocalDate();
    }

    private void press(Clinic c, String action) {
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), "", tokens.issue(c.tenant(), action, Duration.ofHours(1)));
        engine.process(c.tenant(), id, "whatsapp", c.hash());
    }

    private JsonNode options() {
        JsonNode m = json.readTree(UP.sent.get(UP.sent.size() - 1));
        return m.has("rows") ? m.path("rows") : m.path("buttons");
    }

    private void tapFirst(Clinic c) {
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), "", options().get(0).path("id").asString());
        engine.process(c.tenant(), id, "whatsapp", c.hash());
    }

    private String ctx(Clinic c, String key) {
        return superuser().queryForObject("select context->>? from conversations where tenant_id = ?::uuid and contact_hash = ?", String.class, key, c.tenant().toString(), c.hash());
    }

    @Test
    void theButtonOffersTheDaysNearestTheDueDateFirstForTheRecallsDoctor() {
        Clinic c = clinic();
        LocalDate due = day(9);
        press(c, RecallBookIntent.action(c.doctor(), due));
        assertTrue(options().get(0).path("title").asString().startsWith("Me"), "who is this for comes first, no menu");
        tapFirst(c);                                                    // Me
        assertEquals(3, options().size());
        tapFirst(c);                                                    // the first day offered
        assertEquals(due.toString(), ctx(c, "day"), "the due date itself is offered first");
        assertEquals(c.doctor().toString(), ctx(c, "doctorId"));
    }

    @Test
    void aDueDateAlreadyPastOffersTheNormalNextDays() {
        Clinic c = clinic();
        press(c, RecallBookIntent.action(c.doctor(), day(-30)));
        tapFirst(c);
        tapFirst(c);
        assertEquals(day(0).toString(), ctx(c, "day"), "no day in the window: the usual first free day");
    }

    @Test
    void aDoctorThatIsNotInThisClinicFallsBackToTheNormalSteps() {
        Clinic c = clinic();
        press(c, RecallBookIntent.action(UUID.randomUUID(), day(9)));
        tapFirst(c);                                                    // Me
        assertEquals(day(0).toString(), firstDayAfterTap(c));
        assertFalse(ctxHas(c, "recallDue"));
    }

    @Test
    void aStaleRecallFromAnEarlierContextIsDroppedWhenTheNewButtonsDoctorIsNotInThisClinic() {
        Clinic c = clinic();
        press(c, RecallBookIntent.action(c.doctor(), day(9)));
        assertEquals(c.doctor().toString(), ctx(c, "doctorId"));
        press(c, RecallBookIntent.action(UUID.randomUUID(), day(9)));
        assertFalse(ctxHas(c, "recallDue"));
        assertFalse(ctxHas(c, "doctorId"));
    }

    private String firstDayAfterTap(Clinic c) {
        tapFirst(c);
        return ctx(c, "day");
    }

    private boolean ctxHas(Clinic c, String key) {
        return ctx(c, key) != null;
    }

    @Test
    void aForgedOrOtherClinicsButtonIsRejectedAndAMalformedActionStartsNothing() {
        Clinic c = clinic();
        int before = UP.sent.size();
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), "", "not-a-signed-token");
        engine.process(c.tenant(), id, "whatsapp", c.hash());
        String other = FakeUpstreams.id(); // a genuine token, but signed for another clinic
        UP.inbound(other, c.hash(), "", tokens.issue(UUID.randomUUID(), RecallBookIntent.action(c.doctor(), day(9)), Duration.ofHours(1)));
        engine.process(c.tenant(), other, "whatsapp", c.hash());
        assertEquals(before, UP.sent.size(), "nothing answered");
        press(c, "rb:zz:20260101");
        assertFalse(ctxHas(c, "recallDue"));
    }
}
