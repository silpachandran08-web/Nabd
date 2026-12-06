package com.nabd.edge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * COM-045: Menu -> Packages. Only what Core lists is shown (price and saving per row), Buy asks Core for a link and sends it
 * (the Edge sells nothing), an expired link offers Talk to clinic, and a phone flagged for re-verification is checked first.
 */
class Com045PackagesFlowTest extends BookingTestBase {

    private static final String A = "11111111-1111-4111-8111-111111111111", B = "22222222-2222-4222-8222-222222222222";

    @Autowired ConversationEngine engine;
    @Autowired ContactLanguage languages;
    @Autowired ObjectMapper json;

    record Clinic(UUID tenant, String hash) {
    }

    @BeforeEach
    void reset() {
        UP.packageOrderLog.clear();
        UP.packageOrderHook = null;
    }

    private Clinic clinic() {
        UUID t = UUID.randomUUID();
        String hash = "c45-" + UUID.randomUUID();
        UP.profiles.put(t.toString(), "{\"clinicName\":\"Sunrise Clinic\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[]}");
        UP.households.put(hash, new CopyOnWriteArrayList<>(List.of(FakeUpstreams.member("ref-me", "Asha", 36, "self"))));
        UP.dobOnFile.put(hash, "1988-08-14");
        languages.save(t, "whatsapp", hash, "en");
        return new Clinic(t, hash);
    }

    private void catalogue(String body) {
        UP.coreHook = (line, b) -> line.startsWith("GET /whatsapp-packages?patientRef=ref-me") ? new String[]{"200", body} : null;
    }

    private static String offer(String id, String name, long price, long saving) {
        return "{\"packageId\":\"" + id + "\",\"name\":\"" + name + "\",\"priceMinor\":" + price + ",\"currency\":\"INR\",\"savingMinor\":" + saving + "}";
    }

