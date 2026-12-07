package com.nabd.comms.webhook;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.testkit.Infra;
import com.nabd.comms.testkit.TestClock;
import com.nabd.comms.usage.UsageService;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-041: Meta's "user changed number" system message on the gateway webhook (same HMAC check as statuses) is stored encrypted, then relayed to Core
 * as a re-verification flag for the OLD number's SHA-256 in the right clinic(s). Real Postgres (RLS as comms_app), a Valkey stand-in and a Core stub.
 */
class Com041ChangedNumberWebhookTest {

    static final ObjectMapper JSON = JsonMapper.builder().build();
    static final String SECRET = "test-app-secret";
    static final String OLD = "919876500001";
    // sha256("919876500001"), Core's household hash of the old number
    static final String OLD_HASH = ChangedNumberService.sha256Hex(OLD);

    static JdbcTemplate su;
    static WhatsAppWebhookController controller;
    static ChangedNumberService changed;
    static FieldCrypto crypto;
    static HttpServer coreStub;
    static final List<String> calls = new CopyOnWriteArrayList<>();
    static final List<String> tokens = new CopyOnWriteArrayList<>();
    static final AtomicInteger coreStatus = new AtomicInteger(200);

    @BeforeAll
    static void start() throws Exception {
        String db = "wacn_" + UUID.randomUUID().toString().replace("-", "");
        Infra.freshComms(db);
        var ds = Infra.appDataSource(db);
        var app = new JdbcTemplate(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        su = Infra.superuser(db);
        var cf = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", Infra.redisPort()));
        cf.afterPropertiesSet();
        var valkey = new StringRedisTemplate(cf);
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        crypto = new FieldCrypto(key);
        var clock = new TestClock(Instant.parse("2026-12-07T05:00:00Z"));
        var props = new CommsConsumerProperties("wacn" + Long.toString(System.nanoTime(), 36), new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        var events = new StreamEventPublisher(valkey, props, JSON, clock);
        var meters = new SimpleMeterRegistry();
        var usage = new UsageService(app, tx, events, clock, "in", 3);
        var svc = new WhatsAppStatusService(app, tx, crypto, usage, events, JSON, meters, clock);
        controller = new WhatsAppWebhookController(svc, JSON, meters, SECRET, "verify-me");
        coreStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coreStub.createContext("/internal/v1/phone-reverifications:changed-number", ex -> {
            calls.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            tokens.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Internal-Token")));
            byte[] out = "{\"flagged\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(coreStatus.get(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        coreStub.start();
        changed = new ChangedNumberService(app, tx, crypto, JSON, meters, "http://127.0.0.1:" + coreStub.getAddress().getPort(), "svc-token");
    }

    @AfterAll
    static void stop() {
        coreStub.stop(0);
    }

    static String notice(String phoneNumberId, String wamid, String from, String type) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"1\",\"changes\":[{\"field\":\"messages\",\"value\":{\"messaging_product\":\"whatsapp\","
                + "\"metadata\":{\"display_phone_number\":\"15550000000\",\"phone_number_id\":\"" + phoneNumberId + "\"},"
                + "\"messages\":[{\"from\":\"" + from + "\",\"id\":\"" + wamid + "\",\"timestamp\":\"1796619600\",\"type\":\"system\","
                + "\"system\":{\"body\":\"User changed from X to Y\",\"new_wa_id\":\"919876500002\",\"type\":\"" + type + "\"}}]}}]}]}";
    }

    static int post(String body, String secret) {
        return controller.receive(body.getBytes(StandardCharsets.UTF_8), com015Sign(body, secret)).getStatusCode().value();
    }

    static String com015Sign(String body, String secret) {
        return Com015WhatsAppStatusWebhookTest.sign(body, secret);
    }

    static String sender(String kind, UUID tenant) {
        String pnid = "pn" + UUID.randomUUID().toString().substring(0, 8);
        su.update("INSERT INTO sender_accounts (id, tenant_id, kind, provider, phone_number_id, access_token_ref, status) VALUES (?,?,?, 'meta_cloud', ?, 'ref', 'active')",
                UUID.randomUUID(), tenant, kind, pnid);
        return pnid;
    }

    static String status(String wamid) {
        return su.queryForObject("SELECT status FROM inbound_events WHERE dedupe_key = ?", String.class, "wacn:" + wamid);
    }

    @Test
    void aBadSignatureStoresNothingAndAChangedNumberNoticeIsStoredEncryptedOnceWithoutAnyNumberInTheClear() {
        UUID tenant = UUID.randomUUID();
        String pn = sender("TENANT", tenant), w = "wamid." + UUID.randomUUID();
        assertThat(post(notice(pn, w, OLD, "user_changed_number"), "other-secret")).isEqualTo(401);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key = ?", Integer.class, "wacn:" + w)).isZero();
        assertThat(post(notice(pn, w, OLD, "user_changed_number"), SECRET)).isEqualTo(200);
        assertThat(post(notice(pn, w, OLD, "user_changed_number"), SECRET)).as("Meta retries a batch").isEqualTo(200);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key = ?", Integer.class, "wacn:" + w)).isEqualTo(1);
        byte[] enc = su.queryForObject("SELECT body_enc FROM inbound_events WHERE dedupe_key = ?", byte[].class, "wacn:" + w);
        assertThat(new String(enc, StandardCharsets.ISO_8859_1)).doesNotContain(OLD).doesNotContain("919876500002");
        assertThat(crypto.decrypt(enc)).doesNotContain("919876500002").doesNotContain("User changed");
        calls.clear();
        changed.drain(); // clear the tick for this row, other tests' rows are drained here too
    }

    @Test
    void otherSystemTypesAndPlainMessagesStoreNothing() {
        UUID tenant = UUID.randomUUID();
        String pn = sender("TENANT", tenant), w = "wamid." + UUID.randomUUID();
        assertThat(post(notice(pn, w, OLD, "customer_identity_changed"), SECRET)).isEqualTo(200);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key = ?", Integer.class, "wacn:" + w)).isZero();
    }

    @Test
    void aClinicsOwnNumberFlagsThatClinicOnlyWithTheHashOfTheOldNumberAndTheServiceToken() {
        UUID tenant = UUID.randomUUID();
        String pn = sender("TENANT", tenant), w = "wamid." + UUID.randomUUID();
        post(notice(pn, w, OLD, "user_changed_number"), SECRET);
        calls.clear();
        tokens.clear();
        changed.drain();
        assertThat(calls).anyMatch(c -> c.contains(tenant.toString()) && c.contains(OLD_HASH));
        assertThat(calls).noneMatch(c -> c.replace(OLD_HASH, "").contains(OLD));
        assertThat(tokens).containsOnly("svc-token");
        assertThat(status(w)).isEqualTo("done");
    }

    @Test
    void theSharedNumberFlagsEveryClinicThatSentToThatPhoneAndNoOther() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), other = UUID.randomUUID();
        String pn = sender("SHARED", null), w = "wamid." + UUID.randomUUID();
        UUID senderId = su.queryForObject("SELECT id FROM sender_accounts WHERE phone_number_id = ?", UUID.class, pn);
        for (UUID t : List.of(a, b)) {
            su.update("INSERT INTO phone_routes (phone_hash, sender_account_id, tenant_id, last_outbound_at, window_expires_at) VALUES (?,?,?, now(), now())", crypto.hash("+" + OLD), senderId, t);
        }
        su.update("INSERT INTO phone_routes (phone_hash, sender_account_id, tenant_id, last_outbound_at, window_expires_at) VALUES (?,?,?, now(), now())", crypto.hash("+919000000009"), senderId, other);
        post(notice(pn, w, OLD, "user_changed_number"), SECRET);
        calls.clear();
        changed.drain();
        assertThat(calls).hasSize(2).anyMatch(c -> c.contains(a.toString())).anyMatch(c -> c.contains(b.toString())).noneMatch(c -> c.contains(other.toString()));
        assertThat(status(w)).isEqualTo("done");
    }

    @Test
    void anUnknownNumberIsIgnoredAndCoreBeingDownKeepsTheRowPendingUntilItIsBack() {
        String w1 = "wamid." + UUID.randomUUID(), w2 = "wamid." + UUID.randomUUID();
        post(notice("pn-unknown-" + UUID.randomUUID(), w1, OLD, "user_changed_number"), SECRET);
        UUID tenant = UUID.randomUUID();
        String pn = sender("TENANT", tenant);
        post(notice(pn, w2, OLD, "user_changed_number"), SECRET);
        coreStatus.set(503);
        changed.drain();
        assertThat(status(w1)).isEqualTo("ignored");
        assertThat(status(w2)).as("retried later, with backoff").isEqualTo("pending");
        assertThat(su.queryForObject("SELECT locked_until > now() FROM inbound_events WHERE dedupe_key = ?", Boolean.class, "wacn:" + w2)).isTrue();
        coreStatus.set(200);
        calls.clear();
        changed.drain();
        assertThat(status(w2)).as("still backing off, not picked up").isEqualTo("pending");
        su.update("UPDATE inbound_events SET locked_until = now() WHERE dedupe_key = ?", "wacn:" + w2);
        changed.drain();
        assertThat(status(w2)).isEqualTo("done");
        assertThat(calls).anyMatch(c -> c.contains(tenant.toString()));
    }

    @Test
    void coreDownForMinutesDoesNotKillTheRowButOver24HoursDoes() {
        String w = "wamid." + UUID.randomUUID();
        post(notice(sender("TENANT", UUID.randomUUID()), w, OLD, "user_changed_number"), SECRET);
        su.update("UPDATE inbound_events SET attempts = 150, received_at = now() - interval '2 hours' WHERE dedupe_key = ?", "wacn:" + w);
        coreStatus.set(503);
        changed.drain();
        assertThat(status(w)).as("100+ attempts but only 2 h old: still pending").isEqualTo("pending");
        su.update("UPDATE inbound_events SET locked_until = now(), received_at = now() - interval '25 hours' WHERE dedupe_key = ?", "wacn:" + w);
        changed.drain();
        coreStatus.set(200);
        assertThat(status(w)).isEqualTo("dead");
    }
}
