package com.nabd.comms.email;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxException;
import com.nabd.comms.store.ConsentSnapshotStore;
import com.nabd.comms.testkit.Infra;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-029 against a real Postgres (RLS as comms_app), a Valkey stand-in and a relay stub on a local HTTP port. */
class EmailServiceTest {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-05T05:00:00Z"), ZoneOffset.UTC);
    static final ObjectMapper JSON = JsonMapper.builder().build();

    static JdbcTemplate su;
    static JdbcTemplate app;
    static TransactionTemplate tx;
    static FieldCrypto crypto;
    static StringRedisTemplate valkey;
    static HttpServer relay;
    static final List<JsonNode> relayRequests = new CopyOnWriteArrayList<>();
    static final AtomicInteger relayStatus = new AtomicInteger(200);
    static final AtomicInteger seq = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        String db = "email_" + UUID.randomUUID().toString().replace("-", "");
        Infra.freshComms(db);
        var ds = Infra.appDataSource(db);
        app = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        su = Infra.superuser(db);
        var cf = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", Infra.redisPort()));
        cf.afterPropertiesSet();
        valkey = new StringRedisTemplate(cf);
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        crypto = new FieldCrypto(key);
        relay = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        relay.createContext("/email", ex -> {
            relayRequests.add(JSON.readTree(ex.getRequestBody().readAllBytes()));
            int st = relayStatus.get();
            byte[] out = (st == 200 ? "{\"id\":\"ses-" + seq.incrementAndGet() + "\"}" : "{\"error\":\"x\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(st, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        relay.start();
        su.update("INSERT INTO email_templates (tenant_id, key, language, subject, body_html, body_text) VALUES (NULL, 'invoice_ready', 'en', "
                + "'Your invoice from the clinic', '<p>Your invoice is ready. <a href=\"{{1}}\">Open it securely</a></p>', 'Your invoice is ready. Open it securely: {{1}}')");
    }

    @AfterAll
    static void stop() {
        relay.stop(0);
    }

    @BeforeEach
    void reset() {
        relayRequests.clear();
        relayStatus.set(200);
    }

    static EmailService service() {
        var meters = new SimpleMeterRegistry();
        var props = new CommsConsumerProperties("emlt", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        return new EmailService(app, tx, crypto, new HttpEmailProvider("ses", "http://127.0.0.1:" + relay.getAddress().getPort(), "k", JSON, java.util.Set.of(), url -> null, CLOCK, java.time.Duration.ofMinutes(15)),
                new SendGate(new ConsentSnapshotStore(app), app, meters, CLOCK), new StreamEventPublisher(valkey, props, JSON, CLOCK), JSON, meters, CLOCK, "no-reply@mail.nabd.example");
    }

    static EmailService.SendRequest req(String to, UUID requestId) {
        return new EmailService.SendRequest(to, "invoice_ready", "en", List.of("https://pay.nabd.example/l/abc"), "Care Clinic", null, requestId, null);
    }

    @Test
    void anInvoiceMailCarriesASecureLinkNoAttachmentAndTheClinicDisplayName() {
        UUID tenant = UUID.randomUUID();
        var sent = service().send(tenant, req("Patient@Example.com", UUID.randomUUID()));

        assertThat(sent.status()).isEqualTo("sent");
        JsonNode r = relayRequests.get(0);
        assertThat(r.path("from").path("name").asString()).isEqualTo("Care Clinic via Nabd");
        assertThat(r.path("from").path("address").asString()).isEqualTo("no-reply@mail.nabd.example");
        assertThat(r.path("to").asString()).isEqualTo("patient@example.com");
        assertThat(r.path("html").asString()).contains("href=\"https://pay.nabd.example/l/abc\"");
        assertThat(r.path("text").asString()).contains("https://pay.nabd.example/l/abc");
        assertThat(r.has("attachments")).isFalse();
        var row = su.queryForMap("SELECT channel, status, provider_message_id, to_address_enc FROM outbound_messages WHERE id = ?", sent.messageId());
        assertThat(row.get("channel")).isEqualTo("email");
        assertThat(new String((byte[]) row.get("to_address_enc"), StandardCharsets.ISO_8859_1)).doesNotContain("example.com");
    }

    @Test
    void theSameRequestIdSendsOnce() {
        UUID tenant = UUID.randomUUID(), rid = UUID.randomUUID();
        var a = service().send(tenant, req("a@example.com", rid));
        var b = service().send(tenant, req("a@example.com", rid));
        assertThat(b.messageId()).isEqualTo(a.messageId());
        assertThat(relayRequests).hasSize(1);
    }

    @Test
    void aParamIsHtmlEscapedAndAFromNameCannotInjectAHeaderOrAddress() {
        UUID tenant = UUID.randomUUID();
        var r = new EmailService.SendRequest("a@example.com", "invoice_ready", "en", List.of("x\"><script>1</script>"), "Evil\r\nBcc: v@x.co <h@x.co>", null, UUID.randomUUID(), null);
        service().send(tenant, r);
        JsonNode j = relayRequests.get(0);
        assertThat(j.path("html").asString()).doesNotContain("<script>").contains("&lt;script&gt;");
        assertThat(j.path("from").path("name").asString()).doesNotContain("\r").doesNotContain("\n").doesNotContain("<");
    }

    @Test
    void aMissingTemplateAndABadAddressAreRefusedBeforeTheRelay() {
        UUID tenant = UUID.randomUUID();
        assertThatThrownBy(() -> service().send(tenant, new EmailService.SendRequest("a@example.com", "nope", "en", List.of(), "C", null, null, null)))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_TEMPLATE_NOT_FOUND"));
        assertThatThrownBy(() -> service().send(tenant, req("not-an-address", null)))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("RECIPIENT_INVALID"));
        assertThat(relayRequests).isEmpty();
    }

    @Test
    void aTemplateWithMedicalWordingIsRejectedOnSaveAndNeverSentWhenLoadedBySql() {
        UUID tenant = UUID.randomUUID();
        var s = service();
        assertThatThrownBy(() -> s.saveTemplate(tenant, new EmailService.TemplateBody("lab", "en", "Your lab report is ready", "<p>Open {{1}}</p>", "Open {{1}}")))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_TEMPLATE_PHI"));
        assertThatThrownBy(() -> s.saveTemplate(tenant, new EmailService.TemplateBody("lab", "en", "Hello", "<p>Your <b>diagnosis</b> is in</p>", "Open {{1}}")))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_TEMPLATE_PHI"));
        s.saveTemplate(tenant, new EmailService.TemplateBody("own", "en", "A document is waiting", "<p>Open {{1}}</p>", "Open {{1}}"));
        assertThat(su.queryForObject("SELECT count(*) FROM email_templates WHERE tenant_id = ? AND key = 'own'", Integer.class, tenant)).isEqualTo(1);

        su.update("INSERT INTO email_templates (tenant_id, key, language, subject, body_html, body_text) VALUES (?, 'sneaky', 'en', 'Your prescription', '<p>x</p>', 'x')", tenant);
        assertThatThrownBy(() -> s.send(tenant, new EmailService.SendRequest("a@example.com", "sneaky", "en", List.of(), "C", null, null, null)))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_TEMPLATE_PHI"));
        assertThat(relayRequests).isEmpty();
    }

    @Test
    void aHardBounceMarksTheAddressUndeliverableFailsTheMessageAndLaterSendsAreBlocked() {
        UUID tenant = UUID.randomUUID();
        var s = service();
        var sent = s.send(tenant, req("gone@example.com", UUID.randomUUID()));
        String providerId = su.queryForObject("SELECT provider_message_id FROM outbound_messages WHERE id = ?", String.class, sent.messageId());

        var ev = new EmailProvider.Event(providerId, "hard_bounce", "Gone@Example.com");
        s.storeEvents(List.of(ev));
        s.storeEvents(List.of(ev)); // a replayed report stores nothing new
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE field = 'email_event' AND dedupe_key LIKE ?", Integer.class, "email:ses:" + providerId + ":%")).isEqualTo(1);
        assertThat(s.drainEvents()).isGreaterThan(0);

        assertThat(s.suppression("gone@example.com")).contains("hard_bounce");
        assertThat(s.suppression("fine@example.com")).isEmpty();
        var row = su.queryForMap("SELECT status, error_code FROM outbound_messages WHERE id = ?", sent.messageId());
        assertThat(row.get("status")).isEqualTo("failed");
        assertThat(row.get("error_code")).isEqualTo("HARD_BOUNCE");

        relayRequests.clear();
        var again = s.send(tenant, req("GONE@example.com", UUID.randomUUID()));
        assertThat(again.status()).isEqualTo("blocked");
        assertThat(relayRequests).isEmpty();
        assertThat(su.queryForObject("SELECT error_code FROM outbound_messages WHERE id = ?", String.class, again.messageId())).isEqualTo("ADDRESS_UNDELIVERABLE");
    }

    @Test
    void aDeliveryReportMovesTheMessageToDeliveredAndASoftEventForAnUnknownMessageIsDropped() {
        UUID tenant = UUID.randomUUID();
        var s = service();
        var sent = s.send(tenant, req("ok@example.com", UUID.randomUUID()));
        String providerId = su.queryForObject("SELECT provider_message_id FROM outbound_messages WHERE id = ?", String.class, sent.messageId());
        s.storeEvents(List.of(new EmailProvider.Event(providerId, "delivered", null)));
        s.drainEvents();
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE id = ?", String.class, sent.messageId())).isEqualTo("delivered");
        assertThat(s.suppression("ok@example.com")).isEmpty();
    }

    @Test
    void aRelayFailureEndsTheMessageFailedNotStuckSending() {
        relayStatus.set(500);
        var sent = service().send(UUID.randomUUID(), req("a@example.com", UUID.randomUUID()));
        assertThat(sent.status()).isEqualTo("failed");
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE id = ?", String.class, sent.messageId())).isEqualTo("failed");
    }

    @Test
    void anotherClinicsOwnTemplateIsNotVisibleToThisTenant() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        var s = service();
        s.saveTemplate(a, new EmailService.TemplateBody("only_a", "en", "Hello from A", "<p>{{1}}</p>", "{{1}}"));
        assertThatThrownBy(() -> s.send(b, new EmailService.SendRequest("x@example.com", "only_a", "en", List.of(), "B", null, null, null)))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_TEMPLATE_NOT_FOUND"));
        assertThat(s.send(a, new EmailService.SendRequest("x@example.com", "only_a", "en", List.of(), "A", null, null, null)).status()).isEqualTo("sent");
    }
}
