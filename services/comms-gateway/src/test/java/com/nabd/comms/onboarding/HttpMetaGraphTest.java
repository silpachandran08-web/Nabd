package com.nabd.comms.onboarding;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-017 "code exchange against a Meta stub": the real HTTP client against a local server that plays Graph. No real app id, secret or token exists in this test. */
class HttpMetaGraphTest {

    record Seen(String method, String uri, String auth, String body) {}

    HttpServer server;
    final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
    volatile int status = 200;
    volatile String answer = "{}";
    HttpMetaGraph graph;

    @BeforeEach
    void up() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().toString(), ex.getRequestHeaders().getFirst("Authorization"),
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] b = answer.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        graph = new HttpMetaGraph("http://127.0.0.1:" + server.getAddress().getPort(), "v99.0", "test-app-id", "test-app-secret");
    }

    @AfterEach
    void down() {
        server.stop(0);
    }

    @Test
    void exchangePostsTheCodeAndSecretInTheBodyNeverInTheUrlAndReturnsTheToken() {
        answer = "{\"access_token\":\"tok-123\",\"token_type\":\"bearer\"}";
        assertThat(graph.exchangeCode("code-abc")).isEqualTo("tok-123");
        Seen s = seen.get(0);
        assertThat(s.method()).isEqualTo("POST");
        assertThat(s.uri()).isEqualTo("/v99.0/oauth/access_token");
        assertThat(s.body()).contains("code=code-abc", "client_id=test-app-id", "client_secret=test-app-secret");
    }

    @Test
    void laterCallsCarryTheTokenInTheAuthorizationHeaderOnly() {
        graph.registerPhone("tok-123", "111111", "123456");
        graph.subscribeApp("tok-123", "222222");
        answer = "{\"id\":\"tpl-1\"}";
        assertThat(graph.createTemplate("tok-123", "222222", new MetaGraph.Template("t_one", "en", "UTILITY", "Hello"))).isEqualTo("tpl-1");
        assertThat(seen).extracting(Seen::uri).containsExactly("/v99.0/111111/register", "/v99.0/222222/subscribed_apps", "/v99.0/222222/message_templates");
        assertThat(seen).allSatisfy(s -> {
            assertThat(s.auth()).isEqualTo("Bearer tok-123");
            assertThat(s.uri()).doesNotContain("tok-123");
        });
        assertThat(seen.get(2).body()).contains("\"name\":\"t_one\"", "\"type\":\"BODY\"");
    }

    @Test
    void phoneInfoReadsNameAndVerificationStatus() {
        answer = "{\"display_phone_number\":\"+91 1\",\"verified_name\":\"Clinic\",\"name_status\":\"APPROVED\",\"code_verification_status\":\"VERIFIED\",\"status\":\"CONNECTED\"}";
        var p = graph.phoneInfo("tok", "111111");
        assertThat(p.nameStatus()).isEqualTo("APPROVED");
        assertThat(p.status()).isEqualTo("CONNECTED");
        assertThat(seen.get(0).uri()).startsWith("/v99.0/111111?fields=");
    }

    @Test
    void aRefusedCodeIsPermanentAnOutageIsNotAndNeitherMessageHoldsABodyOrSecret() {
        status = 400;
        answer = "{\"error\":{\"message\":\"Invalid code tok-secret-leak\",\"code\":100}}";
        assertThatThrownBy(() -> graph.exchangeCode("code-abc")).isInstanceOfSatisfying(MetaGraph.MetaException.class, e -> {
            assertThat(e.permanent()).isTrue();
            assertThat(e.getMessage()).doesNotContain("tok-secret-leak", "code-abc", "test-app-secret");
        });
        status = 503;
        assertThatThrownBy(() -> graph.exchangeCode("code-abc")).isInstanceOfSatisfying(MetaGraph.MetaException.class, e -> assertThat(e.permanent()).isFalse());
        status = 429;
        assertThatThrownBy(() -> graph.subscribeApp("t", "1")).isInstanceOfSatisfying(MetaGraph.MetaException.class, e -> assertThat(e.permanent()).isFalse());
    }

    @Test
    void aBodyWithSlotsGoesWithPlaceholderSamples() {
        answer = "{\"id\":\"tpl-2\"}";
        graph.createTemplate("tok", "222222", new MetaGraph.Template("t_two", "en", "UTILITY", "Hi {{1}}, see you on {{2}}."));
        assertThat(seen.get(0).body()).contains("\"example\"", "sample1", "sample2");
    }

    @Test
    void anExistingTemplateIsNotAnError() {
        status = 400;
        answer = "{\"error\":{\"code\":100,\"error_subcode\":2388024}}";
        assertThat(graph.createTemplate("t", "1", new MetaGraph.Template("t_one", "en", "UTILITY", "Hello"))).isNull();
    }

    @Test
    void anUnreachableGraphIsATransientFailure() {
        server.stop(0);
        assertThatThrownBy(() -> graph.exchangeCode("c")).isInstanceOfSatisfying(MetaGraph.MetaException.class, e -> assertThat(e.permanent()).isFalse());
    }
}
