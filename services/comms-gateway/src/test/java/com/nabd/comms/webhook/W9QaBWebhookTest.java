package com.nabd.comms.webhook;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.testkit.Infra;
import com.nabd.comms.testkit.TestClock;
import com.nabd.comms.usage.UsageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Wave 9 QA-B: COM-015 webhook edge cases (independent of Com015WhatsAppStatusWebhookTest). */
class W9QaBWebhookTest {

    static final ObjectMapper JSON = JsonMapper.builder().build();
    static final String SECRET = "qa-app-secret";
    static final String REGION = "qab" + Long.toString(System.nanoTime(), 36);
    static JdbcTemplate su, app;
    static StringRedisTemplate valkey;
    static FieldCrypto crypto;
    static WhatsAppStatusService svc;
    static WhatsAppWebhookController controller;

    @BeforeAll
    static void start() {
        String db = "qab_" + UUID.randomUUID().toString().replace("-", "");
        Infra.freshComms(db);
        var ds = Infra.appDataSource(db);
        app = new JdbcTemplate(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        su = Infra.superuser(db);
        var cf = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", Infra.redisPort()));
        cf.afterPropertiesSet();
        valkey = new StringRedisTemplate(cf);
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        crypto = new FieldCrypto(key);
        var clock = new TestClock(Instant.parse("2026-11-16T05:00:00Z"));
        var props = new CommsConsumerProperties(REGION, new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        var events = new StreamEventPublisher(valkey, props, JSON, clock);
        var meters = new SimpleMeterRegistry();
        var usage = new UsageService(app, tx, events, clock, "in", 3);
        svc = new WhatsAppStatusService(app, tx, crypto, usage, events, JSON, meters, clock);
        controller = new WhatsAppWebhookController(svc, JSON, meters, SECRET, "");
    }

    static String message(UUID tenant) {
        String id = "wamid." + UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, channel, to_address_enc, to_hash, template_name, language, status, provider_message_id) "
                + "VALUES (?,?, 'whatsapp', ?, ?, 'appt_reminder_24h', 'en', 'sent', ?)", UUID.randomUUID(), tenant, new byte[] {1}, new byte[] {2}, id);
        return id;
    }

