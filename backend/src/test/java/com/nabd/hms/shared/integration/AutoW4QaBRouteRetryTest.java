package com.nabd.hms.shared.integration;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 4 QA-B PLT-063: retry policy edges (429 retried, every other 4xx final, production schedule 2s/10s/60s). */
class AutoW4QaBRouteRetryTest {

    private static HttpControlPlaneLink link(String base) {
        var props = new IntegrationProperties(500, 2000, 50, 30, Map.of());
        return new HttpControlPlaneLink(new ControlPlaneLinkProperties(base, "tok"),
                new ResilientHttpClient(props, new ExternalCallGuard(new MockEnvironment()), Clock.systemUTC()),
                List.of(Duration.ofMillis(20), Duration.ofMillis(20), Duration.ofMillis(20)));
    }

    private static int callsFor(int... statuses) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/internal/v1/login-routes", ex -> {
            int n = calls.getAndIncrement();
            ex.sendResponseHeaders(statuses[Math.min(n, statuses.length - 1)], -1);
            ex.close();
        });
        s.start();
        try {
            link("http://127.0.0.1:" + s.getAddress().getPort()).registerLoginRoute("who@clinic.test", "IN");
            Thread.sleep(700);
        } finally {
            s.stop(0);
        }
        return calls.get();
    }

    @Test
    void a429IsRetriedUntilItLands() throws Exception {
        assertThat(callsFor(429, 429, 204)).isEqualTo(3);
    }

    @Test
    void everyOther4xxIsFinal() throws Exception {
        for (int status : new int[] {400, 401, 403, 404, 409, 422}) {
            assertThat(callsFor(status)).as("status %d", status).isEqualTo(1);
        }
    }

    @Test
    void a2xxIsNotRepeated() throws Exception {
        assertThat(callsFor(204)).isEqualTo(1);
        assertThat(callsFor(200)).isEqualTo(1);
    }

    @Test
    void productionBackoffIsTwoTenAndSixtySeconds() throws Exception {
        Field f = HttpControlPlaneLink.class.getDeclaredField("BACKOFF");
        f.setAccessible(true);
        assertThat((List<Duration>) f.get(null)).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(60));
    }
}
