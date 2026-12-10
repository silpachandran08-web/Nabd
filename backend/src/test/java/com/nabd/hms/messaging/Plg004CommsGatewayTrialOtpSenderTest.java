package com.nabd.hms.messaging;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import com.nabd.hms.support.ApiTestBase;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PLG-OTP: the trial sign-up code goes to the gateway as purpose trial_signup with no tenant, is never logged, and an absent or failing gateway is a 503. */
@ExtendWith(OutputCaptureExtension.class)
class Plg004CommsGatewayTrialOtpSenderTest extends ApiTestBase {

    private static final String CODE = "482915";
    private static final String PHONE = "+919812345600";

    @Autowired private ResilientHttpClient integration;
    @Autowired private WhatsAppProperties props;

    private HttpServer server;
    private final AtomicInteger status = new AtomicInteger(202);
    private final List<String> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startGateway() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/otp/send", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "{\"messageId\":\"m1\",\"channel\":\"whatsapp\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stopGateway() {
        server.stop(0);
    }

    private CommsGatewayTrialOtpSender sender(String baseUrl) {
        return new CommsGatewayTrialOtpSender(new OtpGatewayClient(new CommsGatewayProperties(baseUrl, "test-token", false), integration), props);
    }

    @Test
    void theCodeGoesToTheGatewayAsTrialSignupWithNoTenantAndIsNeverLogged(CapturedOutput output) {
        sender("http://127.0.0.1:" + server.getAddress().getPort()).send(PHONE, CODE, "whatsapp");

        assertThat(bodies).singleElement().satisfies(b -> assertThat(b).contains("\"purpose\":\"trial_signup\"").contains("\"phoneE164\":\"" + PHONE + "\"")
                .doesNotContain("tenantId"));
        assertThat(output.getAll()).doesNotContain(CODE).doesNotContain(PHONE).doesNotContain("9812345600");
    }

    @Test
    void noGatewayConfiguredIsA503NotASilentSuccess() {
        assertThatThrownBy(() -> sender("").send(PHONE, CODE, "whatsapp")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void onATestServerWithLogOtpAndNoGatewayTheCodeIsLoggedWithOnlyTheLast4Digits(CapturedOutput output) {
        WhatsAppProperties logging = new WhatsAppProperties(props.apiBaseUrl(), props.phoneNumberId(), props.businessAccountId(), props.accessToken(),
                props.appSecret(), props.verifyToken(), props.otpTemplate(), props.otpLanguage(), true);
        new CommsGatewayTrialOtpSender(new OtpGatewayClient(new CommsGatewayProperties("", "test-token", false), integration), logging).send(PHONE, CODE, "whatsapp");

        assertThat(output.getAll()).contains("TEST ONLY trial sign-up code for ...5600: 4 8 2 9 1 5 (type it without spaces)").doesNotContain("...5600: ******").doesNotContain("9812345600");
    }

    @Test
    void aGatewayThatRefusesIsA503AndTheGatewayRateLimitIs429(CapturedOutput output) {
        status.set(500);
        assertThatThrownBy(() -> sender("http://127.0.0.1:" + server.getAddress().getPort()).send(PHONE, CODE, "whatsapp")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        status.set(429);
        assertThatThrownBy(() -> sender("http://127.0.0.1:" + server.getAddress().getPort()).send(PHONE, CODE, "whatsapp")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThat(output.getAll()).doesNotContain(CODE).doesNotContain("9812345600");
    }
}
