package com.nabd.comms.email;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Wave 12 QA-B on COM-029: real Postgres (RLS as comms_app), relay stub, a real signing key behind a stub certificate. Independent of the engineer's tests. */
class W12QbEmailTest {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-05T05:00:00Z"), ZoneOffset.UTC);
    static final ObjectMapper JSON = JsonMapper.builder().build();
    static final String CERT_URL = "https://sns.ap-south-1.amazonaws.com/SimpleNotificationService-qa.pem";
    static final String OWN_TOPIC = "arn:aws:sns:ap-south-1:111122223333:nabd-ses-events";

    static JdbcTemplate su;
    static JdbcTemplate app;
    static TransactionTemplate tx;
    static FieldCrypto crypto;
    static StringRedisTemplate valkey;
    static HttpServer relay;
    static KeyPair keys;
    static X509Certificate cert;
    static final AtomicInteger relayStatus = new AtomicInteger(200);
    static final AtomicInteger seq = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        String db = "emailqb_" + UUID.randomUUID().toString().replace("-", "");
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
        keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        cert = Mockito.mock(X509Certificate.class);
        Mockito.when(cert.getPublicKey()).thenReturn(keys.getPublic());
        relay = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        relay.createContext("/email", ex -> {
            ex.getRequestBody().readAllBytes();
            int st = relayStatus.get();
            byte[] out = (st == 200 ? "{\"id\":\"qb-ses-" + seq.incrementAndGet() + "\"}" : "{\"error\":\"x\"}").getBytes(StandardCharsets.UTF_8);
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
        relayStatus.set(200);
    }

    static HttpEmailProvider provider(Set<String> topics) {
        return new HttpEmailProvider("ses", "http://127.0.0.1:" + relay.getAddress().getPort(), "k", JSON, topics, url -> cert, CLOCK, java.time.Duration.ofMinutes(15));
    }

    static EmailService service() {
        var meters = new SimpleMeterRegistry();
        var props = new CommsConsumerProperties("emqb", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        return new EmailService(app, tx, crypto, provider(Set.of(OWN_TOPIC)), new SendGate(new ConsentSnapshotStore(app), app, meters, CLOCK),
                new StreamEventPublisher(valkey, props, JSON, CLOCK), JSON, meters, CLOCK, "no-reply@mail.nabd.example");
    }

    static EmailService.SendRequest req(String to, UUID requestId, String... params) {
        return new EmailService.SendRequest(to, "invoice_ready", "en", List.of(params.length == 0 ? new String[] {"https://pay.nabd.example/l/abc"} : params), "Care Clinic", null, requestId, null);
    }

    static byte[] signed(String message, String topic, String timestamp) throws Exception {
        String id = "m-" + seq.incrementAndGet();
        String unsigned = "Message\n" + message + "\nMessageId\n" + id + "\nTimestamp\n" + timestamp + "\nTopicArn\n" + topic + "\nType\nNotification\n";
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(keys.getPrivate());
        s.update(unsigned.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("Type", "Notification");
        m.put("MessageId", id);
        m.put("TopicArn", topic);
        m.put("Message", message);
        m.put("Timestamp", timestamp);
        m.put("SignatureVersion", "2");
        m.put("Signature", Base64.getEncoder().encodeToString(s.sign()));
        m.put("SigningCertURL", CERT_URL);
        return JSON.writeValueAsBytes(m);
    }

    static String bounce(String providerId, String type, String... addresses) {
        StringBuilder r = new StringBuilder();
        for (String a : addresses) r.append(r.length() == 0 ? "" : ",").append("{\"emailAddress\":\"").append(a).append("\"}");
        return "{\"notificationType\":\"Bounce\",\"mail\":{\"messageId\":\"" + providerId + "\"},\"bounce\":{\"bounceType\":\"" + type + "\",\"bouncedRecipients\":[" + r + "]}}";
    }

    MockMvc mvc(EmailService s) {
        return MockMvcBuilders.standaloneSetup(new EmailController(s, "svc-token", new SimpleMeterRegistry())).build();
    }

    String providerId(java.util.UUID messageId) {
        return su.queryForObject("SELECT provider_message_id FROM outbound_messages WHERE id = ?", String.class, messageId);
    }

    // M29-02
    @Test
    void everyInternalEndpointRefusesAMissingOrWrongServiceToken() throws Exception {
        MockMvc m = mvc(service());
        String t = UUID.randomUUID().toString();
        for (String tok : new String[] {null, "", "wrong", "svc-token "}) {
            var send = post("/internal/v1/email/messages").header("X-Tenant-Id", t).contentType("application/json").content("{\"to\":\"a@b.co\",\"templateKey\":\"invoice_ready\"}");
            var tpl = put("/internal/v1/email/templates").header("X-Tenant-Id", t).contentType("application/json").content("{}");
            var chk = post("/internal/v1/email/suppressions:check").contentType("application/json").content("{\"address\":\"a@b.co\"}");
            if (tok != null) {
                send.header("X-Internal-Token", tok);
                tpl.header("X-Internal-Token", tok);
                chk.header("X-Internal-Token", tok);
            }
            m.perform(send).andExpect(status().isUnauthorized());
            m.perform(tpl).andExpect(status().isUnauthorized());
            m.perform(chk).andExpect(status().isUnauthorized());
        }
        m.perform(post("/internal/v1/email/messages").header("X-Internal-Token", "svc-token").contentType("application/json").content("{\"to\":\"a@b.co\"}"))
                .andExpect(status().isBadRequest()); // missing X-Tenant-Id
        m.perform(post("/internal/v1/email/suppressions:check").header("X-Internal-Token", "svc-token").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
    }

    // M29-03
    @Test
    void badRecipientsAndParamsAreRefusedWith400BeforeTheRelay() {
        UUID tenant = UUID.randomUUID();
        for (String to : new String[] {"a@b.co\r\nBcc: x@y.co", "a b@c.co", "a@@b.co", " ", "a@b", "@b.co", "<a@b.co>", "a@b.co,c@d.co", "x".repeat(65) + "@b.co"}) {
            assertThatThrownBy(() -> service().send(tenant, req(to, null))).as(to).isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("RECIPIENT_INVALID"));
        }
        assertThatThrownBy(() -> service().send(tenant, req("a@b.co", null, "1", "2", "3", "4", "5", "6"))).isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("PARAMS_INVALID"));
        assertThatThrownBy(() -> service().send(tenant, req("a@b.co", null, "x".repeat(301)))).isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("PARAMS_INVALID"));
        assertThat(service().send(tenant, req("a@b.co", null, "x".repeat(300))).status()).as("300 chars is the boundary").isEqualTo("sent");
        assertThatThrownBy(() -> service().saveTemplate(tenant, new EmailService.TemplateBody(null, "en", "s", "<p>x</p>", "x"))).isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("TEMPLATE_INVALID"));
        assertThatThrownBy(() -> service().saveTemplate(tenant, new EmailService.TemplateBody("k", "en", "s".repeat(201), "<p>x</p>", "x"))).isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("TEMPLATE_INVALID"));
    }

    // M29-04
    @Test
    void aTemplateSlotTooLargeForAnIntIsRefusedOnSaveOrAtSendNeverA500AndNeverStuckSending() {
        UUID tenant = UUID.randomUUID();
        var s = service();
        boolean saved;
        try {
            s.saveTemplate(tenant, new EmailService.TemplateBody("slot", "en", "A document is waiting", "<p>Open {{99999999999}}</p>", "Open {{99999999999}}"));
            saved = true;
        } catch (InboxException e) {
            saved = false; // refused on save is a fine answer
        }
        if (saved) {
            Throwable t = null;
            try {
                s.send(tenant, new EmailService.SendRequest("a@b.co", "slot", "en", List.of("https://x.example/l"), "C", null, UUID.randomUUID(), null));
            } catch (Throwable e) {
                t = e;
            }
            assertThat(t == null || t instanceof InboxException).as("send threw " + t).isTrue();
            assertThat(su.queryForObject("SELECT count(*) FROM outbound_messages WHERE tenant_id = ? AND status = 'sending'", Integer.class, tenant))
                    .as("a message left in 'sending' forever").isEqualTo(0);
        }
    }

    // M29-05 / M29-06
    @Test
    void phiLintCannotBeBypassedByHtmlTricks() {
        UUID tenant = UUID.randomUUID();
        var s = service();
        List<String> slipped = new ArrayList<>();
        String[][] cases = {
                {"split by empty tag", "Hello", "<p>Your diab<b></b>etes plan</p>", "Open {{1}}"},
                {"split by comment", "Hello", "<p>Your diab<!-- x -->etes plan</p>", "Open {{1}}"},
                {"decimal entity", "Hello", "<p>Your &#100;iabetes plan</p>", "Open {{1}}"},
                {"hex entity", "Hello", "<p>Your d&#x69;abetes plan</p>", "Open {{1}}"},
                {"named entity space", "Hello", "<p>Your&nbsp;HIV&nbsp;result</p>", "Open {{1}}"},
                {"attribute text", "Hello", "<p title=\"diabetes\">Open {{1}}</p>", "Open {{1}}"},
                {"zero width", "dia​betes", "<p>x {{1}}</p>", "Open {{1}}"},
                {"full width", "ＤＩＡＢＥＴＥＳ notice", "<p>x {{1}}</p>", "Open {{1}}"},
                {"upper case", "HIV result", "<p>x {{1}}</p>", "Open {{1}}"},
                {"text part only", "Hello", "<p>x {{1}}</p>", "Your diabetes"},
        };
        for (String[] c : cases) {
            try {
                s.saveTemplate(tenant, new EmailService.TemplateBody("k" + c[0].hashCode(), "en", c[1], c[2], c[3]));
                slipped.add(c[0]);
            } catch (InboxException e) {
                assertThat(e.code()).as(c[0]).isEqualTo("EMAIL_TEMPLATE_PHI");
            }
        }
        assertThat(slipped).as("medical wording saved although it renders to the patient").isEmpty();
    }

    // M29-08
    @Test
    void sameRequestIdInTwoClinicsSendsBothAndNeitherSeesTheOthersTemplate() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), rid = UUID.randomUUID();
        var sa = service().send(a, req("x@example.com", rid));
        var sb = service().send(b, req("y@example.com", rid));
        assertThat(sa.status()).isEqualTo("sent");
        assertThat(sb.status()).as("request ids are per clinic").isEqualTo("sent");
        assertThat(sb.messageId()).isNotEqualTo(sa.messageId());
    }

    // M29-09 / M29-11 / M29-12 / M29-13 / M29-14
    @Test
    void signedBounceFlow_replayIdempotent_softIgnored_complaintSuppresses_tamperedAndOversizeRefused() throws Exception {
        var svc = service();
        MockMvc m = mvc(svc);
        UUID tenant = UUID.randomUUID();
        var hard = svc.send(tenant, req("Hard@Example.com", UUID.randomUUID()));
        var soft = svc.send(tenant, req("soft@example.com", UUID.randomUUID()));
        var spam = svc.send(tenant, req("spam@example.com", UUID.randomUUID()));

        byte[] hardBody = signed(bounce(providerId(hard.messageId()), "Permanent", "HARD@example.com"), OWN_TOPIC, "2026-12-05T04:59:00.000Z");
        m.perform(post("/v1/webhooks/email/ses").content(hardBody).contentType("text/plain")).andExpect(status().isOk());
        m.perform(post("/v1/webhooks/email/ses").content(hardBody).contentType("text/plain")).andExpect(status().isOk()); // SNS retry
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_events WHERE field = 'email_event' AND dedupe_key LIKE ?", Integer.class, "email:ses:" + providerId(hard.messageId()) + ":%")).isEqualTo(1);

        m.perform(post("/v1/webhooks/email/ses").content(signed(bounce(providerId(soft.messageId()), "Transient", "soft@example.com"), OWN_TOPIC, "2026-12-05T04:59:00.000Z")).contentType("text/plain"))
                .andExpect(status().isOk());
        String complaint = "{\"notificationType\":\"Complaint\",\"mail\":{\"messageId\":\"" + providerId(spam.messageId()) + "\"},\"complaint\":{\"complainedRecipients\":[{\"emailAddress\":\"SPAM@example.com\"}]}}";
        m.perform(post("/v1/webhooks/email/ses").content(signed(complaint, OWN_TOPIC, "2026-12-05T04:59:00.000Z")).contentType("text/plain")).andExpect(status().isOk());

        assertThat(svc.drainEvents()).isGreaterThan(0);
        assertThat(svc.drainEvents()).as("a second drain has nothing to do").isEqualTo(0);
        assertThat(svc.suppression("hard@example.com")).contains("hard_bounce");
        assertThat(svc.suppression("soft@example.com")).as("a soft bounce is not a suppression").isEmpty();
        assertThat(svc.suppression("spam@example.com")).contains("complaint");
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE id = ?", String.class, hard.messageId())).isEqualTo("failed");
        assertThat(su.queryForObject("SELECT status FROM outbound_messages WHERE id = ?", String.class, soft.messageId())).isEqualTo("sent");
        assertThat(su.queryForObject("SELECT error_code FROM outbound_messages WHERE id = ?", String.class, spam.messageId())).isEqualTo("COMPLAINT");
        assertThat(svc.send(tenant, req("hard@example.com", UUID.randomUUID())).status()).isEqualTo("blocked");
        m.perform(post("/internal/v1/email/suppressions:check").header("X-Internal-Token", "svc-token").contentType("application/json").content("{\"address\":\"HARD@example.com \"}"))
                .andExpect(status().isOk());

        byte[] tampered = new String(hardBody, StandardCharsets.UTF_8).replace("HARD@example.com", "victim@example.com").getBytes(StandardCharsets.UTF_8);
        m.perform(post("/v1/webhooks/email/ses").content(tampered).contentType("text/plain")).andExpect(status().isUnauthorized());
        m.perform(post("/v1/webhooks/email/ses").content("garbage".getBytes()).contentType("text/plain")).andExpect(status().isUnauthorized());
        m.perform(post("/v1/webhooks/email/ses").content(new byte[300_000]).contentType("text/plain")).andExpect(status().is(413));
        m.perform(post("/v1/webhooks/email/sendgrid").content(hardBody).contentType("text/plain")).andExpect(status().isNotFound());
        assertThat(svc.suppression("victim@example.com")).isEmpty();
    }

    // M29-10: a validly AWS-signed message from somebody else's SNS topic, allow-list left at its default (empty)
    @Test
    void aSignedMessageFromAForeignTopicIsRefusedByDefault() throws Exception {
        var svc = service(); // allow-list holds only our own topic
        MockMvc m = mvc(svc);
        byte[] foreign = signed(bounce("qb-unknown-" + UUID.randomUUID(), "Permanent", "patient-victim@example.com"), "arn:aws:sns:us-east-1:666666666666:attacker-topic", "2026-12-05T04:59:00.000Z");
        int code = m.perform(post("/v1/webhooks/email/ses").content(foreign).contentType("text/plain")).andReturn().getResponse().getStatus();
        svc.drainEvents();
        assertThat(svc.suppression("patient-victim@example.com")).as("a stranger's SNS topic suppressed a patient's address (webhook answered " + code + ")").isEmpty();
        assertThat(code).isEqualTo(401);
    }

    // M29-10b: SNS says to reject messages older than a short window
    @Test
    void aSignedMessageTimestampedYearsAgoIsRefused() throws Exception {
        var svc = service();
        byte[] old = signed(bounce("qb-old-" + UUID.randomUUID(), "Permanent", "old-replay@example.com"), OWN_TOPIC, "2019-01-01T00:00:00.000Z");
        int code = mvc(svc).perform(post("/v1/webhooks/email/ses").content(old).contentType("text/plain")).andReturn().getResponse().getStatus();
        assertThat(code).as("a captured notification replayed years later").isEqualTo(401);
    }

    // M29-15
    @Test
    void noAddressOrBodyReachesTheLogsOnSendBounceOrFailure() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            var svc = service();
            UUID tenant = UUID.randomUUID();
            var sent = svc.send(tenant, req("logcheck.person@example.com", UUID.randomUUID(), "https://pay.nabd.example/l/SECRETLINK"));
            relayStatus.set(500);
            svc.send(tenant, req("logfail.person@example.com", UUID.randomUUID(), "https://pay.nabd.example/l/SECRETLINK2"));
            relayStatus.set(200);
            svc.storeEvents(List.of(new EmailProvider.Event(providerId(sent.messageId()), "hard_bounce", "logcheck.person@example.com")));
            svc.drainEvents();
            mvc(svc).perform(post("/v1/webhooks/email/ses").content("{\"Message\":\"logjunk.person@example.com\"}".getBytes()).contentType("text/plain"));
            try {
                svc.send(tenant, req("bad address logbad.person@example.com", null));
            } catch (InboxException ignored) {
            }
            String all = String.join("\n", appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            assertThat(all).doesNotContain("logcheck.person").doesNotContain("logfail.person").doesNotContain("logjunk.person").doesNotContain("logbad.person").doesNotContain("SECRETLINK");
        } finally {
            root.detachAppender(appender);
        }
    }
}
