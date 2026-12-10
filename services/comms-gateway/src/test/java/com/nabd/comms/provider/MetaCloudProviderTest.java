package com.nabd.comms.provider;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-007: the Meta Cloud API client against a local HTTP double (the real Meta host is not called from this repo). */
class MetaCloudProviderTest {

    HttpServer server;
    int status;
    String answer;
    final AtomicReference<String> path = new AtomicReference<>(), auth = new AtomicReference<>(), body = new AtomicReference<>();

    @BeforeEach
    void up() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            path.set(ex.getRequestURI().getPath());
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void down() {
        server.stop(0);
    }

    MetaCloudProvider provider() {
        return new MetaCloudProvider("http://127.0.0.1:" + server.getAddress().getPort(), "v21.0", "secret-token");
    }

    Provider.OutboundRequest req() {
        return new Provider.OutboundRequest(UUID.randomUUID(), "12345", "+966 50-111 1111", "appointment_reminder", "ar", List.of("Dr A", "10:30"));
    }

    @Test
    void sendsTheTemplateWithItsParamsAndTheTokenOnlyInTheHeaderAndReturnsTheWamid() {
        status = 200;
        answer = "{\"messaging_product\":\"whatsapp\",\"messages\":[{\"id\":\"wamid.ABC\"}]}";

        var r = provider().send(req());

        assertThat(r).isEqualTo(new Provider.Accepted("wamid.ABC"));
        assertThat(path.get()).isEqualTo("/v21.0/12345/messages");
        assertThat(auth.get()).isEqualTo("Bearer secret-token");
        assertThat(body.get()).contains("\"to\":\"966501111111\"", "\"name\":\"appointment_reminder\"", "\"code\":\"ar\"", "\"text\":\"Dr A\"", "\"text\":\"10:30\"").doesNotContain("secret-token");
    }

    @Test
    void rateLimitIsRateLimitedServerErrorAndExpiredTokenAreTransientAndOtherClientErrorsAreRejected() {
        status = 429;
        answer = "{\"error\":{\"code\":130429}}";
        assertThat(provider().send(req())).isEqualTo(new Provider.RateLimited("130429"));
        status = 400;
        answer = "{\"error\":{\"code\":80007}}";
        assertThat(provider().send(req())).isEqualTo(new Provider.RateLimited("80007"));
        status = 503;
        answer = "oops";
        assertThat(provider().send(req())).isEqualTo(new Provider.Transient("503"));
        status = 401;
        answer = "{\"error\":{\"code\":190}}";
        assertThat(provider().send(req())).as("a dead token must not dead-letter every message").isInstanceOf(Provider.Transient.class);
        assertThat(MetaCloudProvider.classify(400, "{\"error\":{\"code\":190}}")).isEqualTo(new Provider.Transient("190"));
        status = 400;
        answer = "{\"error\":{\"code\":131026,\"message\":\"Message undeliverable +966501111111\"}}";
        assertThat(provider().send(req())).isEqualTo(new Provider.Rejected("131026"));
        status = 400;
        answer = "not json";
        assertThat(provider().send(req())).isEqualTo(new Provider.Rejected("400"));
    }

    @Test
    void anAnswerWithoutAMessageIdAndAConnectionFailureAreTransient() {
        status = 200;
        answer = "{}";
        assertThat(provider().send(req())).isInstanceOf(Provider.Transient.class);
        server.stop(0);
        assertThat(provider().send(req())).isEqualTo(new Provider.Transient("timeout"));
    }

    @Test
    void phoneStatusReadsQualityAndTierAndFallsBackToUnknown() {
        status = 200;
        answer = "{\"quality_rating\":\"GREEN\",\"messaging_limit_tier\":\"TIER_1K\"}";
        assertThat(provider().phoneStatus("12345")).isEqualTo(new Provider.PhoneStatus("GREEN", "TIER_1K"));
        status = 500;
        assertThat(provider().phoneStatus("12345").rating()).isEqualTo("UNKNOWN");
    }