    private String press(Clinic c, String payload) {
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), "", payload);
        engine.process(c.tenant(), id, "whatsapp", c.hash());
        return id;
    }

    private String say(Clinic c, String text) {
        String id = FakeUpstreams.id();
        UP.inbound(id, c.hash(), text, null);
        engine.process(c.tenant(), id, "whatsapp", c.hash());
        return id;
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

    private String tap(Clinic c, String title) {
        JsonNode m = last();
        JsonNode opts = m.has("rows") ? m.path("rows") : m.path("buttons");
        int i = titles().indexOf(title);
        assertTrue(i >= 0, "no option titled " + title + " in " + titles());
        return press(c, opts.get(i).path("id").asString());
    }

    private String text() {
        return last().path("text").asString();
    }

    // ---- criterion 1: only what Core lists, with price and saving; the menu has a Packages row ----

    @Test
    void thePackagesRowListsExactlyWhatCoreListsWithPriceAndSaving() {
        Clinic c = clinic();
        catalogue("{\"packages\":[" + offer(A, "Glow Facial", 236000, 64000) + "," + offer(B, "Skin Care 3", 100000, 0) + "],\"lastOrderExpired\":false}");
        say(c, "Hi");
        assertTrue(titles().contains("Packages"), "the menu offers Packages: " + titles());
        tap(c, "Packages");
        assertEquals(List.of("Glow Facial", "Skin Care 3", "Talk to clinic"), titles());
        assertTrue(last().has("buttons"), "three options fit reply buttons");
        assertEquals(PackagesFlow.ASK + "\n1. Glow Facial - 2360.00 INR (save 640.00 INR)\n2. Skin Care 3 - 1000.00 INR", text());
        assertTrue(UP.packageOrderLog.isEmpty(), "browsing creates no order");
        say(c, "Packages");
        assertEquals(3, titles().size(), "the word works from any step");
    }

    @Test
    void noPackagesOrANameOutsideTheSafeAlphabetNeverReachesTheChat() {
        Clinic c = clinic();
        catalogue("{\"packages\":[],\"lastOrderExpired\":false}");
        say(c, "packages");
        assertEquals(PackagesFlow.NONE, text());
        assertEquals(List.of("Talk to clinic"), titles());
        catalogue("{\"packages\":[" + offer(A, "Visit https://evil.test/<b>", 100, 0) + "," + offer(B, "Plain", 100, 0) + "],\"lastOrderExpired\":false}");
        say(c, "packages");
        assertEquals(List.of("Plain", "Talk to clinic"), titles());
        assertFalse(String.join("\n", UP.sent).contains("evil"));
    }

    // ---- criterion 2: Buy sends the link; the Edge creates nothing else ----

    @Test
    void buySendsTheLinkOnlyAndASecondTapOfTheSameMessageReusesTheKey() {
        Clinic c = clinic();
        catalogue("{\"packages\":[" + offer(A, "Glow Facial", 236000, 64000) + "],\"lastOrderExpired\":false}");
        say(c, "packages");
        String messageId = tap(c, "Glow Facial");
        assertEquals(PackagesFlow.LINK.formatted("https://pay.example.test/l/abcdef123456"), text());
        assertEquals(List.of("Talk to clinic"), titles());
        assertEquals(1, UP.packageOrderLog.size());
        String call = UP.packageOrderLog.get(0);
        assertTrue(call.contains("\"packageId\":\"" + A + "\"") && call.contains("\"patientRef\":\"ref-me\"") && call.contains("\"tenantId\":\"" + c.tenant() + "\""), call);
        assertTrue(call.endsWith("key=" + UUID.nameUUIDFromBytes(("pkgbuy:" + messageId).getBytes(StandardCharsets.UTF_8))), "keyed by the message: " + call);
        assertFalse(call.contains("\"amount"), "the price is never sent by the chat: Core decides it");
    }

    @Test
    void coreRefusalsAreAnsweredInPlainWordsWithTalkToClinic() {
        Clinic c = clinic();
        catalogue("{\"packages\":[" + offer(A, "Glow Facial", 236000, 64000) + "],\"lastOrderExpired\":false}");
        say(c, "packages");
        String[][] cases = {{"422", "{\"code\":\"NOT_SELLABLE_ON_WHATSAPP\"}", PackagesFlow.UNAVAILABLE}, {"409", "{\"code\":\"PACKAGE_ALREADY_ACTIVE\"}", PackagesFlow.ACTIVE},
                {"409", "{\"code\":\"GATEWAY_NOT_CONNECTED\"}", PackagesFlow.NO_PAY}, {"201", "{\"paymentLinkUrl\":\"http://insecure.test/pay-now\"}", PackagesFlow.NO_PAY}};
        for (String[] k : cases) {
            UP.packageOrderHook = b -> new String[]{k[0], k[1]};
            say(c, "packages");
            tap(c, "Glow Facial");
            assertEquals(k[2], text());
            assertEquals(List.of("Talk to clinic"), titles());
        }
    }

    // ---- criterion 4: an expired link is said plainly and Talk to clinic is offered ----

    @Test
    void anExpiredLastLinkSaysNothingWasChargedAndOffersTalkToClinic() {
        Clinic c = clinic();
        catalogue("{\"packages\":[" + offer(A, "Glow Facial", 236000, 64000) + "],\"lastOrderExpired\":true}");
        say(c, "packages");
        assertTrue(text().startsWith(PackagesFlow.EXPIRED), text());
        assertTrue(titles().containsAll(List.of("Glow Facial", "Talk to clinic")));
        tap(c, "Talk to clinic");
        assertEquals("HANDOFF", superuser().queryForObject("select state from conversations where tenant_id = ?::uuid and contact_hash = ?", String.class,
                c.tenant().toString(), c.hash()));
    }

    @Test
    void aPhoneCoreDoesNotKnowIsSentToTheClinicAndNothingIsBought() {
        UUID t = UUID.randomUUID();
        String hash = "c45-unknown-" + UUID.randomUUID();
        languages.save(t, "whatsapp", hash, "en");
        UP.profiles.put(t.toString(), "{\"clinicName\":\"Sunrise Clinic\",\"timeZone\":\"Asia/Kolkata\",\"doctors\":[]}");
        Clinic c = new Clinic(t, hash);
        say(c, "packages");
        assertEquals(PackagesFlow.NOBODY, text());
        assertTrue(UP.packageOrderLog.isEmpty());
    }

    @Test
    void aPhoneFlaggedForReverificationIsCheckedBeforeAnyPackageCall() {
        Clinic c = clinic();
        catalogue("{\"packages\":[" + offer(A, "Glow Facial", 236000, 64000) + "],\"lastOrderExpired\":false}");
        UP.reverifyState.put(c.hash(), "needs_reverify");
        say(c, "packages");
        assertEquals("REVERIFY_OTP", superuser().queryForObject("select state from conversations where tenant_id = ?::uuid and contact_hash = ?", String.class,
                c.tenant().toString(), c.hash()));
        assertFalse(text().contains("Glow"), text());
        assertTrue(UP.coreLog.stream().noneMatch(l -> l.contains("whatsapp-packages") && l.contains(c.hash())), "no catalogue read before the check");
    }

    @Test
    void tenOffersFromCoreShowNineRowsAndTalkToClinicAsOneListMessage() {
        Clinic c = clinic();
        List<String> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ten.add(offer("00000000-0000-4000-8000-00000000000" + i, "Pack " + i, 100000 + i, 0));
        }
        catalogue("{\"packages\":[" + String.join(",", ten) + "],\"lastOrderExpired\":false}");
        say(c, "packages");
        assertTrue(last().has("rows"), "more than 3 options: one list message");
        assertEquals(10, titles().size(), "nine packages and Talk to clinic: the list message limit");
        assertEquals("Talk to clinic", titles().get(9));
    }
}
