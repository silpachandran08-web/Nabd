package com.nabd.hms.shared.integration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-063 QA (independent): the Core side of the Control Plane link: optional, never breaks the caller, never logs the identifier. */
class Plt063QaControlPlaneLinkTest {

    private static HttpControlPlaneLink link(String baseUrl, String token) {
        var props = new IntegrationProperties(500, 2000, 5, 30, Map.of());
        return new HttpControlPlaneLink(new ControlPlaneLinkProperties(baseUrl, token),
                new ResilientHttpClient(props, new ExternalCallGuard(new MockEnvironment()), Clock.systemUTC()));
    }

    @Test
    void blankConfigurationIsANoOp() {
        var l = link("", "");
        assertThat(l.fleet()).isNull();
        l.registerLoginRoute("a@b.test", "IN"); // no exception, nothing sent
        assertThat(link(null, null).fleet()).isNull();
    }

    @Test
    void anUnreachableOrFailingControlPlaneNeverBreaksTheCallerOrLeaksTheIdentifier() throws Exception {
        String id = "qa.core.secret@clinic.test";
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        HttpServer failing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        failing.createContext("/", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        failing.start();
        try {
            for (String base : List.of("http://127.0.0.1:1", "http://127.0.0.1:" + failing.getAddress().getPort())) {
                var l = link(base, "tok");
                long t = System.nanoTime();
                l.registerLoginRoute(id, "IN");
                assertThat((System.nanoTime() - t) / 1_000_000).as("fire and forget returns at once").isLessThan(200);
                assertThat(l.fleet()).isNull();
            }
            long deadline = System.currentTimeMillis() + 5000;
            while (logs.list.stream().filter(e -> e.getFormattedMessage().contains("registration failed")).count() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            root.detachAppender(logs);
            failing.stop(0);
        }
        assertThat(logs.list.stream().filter(e -> e.getFormattedMessage().contains("registration failed"))).hasSize(2);
        for (ILoggingEvent e : logs.list) {
            assertThat(e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage())).doesNotContain(id);
        }
    }

    @Test
    void theRouteCallCarriesTheBearerTokenAndOnlyIdentifierAndRegion() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer ok = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ok.createContext("/internal/v1/login-routes", ex -> {
            seen.add(ex.getRequestHeaders().getFirst("Authorization") + " " + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        ok.start();
        try {
            link("http://127.0.0.1:" + ok.getAddress().getPort(), "tok").registerLoginRoute("who@clinic.test", "AE");
            long deadline = System.currentTimeMillis() + 5000;
            while (seen.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50);
        } finally {
            ok.stop(0);
        }
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0)).startsWith("Bearer tok ").contains("\"identifier\":\"who@clinic.test\"", "\"region\":\"AE\"");
        assertThat(seen.get(0).replaceAll("[^,:]", "").length()).as("no extra body field").isEqualTo(3);
    }
}