    @Test
    void anAuthenticationTemplateAlsoCarriesTheCodeInTheCopyCodeButton() {
        status = 200;
        answer = "{\"messages\":[{\"id\":\"wamid.OTP\"}]}";

        provider().send(new Provider.OutboundRequest(UUID.randomUUID(), "12345", "+919876543210", "nabd_otp", "en", List.of("123456"), true));

        assertThat(body.get()).contains("\"type\":\"button\"", "\"sub_type\":\"url\"", "\"index\":\"0\"");
        assertThat(body.get().split("123456", -1)).hasSize(3); // body parameter and button parameter
    }

    @Test
    void theIntakeOfferCarriesTheFlowTokenInTheFlowButtonNotInTheText() {
        status = 200;
        answer = "{\"messages\":[{\"id\":\"wamid.FLOW\"}]}";
        var stored = List.of("Asha", "Dr Rao", "tenant.sealed-token");

        var r = Provider.OutboundRequest.of(UUID.randomUUID(), "12345", "+919876543210", "visit_intake_offer", "en", stored, false);
        assertThat(r.params()).containsExactly("Asha", "Dr Rao");
        assertThat(r.flowToken()).isEqualTo("tenant.sealed-token");
        provider().send(r);

        assertThat(body.get()).contains("\"sub_type\":\"flow\"", "\"flow_token\":\"tenant.sealed-token\"", "\"type\":\"action\"");
        assertThat(body.get().split("tenant.sealed-token", -1)).as("the token appears once, in the button").hasSize(2);
        // any other template keeps every stored value in the body
        var other = Provider.OutboundRequest.of(UUID.randomUUID(), "12345", "+919876543210", "appt_reminder_24h", "en", stored, false);
        assertThat(other.params()).hasSize(3);
        assertThat(other.flowToken()).isNull();
    }

    @Test
    void aReminderCarriesThreeSignedQuickReplyButtonsAndTheAppointmentRefNeverShowsInTheText() {
        status = 200;
        answer = "{\"messages\":[{\"id\":\"wamid.REM\"}]}";
        String ref = "0123456789abcdef0123456789abcdef";
        var tokens = new com.nabd.comms.sender.ButtonTokens(new byte[32], java.time.Clock.systemUTC());
        UUID tenant = UUID.randomUUID();

        var plain = Provider.OutboundRequest.of(UUID.randomUUID(), "12345", "+919876543210", "appt_reminder_24h", "en", List.of("Asha", "12 December", "10:00", ref), false);
        assertThat(plain.params()).containsExactly("Asha", "12 December", "10:00");
        assertThat(plain.buttonPayloads()).isEmpty();
        var r = plain.withButtons(List.of(tokens.issue(tenant, "confirm:" + ref), tokens.issue(tenant, "resched:" + ref), tokens.issue(tenant, "cancel:" + ref)));
        provider().send(r);

        assertThat(body.get()).contains("\"sub_type\":\"quick_reply\"", "\"index\":\"0\"", "\"index\":\"1\"", "\"index\":\"2\"", "\"type\":\"payload\"");
        assertThat(body.get()).doesNotContain(ref); // only inside the signed payloads (base64), never as text
        assertThat(r.buttonPayloads()).allSatisfy(t -> assertThat(t.length()).isLessThanOrEqualTo(256)); // Meta's payload limit
        assertThat(tokens.verify(r.buttonPayloads().get(1))).hasValueSatisfying(v -> {
            assertThat(v.tenantId()).isEqualTo(tenant);
            assertThat(v.action()).isEqualTo("resched:" + ref);
        });
        // without Core's reference (or for any other template) nothing changes
        assertThat(Provider.OutboundRequest.of(UUID.randomUUID(), "12345", "+1", "appt_reminder_2h", "en", List.of("Asha", "10:00"), false).params()).hasSize(2);
        assertThat(Provider.OutboundRequest.of(UUID.randomUUID(), "12345", "+1", "recall_due", "en", List.of("A", ref), false).params()).hasSize(2);
    }
}
