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
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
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

/** COM-015: Meta's status webhook on the gateway, against a real Postgres (RLS as comms_app) and a Valkey stand-in. */
class Com015WhatsAppStatusWebhookTest {

    static final ObjectMapper JSON = JsonMapper.builder().build();
    static final String SECRET = "test-app-secret";
    static final String REGION = "wst" + Long.toString(System.nanoTime(), 36);

    static JdbcTemplate su;
    static JdbcTemplate app;
    static StringRedisTemplate valkey;
    static FieldCrypto crypto;
    static WhatsAppStatusService svc;
    static WhatsAppWebhookController controller;

    @BeforeAll
    static void start() {
        String db = "wast_" + UUID.randomUUID().toString().replace("-", "");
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
        controller = new WhatsAppWebhookController(svc, JSON, meters, SECRET, "verify-me");
    }

    static String message(UUID tenant) {
        String providerId = "wamid." + UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, channel, to_address_enc, to_hash, template_name, language, status, provider_message_id) "
                + "VALUES (?,?, 'whatsapp', ?, ?, 'appt_reminder_24h', 'en', 'sent', ?)", UUID.randomUUID(), tenant, new byte[] {1}, new byte[] {2}, providerId);
        return providerId;
    }

    static String body(String statusJson) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"1\",\"changes\":[{\"field\":\"messages\",\"value\":{\"messaging_product\":\"whatsapp\","
                + "\"metadata\":{\"display_phone_number\":\"15550000000\",\"phone_number_id\":\"123456\"},\"statuses\":[" + statusJson + "]}}]}]}";
    }

    static String delivered(String id, String category) {
        return "{\"id\":\"" + id + "\",\"status\":\"delivered\",\"timestamp\":\"1763269200\",\"recipient_id\":\"919999999999\","
                + "\"pricing\":{\"billable\":true,\"pricing_model\":\"PMP\",\"category\":\"" + category + "\"}}";
    }

    static HttpStatus post(String body) {
        return HttpStatus.valueOf(controller.receive(body.getBytes(StandardCharsets.UTF_8), sign(body, SECRET)).getStatusCode().value());
    }

    static String sign(String body, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> statusEvents(UUID tenant) {
        var records = valkey.opsForStream().range("ev:" + REGION + ":comms", Range.unbounded());
        return records == null ? List.of() : records.stream().map(r -> JSON.readTree(String.valueOf(r.getValue().get("ce"))))
                .filter(ce -> ce.path("type").asString().equals("comms.message.status_changed.v1") && ce.path("tenantid").asString().equals(tenant.toString()))
                .map(ce -> ce.path("data").path("status").asString() + ":" + ce.path("data").path("channel").asString()).toList();
    }

    @Test
    void signatureIsTheOnlyProofAndAWrongOrMissingOneStoresNothing() {
        String b = body(delivered("wamid.x", "utility"));
        assertThat(controller.receive(b.getBytes(StandardCharsets.UTF_8), sign(b, "other-secret")).getStatusCode().value()).isEqualTo(401);
        assertThat(controller.receive(b.getBytes(StandardCharsets.UTF_8), null).getStatusCode().value()).isEqualTo(401);
        assertThat(controller.receive("not json".getBytes(StandardCharsets.UTF_8), sign("not json", SECRET)).getStatusCode().value()).isEqualTo(400);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key = 'wast:wamid.x:delivered'", Integer.class)).isZero();
        assertThat(controller.verify("subscribe", "verify-me", "c123").getBody()).isEqualTo("c123");
        assertThat(controller.verify("subscribe", "wrong", "c123").getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void aDeliveredStatusMovesTheMessageForwardPricesItOnceAndPublishesOneEvent_neverStoringTheRecipient() {
        UUID tenant = UUID.randomUUID(), other = UUID.randomUUID();
        String id = message(tenant);
        String otherId = message(other);
        assertThat(post(body(delivered(id, "utility")))).isEqualTo(HttpStatus.OK);
        assertThat(post(body(delivered(id, "utility")))).as("Meta retries a batch: a repeat stores nothing new").isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key = ?", Integer.class, "wast:" + id + ":delivered")).isEqualTo(1);
        // the number Meta echoes is dropped before storage
        byte[] enc = su.queryForObject("SELECT body_enc FROM inbound_events WHERE dedupe_key = ?", byte[].class, "wast:" + id + ":delivered");
        assertThat(crypto.decrypt(enc)).doesNotContain("recipient").doesNotContain("919999999999").contains("utility");

        assertThat(svc.drain()).isEqualTo(1);
        assertThat(su.queryForMap("SELECT status, pricing_category, currency, cost_micros FROM outbound_messages WHERE provider_message_id = ?", id))
                .containsEntry("status", "delivered").containsEntry("pricing_category", "utility").containsEntry("currency", "INR").containsEntry("cost_micros", 115000L);
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE provider_message_id = ?", String.class, otherId)).as("another clinic's message is untouched").isEqualTo("sent");
        assertThat(statusEvents(tenant)).containsExactly("delivered:whatsapp");
        assertThat(statusEvents(other)).isEmpty();
        assertThat(su.queryForObject("SELECT status FROM inbound_events WHERE dedupe_key = ?", String.class, "wast:" + id + ":delivered")).isEqualTo("done");

        // a late 'sent' after 'delivered' moves nothing and publishes nothing; a read repeating the pricing prices nothing again
        assertThat(post(body("{\"id\":\"" + id + "\",\"status\":\"sent\",\"timestamp\":\"1763269100\"}"))).isEqualTo(HttpStatus.OK);
        assertThat(post(body(delivered(id, "marketing").replace("delivered", "read")))).isEqualTo(HttpStatus.OK);
        assertThat(svc.drain()).isEqualTo(1); // only 'read' moved
        assertThat(su.queryForMap("SELECT status, pricing_category FROM outbound_messages WHERE provider_message_id = ?", id))
                .containsEntry("status", "read").containsEntry("pricing_category", "utility");
        assertThat(statusEvents(tenant)).containsExactly("delivered:whatsapp", "read:whatsapp");
    }

    @Test
    void aStatusForAMessageWeDoNotHoldIsRetriedThenIgnored_andOtherFieldsAndStatusesAreNotStored() {
        String unknown = "wamid." + UUID.randomUUID();
        assertThat(post(body(delivered(unknown, "utility")))).isEqualTo(HttpStatus.OK);
        assertThat(post(body("{\"id\":\"" + unknown + "\",\"status\":\"deleted\"}"))).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE dedupe_key LIKE ?", Integer.class, "wast:" + unknown + "%")).isEqualTo(1);
        for (int i = 0; i < WhatsAppStatusService.MAX_ATTEMPTS; i++) {
            assertThat(svc.drain()).isZero();
        }
        assertThat(su.queryForObject("SELECT status FROM inbound_events WHERE dedupe_key = ?", String.class, "wast:" + unknown + ":delivered")).isEqualTo("ignored");
    }
}
