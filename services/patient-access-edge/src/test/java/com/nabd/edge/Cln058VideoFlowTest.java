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

/** CLN-058: the WhatsApp booking flow offers video slots only when Core says the clinic does, and hands the patient the 15-minute payment link. */
class Cln058VideoFlowTest extends BookingTestBase {

    @Autowired ConversationEngine engine;
    @Autowired ContactLanguage languages;
    @Autowired ObjectMapper json;

    private record Clinic(UUID tenant, UUID doctor, String hash) {
    }

    private Clinic clinic(String teleconsultJson) {
        UUID t = UUID.randomUUID(), d = UUID.randomUUID();
        String hash = "hash-" + UUID.randomUUID();
        UP.profiles.put(t.toString(), "{\"clinicName\":\"Vid\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[{\"doctorId\":\"" + d + "\",\"name\":\"Dr Rao\"}]}");
        UP.households.put(hash, new CopyOnWriteArrayList<>(List.of(FakeUpstreams.member("ref-me", "Asha", 36, "self"))));
        UP.rawSessions.put(d.toString(), BookingFlowTest.sessions("Asia/Kolkata", 3, 6));
        languages.save(t, "whatsapp", hash, "en");
        UP.coreLog.clear();
        bookReply = okReply();
        UP.coreHook = (line, body) -> {
            if (line.startsWith("GET /teleconsult/doctors")) {
                return new String[]{"200", teleconsultJson.replace("DOC", d.toString())};
            }
            if (line.startsWith("POST /teleconsult/appointments")) {
                return bookReply;
            }
            return null;
        };
        return new Clinic(t, d, hash);
    }

    private volatile String[] bookReply;

    private static String[] okReply() {
        return new String[]{"201", "{\"appointmentId\":\"" + UUID.randomUUID() + "\",\"status\":\"held\",\"holdExpiresAt\":\"" + java.time.Instant.now().plusSeconds(900)
                + "\",\"paymentLinkId\":\"" + UUID.randomUUID() + "\",\"paymentUrl\":\"https://pay.test/l/abc\",\"amountMinor\":40000,\"currency\":\"INR\"}"};
    }

    @AfterEach
    void reset() {
        UP.coreHook = null;
    }

    private static final String ONE_DOCTOR = "{\"items\":[{\"doctorId\":\"DOC\",\"name\":\"Dr Rao\",\"feeMinor\":40000,\"currency\":\"INR\",\"slotMinutes\":20}]}";

    private void say(Clinic c, String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), text, null);
        engine.process(c.tenant(), id, "whatsapp", c.hash());
    }

    private JsonNode last() {
        return json.readTree(UP.sent.get(UP.sent.size() - 1));
    }

    private List<String> titles() {
        List<String> t = new ArrayList<>();
        JsonNode m = last();
        (m.has("rows") ? m.path("rows") : m.path("buttons")).forEach(b -> t.add(b.path("title").asString()));
        return t;
    }

    private void tap(Clinic c, String title) {
        int i = titles().indexOf(title);
        assertTrue(i >= 0, "no option titled " + title + " in " + titles());
        JsonNode m = last();
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), "", (m.has("rows") ? m.path("rows") : m.path("buttons")).get(i).path("id").asString());
        engine.process(c.tenant(), id, "whatsapp", c.hash());
    }

    private void tapAt(Clinic c, int index) {
        JsonNode m = last();
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), "", (m.has("rows") ? m.path("rows") : m.path("buttons")).get(index).path("id").asString());
        engine.process(c.tenant(), id, "whatsapp", c.hash());
    }

    private String text() {
        return last().path("text").asString();
    }

    // AC1: video off for the clinic (no doctor offered): the menu has no video option
    @Test
    void noVideoOptionWhenTheClinicDoesNotOfferIt() {
        Clinic c = clinic("{\"items\":[]}");
        say(c, "Hi");
        assertEquals(List.of("Book", "My appointment", "My records", "Family", "Packages", "Talk to clinic"), titles());
        assertFalse(titles().contains("Video consultation"));
    }

    // a Core outage while the menu is built must never break the menu: no video option, the rest unchanged
    @Test
    void aCoreErrorHidesTheVideoOptionOnly() {
        Clinic c = clinic("{\"items\":[]}");
        UP.coreHook = (line, body) -> line.startsWith("GET /teleconsult/doctors") ? new String[]{"500", "{}"} : null;
        say(c, "Hi");
        assertEquals(6, titles().size());
        assertFalse(titles().contains("Video consultation"));
    }

    // AC2: an enabled doctor with fee Rs 400: the patient picks a video slot, sees the fee, and gets a payment link with the 15-minute hold
    @Test
    void videoSlotShowsTheFeeThenSendsThePaymentLinkWithTheHold() {
        Clinic c = clinic(ONE_DOCTOR);
        say(c, "Hi");
        assertEquals(List.of("Book", "Video consultation", "My appointment", "My records", "Family", "Packages", "Talk to clinic"), titles());
        tap(c, "Video consultation");
        tap(c, "Me");
        assertTrue(text().contains("Which day"), text());
        tapAt(c, 0);
        tapAt(c, 1);
        assertTrue(text().contains("video consultation") && text().contains("400.00 INR"), text()); // the fee is stated before the confirm
        tap(c, "Confirm");
        assertTrue(text().contains("pay") && text().contains("15 minutes") && text().contains("https://pay.test/l/abc") && text().contains("400.00 INR"), text());
        assertFalse(text().toLowerCase().contains("confirmed"), "not booked until paid: " + text());
        String call = UP.coreLog.stream().filter(l -> l.startsWith("POST /teleconsult/appointments")).findFirst().orElseThrow();
        assertTrue(call.contains("\"patientRef\":\"ref-me\"") && call.contains("\"doctorId\":\"" + c.doctor() + "\""), call);
        assertTrue(call.contains("key=") && !call.endsWith("key=null"), "an Idempotency-Key is sent: " + call);
        assertFalse(UP.coreLog.stream().anyMatch(l -> l.startsWith("POST /booking-requests")), "a video visit never goes through the ordinary booking route");
        assertFalse(text().contains("Asha"), "no patient name in the chat message");
    }

    // the same slot taken meanwhile: the patient gets alternatives, not a payment link
    @Test
    void aTakenSlotOffersAlternativesNotALink() {
        Clinic c = clinic(ONE_DOCTOR);
        bookReply = new String[]{"409", "{\"code\":\"SLOT_TAKEN\"}"};
        say(c, "Hi");
        tap(c, "Video consultation");
        tap(c, "Me");
        tapAt(c, 0);
        tapAt(c, 1);
        tap(c, "Confirm");
        assertEquals(BookingCopy.t("en", "taken"), text());
        assertFalse(text().contains("https://"));
    }

    // video not offered any more at confirm time (Core 409): reception takes over, no link
    @Test
    void whenCoreRefusesTheVideoBookingReceptionTakesOver() {
        Clinic c = clinic(ONE_DOCTOR);
        bookReply = new String[]{"409", "{\"code\":\"TELECONSULT_NOT_OFFERED\"}"};
        say(c, "Hi");
        tap(c, "Video consultation");
        tap(c, "Me");
        tapAt(c, 0);
        tapAt(c, 1);
        tap(c, "Confirm");
        assertFalse(text().contains("https://"), text());
        assertEquals(BookingCopy.t("en", "fail"), text());
    }
}
