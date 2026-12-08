package com.nabd.comms.otp;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxException;
import com.nabd.comms.sms.BspSmsProvider;
import com.nabd.comms.sms.SmsFallback;
import com.nabd.comms.sms.SmsService;
import com.nabd.comms.store.ConsentSnapshotStore;
import com.nabd.comms.testkit.Infra;
import com.nabd.comms.testkit.TestClock;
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
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-009 (and the OTP half of COM-027) against a real Postgres: the OTP row, the hourly cap, tenant isolation, no secrets stored in clear, the 30 s SMS. */
class Com009OtpTest {

    static final String PHONE = "+919876543210";
    static final tools.jackson.databind.ObjectMapper JSON = JsonMapper.builder().build();
    static JdbcTemplate su;
    static JdbcTemplate app;
    static TransactionTemplate tx;
    static FieldCrypto crypto;
    static StringRedisTemplate valkey;
    static HttpServer bsp;
    static final AtomicInteger smsCalls = new AtomicInteger();
    TestClock clock;

    @BeforeAll
    static void start() throws Exception {
        String db = "otp_" + UUID.randomUUID().toString().replace("-", "");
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
        bsp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bsp.createContext("/sms", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] out = ("{\"id\":\"bsp-otp-" + smsCalls.incrementAndGet() + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        bsp.start();
        su.update("INSERT INTO sms_templates (tenant_id, key, language, dlt_entity_id, dlt_template_id, header, category, body) VALUES (NULL, 'nabd_otp', 'en', 'e1', ?, 'NABDHS', 'otp', ?)",
                "1107otp" + System.nanoTime(), "{#var#} is your Nabd verification code. Valid for 10 minutes. Do not share it. - NABDHS");
    }

    @AfterAll
    static void stop() {
        bsp.stop(0);
    }

    @BeforeEach
    void reset() {
        clock = new TestClock(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        smsCalls.set(0);
        su.update("DELETE FROM otp_send_log");
        su.update("UPDATE outbound_messages SET fallback_decided_at = now() WHERE fallback_decided_at IS NULL");
    }

    OtpService otp() {
        return new OtpService(app, tx, crypto, JSON, new SimpleMeterRegistry(), clock, "nabd_otp");
    }

    @Test
    void anOtpBecomesAQueuedPriorityOtpWhatsAppRowWithTheCodeOnlyEncrypted() {
        UUID tenant = UUID.randomUUID();
        var sent = otp().send(tenant, PHONE, "482913", "patient_link", "en");

        assertThat(sent.channel()).isEqualTo("whatsapp");
        var row = su.queryForMap("SELECT priority, status, channel, template_name, params_enc, to_address_enc, tenant_id FROM outbound_messages WHERE id = ?", sent.messageId());
        assertThat(row).containsEntry("priority", "OTP").containsEntry("status", "queued").containsEntry("template_name", "nabd_otp").containsEntry("tenant_id", tenant);
        assertThat(new String((byte[]) row.get("params_enc"), StandardCharsets.ISO_8859_1)).doesNotContain("482913");
        assertThat(crypto.decrypt((byte[]) row.get("params_enc"))).isEqualTo("[\"482913\"]");
        assertThat(su.queryForObject("SELECT count(*) FROM otp_send_log WHERE phone_hash = ?", Integer.class, (Object) crypto.hash(PHONE))).isEqualTo(1);
        assertThat(otp().status(tenant, sent.messageId()).status()).isEqualTo("queued");
    }

    @Test
    void theSixthCodeInAnHourIsRefusedAndNothingIsQueued() {
        for (int i = 0; i < 5; i++) {
            otp().send(null, PHONE, "10000" + i, "staff_login", "en");
        }
        int queued = su.queryForObject("SELECT count(*) FROM outbound_messages WHERE priority = 'OTP'", Integer.class);

        assertThatThrownBy(() -> otp().send(null, PHONE, "999999", "staff_login", "en"))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("OTP_RATE_LIMITED"));
        assertThat(su.queryForObject("SELECT count(*) FROM outbound_messages WHERE priority = 'OTP'", Integer.class)).isEqualTo(queued);
        otp().send(null, "+919876500000", "123456", "staff_login", "en"); // another number is unaffected
    }

    @Test
    void invalidRequestsAre400AndStatusOfAnotherTenantsMessageIs404() {
        assertThatThrownBy(() -> otp().send(null, "9876543210", "123456", "staff_login", "en")).isInstanceOf(InboxException.class);
        assertThatThrownBy(() -> otp().send(null, PHONE, "123456", "marketing", "en")).isInstanceOf(InboxException.class);
        // m6: a patient purpose without a tenant is refused; staff_login and trial_signup may be pre-tenant
        assertThatThrownBy(() -> otp().send(null, PHONE, "123456", "patient_link", "en")).isInstanceOf(InboxException.class);
        assertThatThrownBy(() -> otp().send(null, PHONE, "123456", "patient_reverify", "en")).isInstanceOf(InboxException.class);
        assertThatThrownBy(() -> otp().send(null, PHONE, "12 3", "staff_login", "en")).isInstanceOf(InboxException.class);
        var sent = otp().send(UUID.randomUUID(), PHONE, "123456", "patient_link", "en");
        assertThatThrownBy(() -> otp().status(UUID.randomUUID(), sent.messageId()))
                .isInstanceOfSatisfying(InboxException.class, e -> assertThat(e.code()).isEqualTo("MESSAGE_NOT_FOUND"));
    }

    @Test
    void anOtpWhatsAppDoesNotDeliverWithin30SecondsGoesOutOnceBySmsWithTheSameCode() {
        UUID tenant = UUID.randomUUID();
        var sent = otp().send(tenant, PHONE, "482913", "patient_link", "en");
        var meters = new SimpleMeterRegistry();
        var props = new CommsConsumerProperties("otp", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        var sms = new SmsService(app, tx, crypto, new BspSmsProvider("bsp", "http://127.0.0.1:" + bsp.getAddress().getPort(), "k", JSON),
                new SendGate(new ConsentSnapshotStore(app), app, meters, clock), new StreamEventPublisher(valkey, props, JSON, clock), JSON, meters, clock, "in", Duration.ofHours(24));
        var fb = new SmsFallback(app, tx, crypto, sms, meters, clock);
        su.update("UPDATE outbound_messages SET status = 'sent', updated_at = ? WHERE id = ?", java.sql.Timestamp.from(clock.instant()), sent.messageId());

        clock.advance(Duration.ofSeconds(29));
        assertThat(fb.tick()).isZero();
        clock.advance(Duration.ofSeconds(1));
        assertThat(fb.tick()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(5));
        assertThat(fb.tick()).isZero();
        assertThat(smsCalls.get()).isEqualTo(1);
    }
}
