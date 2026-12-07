package com.nabd.hms.clinical;

import com.nabd.hms.realtime.RealtimeTopic;
import com.nabd.hms.shared.events.consumer.ConsumerGroups;
import com.nabd.hms.shared.relay.OutboxRelay;
import com.nabd.hms.shared.relay.RelayProperties;
import com.nabd.hms.support.ValkeyTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-015 AC1 timing "events -> consumer group -> inbox row, and the SSE delta": a released result reaches the ordering doctor's open results
 * stream and inbox within 5 s, through the production relay, a real Redis (the Valkey stand-in) and the 'results-inbox' and 'sse-fanout' groups.
 * A doctor who does not hold clinical:view for the topic is refused, and another clinic's open stream hears nothing.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln015ResultsInboxSseApiTest extends Cln015Base {

    static final ValkeyTestSupport VALKEY = ValkeyTestSupport.start();
    private static final long BUDGET_MS = 5_000;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("app.valkey.url", VALKEY::url);
        r.add("app.events.consumer.enabled", () -> "false");
    }

    @AfterAll
    static void stopValkey() {
        VALKEY.close();
    }

    @Autowired ConsumerGroups groups;
    @Autowired StringRedisTemplate valkey;
    @Autowired Environment env;
    @Autowired RelayProperties shipped;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<Stream> open = new CopyOnWriteArrayList<>();
    private OutboxRelay relay;

    @AfterEach
    void close() {
        open.forEach(Stream::close);
        if (relay != null) relay.stop();
    }

    @Test
    void aReleasedResultReachesTheDoctorsOpenInboxWithinFiveSeconds() throws Exception {
        Clinic c = clinic();
        Clinic other = clinic();
        Stream mine = connect(c.doctor()), theirs = connect(other.doctor());
        startRelay();
        validated(c, "6.2");
        long t0 = System.nanoTime();
        boolean delta = false, row = false;
        while ((!delta || !row) && (System.nanoTime() - t0) / 1_000_000 < BUDGET_MS * 3) {
            groups.pollOnce();
            delta = mine.deltas.stream().anyMatch(d -> d.path("type").asString().equals("lab.result.validated.v1"));
            row = !items(c.doctor(), "?filter=critical").isEmpty();
            Thread.sleep(10);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("CLN-015 released result to inbox row + SSE delta ms " + ms);
        assertThat(delta).as("the delta on the open results stream").isTrue();
        assertThat(row).as("the inbox row, critical first").isTrue();
        assertThat(ms).isLessThan(BUDGET_MS);
        JsonNode d = mine.deltas.stream().filter(x -> x.path("type").asString().equals("lab.result.validated.v1")).findFirst().orElseThrow();
        assertThat(d.path("topic").asString()).isEqualTo("results");
        assertThat(d.toString()).as("ids only").doesNotContain("Potassium").doesNotContain("6.2");
        for (int i = 0; i < 50; i++) { groups.pollOnce(); Thread.sleep(20); }
        assertThat(theirs.deltas).as("another clinic's stream").isEmpty();
        assertThat(RealtimeTopic.parse("results")).contains(RealtimeTopic.RESULTS);
        assertThat(RealtimeTopic.RESULTS.permission()).isEqualTo("clinical:view");
    }

    @Test
    void theResultsStreamNeedsClinicalView() throws Exception {
        Clinic c = clinic();
        String noClinical = loginAndGetAccessToken(seedStaff(c.t(), seedRole(c.t().id(), "Desk" + SEQ.incrementAndGet(), false, fullGrant("queue")),
                "desk" + SEQ.incrementAndGet() + "@c15.test", phone(), false));
        HttpResponse<InputStream> r = client.send(request(noClinical), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(r.statusCode()).isEqualTo(HttpStatus.FORBIDDEN.value());
        r.body().close();
    }

    private void startRelay() {
        relay = new OutboxRelay(new JdbcTemplate(jdbc.getDataSource()), valkey, new RelayProperties(true, shipped.batchSize(), shipped.leaseSeconds(),
                shipped.pollMs(), shipped.lockRetryMs(), shipped.errorBackoffMs(), shipped.streamMaxlen(), null, null, null),
                OutboxRelay.direct(env.getProperty("spring.datasource.url"), env.getProperty("spring.datasource.username"),
                        env.getProperty("spring.datasource.password")), new SimpleMeterRegistry());
        relay.start();
        long end = System.currentTimeMillis() + 15_000;
        while (!relay.isLeader() && System.currentTimeMillis() < end) sleep(20);
        assertThat(relay.isLeader()).as("relay leader").isTrue();
    }

    private HttpRequest request(String token) {
        return HttpRequest.newBuilder(URI.create(url("/v1/events?topics=results"))).header("Authorization", "Bearer " + token).header("Accept", "text/event-stream").build();
    }

    private Stream connect(String token) throws Exception {
        HttpResponse<InputStream> r = client.send(request(token), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(r.statusCode()).isEqualTo(200);
        Stream s = new Stream(r.body());
        open.add(s);
        long end = System.currentTimeMillis() + 3000;
        while (!s.snapshot && System.currentTimeMillis() < end) sleep(10);
        assertThat(s.snapshot).as("snapshot").isTrue();
        sleep(300); // the pod's channel subscription is asynchronous
        return s;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    final class Stream {
        final List<JsonNode> deltas = new CopyOnWriteArrayList<>();
        final InputStream in;
        volatile boolean snapshot;

        Stream(InputStream in) {
            this.in = in;
            Thread.ofVirtual().start(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String event = null, line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith("event:")) event = line.substring(6).trim();
                        else if (line.startsWith("data:") && "snapshot".equals(event)) snapshot = true;
                        else if (line.startsWith("data:") && "delta".equals(event)) deltas.add(objectMapper.readTree(line.substring(5).trim()));
                    }
                } catch (IOException ignored) {
                    // closed by the test
                }
            });
        }

        void close() {
            try {
                in.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }
}