    static String body(String items) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"1\",\"changes\":[{\"field\":\"messages\",\"value\":{\"messaging_product\":\"whatsapp\","
                + "\"metadata\":{\"phone_number_id\":\"123456\"},\"statuses\":[" + items + "]}}]}]}";
    }

    static String st(String id, String status, String extra) {
        return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"timestamp\":\"1763269200\",\"recipient_id\":\"919888777666\"" + extra + "}";
    }

    static final String PRICE = ",\"pricing\":{\"billable\":true,\"category\":\"utility\"}";

    static String sig(byte[] b, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(b));
    }

    static int post(String b) throws Exception {
        return controller.receive(b.getBytes(StandardCharsets.UTF_8), "sha256=" + sig(b.getBytes(StandardCharsets.UTF_8), SECRET)).getStatusCode().value();
    }

    static List<String> events(UUID tenant) {
        var records = valkey.opsForStream().range("ev:" + REGION + ":comms", Range.unbounded());
        return records == null ? List.of() : records.stream().map(r -> JSON.readTree(String.valueOf(r.getValue().get("ce"))))
                .filter(ce -> ce.path("type").asString().equals("comms.message.status_changed.v1") && ce.path("tenantid").asString().equals(tenant.toString()))
                .map(ce -> ce.path("data").path("status").asString()).toList();
    }

    @Test
    void d1_signatureVariantsAreRefusedAndStoreNothing() throws Exception {
        String id = message(UUID.randomUUID());
        byte[] b = body(st(id, "delivered", PRICE)).getBytes(StandardCharsets.UTF_8);
        String good = sig(b, SECRET);
        assertThat(controller.receive(b, "sha256=" + good.toUpperCase()).getStatusCode().value()).as("uppercase hex").isEqualTo(401);
        assertThat(controller.receive(b, good).getStatusCode().value()).as("no sha256= prefix").isEqualTo(401);
        assertThat(controller.receive(b, "sha1=" + good).getStatusCode().value()).isEqualTo(401);
        assertThat(controller.receive(b, "").getStatusCode().value()).isEqualTo(401);
        assertThat(controller.receive(b, "sha256=" + sig("{}".getBytes(), SECRET)).getStatusCode().value()).as("signature of another body").isEqualTo(401);
        assertThat(controller.receive(new byte[0], "sha256=" + sig(new byte[0], SECRET)).getStatusCode().value()).as("signed empty body: observed 200 (S4 note)").isIn(200, 400);
        assertThat(controller.receive(new byte[1_048_577], null).getStatusCode().value()).as("oversized").isEqualTo(413);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key LIKE ?", Integer.class, "wast:" + id + "%")).isZero();
        assertThat(controller.verify("subscribe", "", "c").getStatusCode().value()).as("empty configured verify token never matches").isEqualTo(403);
    }

    @Test
    void d2_offByDefault_noBeanWithoutSecretOrFieldKey() {
        var runner = new ApplicationContextRunner().withBean(WhatsAppStatusService.class, () -> mock(WhatsAppStatusService.class))
                .withBean(ObjectMapper.class, () -> JSON).withBean(io.micrometer.core.instrument.MeterRegistry.class, SimpleMeterRegistry::new)
                .withUserConfiguration(WhatsAppWebhookController.class);
        runner.run(c -> assertThat(c).doesNotHaveBean(WhatsAppWebhookController.class));
        runner.withPropertyValues("comms.field-key=abc").run(c -> assertThat(c).as("field key alone").doesNotHaveBean(WhatsAppWebhookController.class));
        runner.withPropertyValues("comms.meta.webhook.app-secret=s").run(c -> assertThat(c).as("secret alone").doesNotHaveBean(WhatsAppWebhookController.class));
        runner.withPropertyValues("comms.field-key=abc", "comms.meta.webhook.app-secret=s").run(c -> assertThat(c).hasSingleBean(WhatsAppWebhookController.class));
    }

    @Test
    void d3_replayAndReorder() throws Exception {
        UUID tenant = UUID.randomUUID();
        String id = message(tenant);
        for (int i = 0; i < 3; i++) assertThat(post(body(st(id, "delivered", PRICE)))).isEqualTo(200);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key = ?", Integer.class, "wast:" + id + ":delivered")).isEqualTo(1);
        // read arrives first, delivered (with pricing) after
        String id2 = message(tenant);
        assertThat(post(body(st(id2, "read", "")))).isEqualTo(200);
        assertThat(svc.drain()).isEqualTo(2); // id delivered + id2 read
        assertThat(post(body(st(id2, "delivered", PRICE)))).isEqualTo(200);
        assertThat(svc.drain()).as("late delivered moves nothing").isZero();
        var m = su.queryForMap("SELECT status, pricing_category, cost_micros FROM outbound_messages WHERE provider_message_id = ?", id2);
        assertThat(m).containsEntry("status", "read").containsEntry("pricing_category", "utility");
        assertThat(((Number) m.get("cost_micros")).longValue()).isPositive();
        assertThat(events(tenant)).containsExactlyInAnyOrder("delivered", "read");
        // delivered replayed after drained: stays exactly one event
        assertThat(post(body(st(id, "delivered", PRICE)))).isEqualTo(200);
        assertThat(svc.drain()).isZero();
        assertThat(events(tenant)).hasSize(2);
        // failed after delivered never regresses the status
        assertThat(post(body(st(id, "failed", ",\"errors\":[{\"code\":131026}]")))).isEqualTo(200);
        assertThat(svc.drain()).isZero();
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE provider_message_id = ?", String.class, id)).isEqualTo("delivered");
    }

    @Test
    void d4_unknownIdAcksWithoutEvent_andTenantsAreIsolated() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        String ida = message(a), idb = message(b);
        String unknown = "wamid." + UUID.randomUUID();
        assertThat(post(body(st(unknown, "delivered", PRICE)))).isEqualTo(200);
        int before = events(a).size() + events(b).size();
        assertThat(svc.drain()).isZero();
        assertThat(events(a).size() + events(b).size()).isEqualTo(before);
        assertThat(post(body(st(ida, "delivered", PRICE)))).isEqualTo(200);
        assertThat(svc.drain()).isEqualTo(1);
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE provider_message_id = ?", String.class, idb)).isEqualTo("sent");
        assertThat(events(a)).containsExactly("delivered");
        assertThat(events(b)).isEmpty();
    }

    @Test
    void d5_d6_malformedItemsAreIgnored_noRecipientNoFreeTextStored() throws Exception {
        UUID t = UUID.randomUUID();
        String id = message(t);
        String longId = "w".repeat(129);
        String items = st(id, "failed", ",\"errors\":[{\"code\":\"13x\",\"title\":\"patient Zed Quarry unreachable\"}],\"biz_opaque_callback_data\":\"Zed Quarry\",\"conversation\":{\"id\":\"c1\"}")
                + "," + st(longId, "delivered", "") + "," + st(id, "typing", "") + ",{\"status\":\"sent\"}";
        assertThat(post(body(items))).isEqualTo(200);
        assertThat(post("{\"object\":\"whatsapp_business_account\",\"entry\":[{\"changes\":[{\"field\":\"message_template_status_update\",\"value\":{\"statuses\":[" + st(id, "read", "") + "]}}]}]}")).isEqualTo(200);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key LIKE ?", Integer.class, "wast:" + id + "%")).isEqualTo(1);
        byte[] enc = su.queryForObject("SELECT body_enc FROM inbound_events WHERE dedupe_key = ?", byte[].class, "wast:" + id + ":failed");
        String plain = crypto.decrypt(enc);
        assertThat(plain).doesNotContain("919888777666").doesNotContain("Zed").doesNotContain("unreachable").doesNotContain("recipient");
        assertThat(svc.drain()).isEqualTo(1);
        assertThat(su.queryForMap("SELECT status, error_code FROM outbound_messages WHERE provider_message_id = ?", id)).containsEntry("status", "failed").containsEntry("error_code", null);
    }
}
