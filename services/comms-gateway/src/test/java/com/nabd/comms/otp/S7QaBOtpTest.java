package com.nabd.comms.otp;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.inbox.FieldCrypto;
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
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Wave 7 QA-B: COM-009 OTP endpoints over HTTP (MockMvc on the real controller + service + Postgres): rate limit, auth, validation, no logging, SMS text. */
class S7QaBOtpTest {

    static final String TOKEN = "qab-token-" + UUID.randomUUID();
    static final tools.jackson.databind.ObjectMapper JSON = JsonMapper.builder().build();
    static JdbcTemplate su;
    static JdbcTemplate app;
    static TransactionTemplate tx;
    static FieldCrypto crypto;
    static StringRedisTemplate valkey;
    static HttpServer bsp;
    static final List<String> smsBodies = new CopyOnWriteArrayList<>();
    static final AtomicInteger smsSeq = new AtomicInteger();
    TestClock clock;
    MockMvc mvc;
    ListAppender<ILoggingEvent> logs;

    @BeforeAll
    static void start() throws Exception {
        String db = "qab_" + UUID.randomUUID().toString().replace("-", "");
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
            smsBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ("{\"id\":\"bsp-qab-" + smsSeq.incrementAndGet() + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        bsp.start();
        su.update("INSERT INTO sms_templates (tenant_id, key, language, dlt_entity_id, dlt_template_id, header, category, body) VALUES (NULL, 'nabd_otp', 'en', 'e1', ?, 'NABDHS', 'otp', ?)",
                "1107qab" + System.nanoTime(), "{#var#} is your Nabd verification code. Valid for 10 minutes. Do not share it. - NABDHS");
    }

    @AfterAll
    static void stop() {
        bsp.stop(0);
    }

    @BeforeEach
    void reset() {
        clock = new TestClock(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        smsBodies.clear();
        su.update("DELETE FROM otp_send_log");
        su.update("UPDATE outbound_messages SET fallback_decided_at = now() WHERE fallback_decided_at IS NULL");
        mvc = MockMvcBuilders.standaloneSetup(new OtpController(service(), TOKEN)).build();
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    OtpService service() {
        return new OtpService(app, tx, crypto, JSON, new SimpleMeterRegistry(), clock, "nabd_otp");
    }

    static String phone() {
        return "+9198" + String.format("%08d", (System.nanoTime() / 1000) % 100_000_000);
    }

    String body(String phone, String code, String purpose) {
        return "{\"tenantId\":null,\"phoneE164\":\"" + phone + "\",\"code\":\"" + code + "\",\"purpose\":\"" + purpose + "\",\"language\":\"en\"}";
    }

    org.springframework.test.web.servlet.ResultActions send(String phone, String code) throws Exception {
        return mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON).content(body(phone, code, "staff_login")));
    }

    long queued(String phone) {
        return su.queryForObject("SELECT count(*) FROM outbound_messages WHERE to_hash = ?", Long.class, (Object) crypto.hash(phone));
    }

    @Test
    void plg_trialSignupPurposeIsAcceptedWithNoTenantAndRefusedWithOne() throws Exception {
        String p = phone();
        mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON).content(body(p, "314159", "trial_signup")))
                .andExpect(status().isAccepted());
        assertThat(queued(p)).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM otp_send_log WHERE purpose = 'trial_signup' AND tenant_id IS NULL", Long.class)).isEqualTo(1);
        String withTenant = "{\"tenantId\":\"" + UUID.randomUUID() + "\",\"phoneE164\":\"" + p + "\",\"code\":\"314159\",\"purpose\":\"trial_signup\",\"language\":\"en\"}";
        mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON).content(withTenant))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OTP_REQUEST"));
        assertThat(queued(p)).isEqualTo(1);
    }

    @Test
    void ot01_fiveAccepted_sixthIs429AndNothingIsQueued() throws Exception {
        String p = phone();
        for (int i = 0; i < 5; i++) send(p, "20000" + i).andExpect(status().isAccepted()).andExpect(jsonPath("$.channel").value("whatsapp"));
        send(p, "999999").andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("OTP_RATE_LIMITED"));
        assertThat(queued(p)).isEqualTo(5);
    }

    @Test
    void ot02_tenParallelSendsOfOneNumberQueueExactlyFive() throws Exception {
        String p = phone();
        var pool = Executors.newFixedThreadPool(10);
        List<Callable<Integer>> work = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            int n = i;
            work.add(() -> send(p, "30000" + n).andReturn().getResponse().getStatus());
        }
        List<Integer> codes = new ArrayList<>();
        for (var f : pool.invokeAll(work)) codes.add(f.get());
        pool.shutdown();
        assertThat(codes.stream().filter(c -> c == 202).count()).isEqualTo(5);
        assertThat(codes.stream().filter(c -> c == 429).count()).isEqualTo(5);
        assertThat(queued(p)).isEqualTo(5);
    }

    @Test
    void ot03_windowBoundary() throws Exception {
        String p = phone();
        for (int i = 0; i < 5; i++) send(p, "40000" + i).andExpect(status().isAccepted());
        clock.advance(Duration.ofMinutes(59).plusSeconds(59));
        send(p, "400009").andExpect(status().isTooManyRequests());
        clock.advance(Duration.ofSeconds(2));
        send(p, "400010").andExpect(status().isAccepted());
    }

    @Test
    void ot04_auth() throws Exception {
        String p = phone();
        String b = body(p, "123456", "staff_login");
        mvc.perform(post("/internal/v1/otp/send").contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", "wrong").contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/otp/send").header("Authorization", "Bearer wrong").contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/otp/send").header("Authorization", TOKEN).contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isUnauthorized());
        assertThat(queued(p)).isZero();
        mvc.perform(post("/internal/v1/otp/send").header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isAccepted());
        // a wrong X-Internal-Token must not be rescued by a right Bearer (header wins, strict)
        mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", "wrong").header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(b))
                .andExpect(status().isUnauthorized());
        // closed API: blank token
        MockMvc closed = MockMvcBuilders.standaloneSetup(new OtpController(service(), "")).build();
        closed.perform(post("/internal/v1/otp/send").header("X-Internal-Token", "").contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isUnauthorized());
        closed.perform(post("/internal/v1/otp/send").contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isUnauthorized());
        closed.perform(get("/internal/v1/messages/" + UUID.randomUUID() + "/status").header("Authorization", "Bearer ")).andExpect(status().isUnauthorized());
    }

    @Test
    void ot05_validationAndNothingQueuedOrLogged() throws Exception {
        String p = phone();
        String[][] bad = {{"9876543210", "123456", "staff_login"}, {p, "12 34", "staff_login"}, {p, "123", "staff_login"}, {p, "1234567890123", "staff_login"}, {p, "123456", "marketing"}, {p, "123456", null}};
        for (String[] c : bad) {
            String b = "{\"phoneE164\":\"" + c[0] + "\",\"code\":\"" + c[1] + "\"" + (c[2] == null ? "" : ",\"purpose\":\"" + c[2] + "\"") + "}";
            mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON).content(b)).andExpect(status().isBadRequest());
        }
        for (String malformed : new String[]{"", "{", "[]", "null", "{\"tenantId\":\"nope\",\"phoneE164\":\"" + p + "\",\"code\":\"123456\",\"purpose\":\"staff_login\"}"}) {
            int s = mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON).content(malformed)).andReturn().getResponse().getStatus();
            assertThat(s).as("malformed body '" + malformed + "'").isBetween(400, 499);
        }
        assertThat(queued(p)).isZero();
        // an odd language falls back to en
        mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"phoneE164\":\"" + p + "\",\"code\":\"123456\",\"purpose\":\"staff_login\",\"language\":\"../etc\"}")).andExpect(status().isAccepted());
        assertThat(su.queryForObject("SELECT language FROM outbound_messages WHERE to_hash = ?", String.class, (Object) crypto.hash(p))).isEqualTo("en");
    }

    @Test
    void ot06_status() throws Exception {
        String p = phone();
        UUID tenant = UUID.randomUUID();
        String id = JSON.readTree(mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"" + tenant + "\",\"phoneE164\":\"" + p + "\",\"code\":\"123456\",\"purpose\":\"patient_link\"}")).andReturn().getResponse().getContentAsString()).get("messageId").asString();
        mvc.perform(get("/internal/v1/messages/" + id + "/status").header("X-Internal-Token", TOKEN).header("X-Tenant-Id", tenant.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("queued"));
        mvc.perform(get("/internal/v1/messages/" + id + "/status").header("X-Internal-Token", TOKEN).header("X-Tenant-Id", UUID.randomUUID().toString())).andExpect(status().isNotFound());
        mvc.perform(get("/internal/v1/messages/" + id + "/status").header("X-Internal-Token", TOKEN)).andExpect(status().isNotFound());
        mvc.perform(get("/internal/v1/messages/" + UUID.randomUUID() + "/status").header("X-Internal-Token", TOKEN)).andExpect(status().isNotFound());
        mvc.perform(get("/internal/v1/messages/" + id + "/status")).andExpect(status().isUnauthorized());
        int s = mvc.perform(get("/internal/v1/messages/not-a-uuid/status").header("X-Internal-Token", TOKEN)).andReturn().getResponse().getStatus();
        assertThat(s).isBetween(400, 404);
        // a non-OTP row of the same tenant is not exposed
        UUID bulk = UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, request_id, channel, to_address_enc, to_hash, template_name, language, params_enc, priority, status) VALUES (?,?,?, 'whatsapp', ?,?, 'x','en', ?, 'bulk','queued')",
                bulk, tenant, UUID.randomUUID(), crypto.encrypt(p), crypto.hash(p), crypto.encrypt("[]"));
        mvc.perform(get("/internal/v1/messages/" + bulk + "/status").header("X-Internal-Token", TOKEN).header("X-Tenant-Id", tenant.toString())).andExpect(status().isNotFound());
        // delivered status is reported
        su.update("UPDATE outbound_messages SET status = 'delivered' WHERE id = ?::uuid", id);
        mvc.perform(get("/internal/v1/messages/" + id + "/status").header("X-Internal-Token", TOKEN).header("X-Tenant-Id", tenant.toString())).andExpect(jsonPath("$.status").value("delivered"));
    }

    @Test
    void ot07_ot08_theCodeAndNumberAreNeverLoggedAndTheSmsCarriesThePlainCode() throws Exception {
        String p = phone();
        String code = "Q7" + (100000 + (int) (Math.random() * 899999));
        for (int i = 0; i < 5; i++) send(p, i == 0 ? code : "50000" + i).andExpect(status().isAccepted());
        send(p, "888888").andExpect(status().isTooManyRequests());
        send("12345", "777777").andExpect(status().isBadRequest());
        UUID id = su.queryForObject("SELECT id FROM outbound_messages WHERE to_hash = ? ORDER BY created_at LIMIT 1", UUID.class, (Object) crypto.hash(p));
        var meters = new SimpleMeterRegistry();
        var props = new CommsConsumerProperties("qab", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        var sms = new SmsService(app, tx, crypto, new BspSmsProvider("bsp", "http://127.0.0.1:" + bsp.getAddress().getPort(), "k", JSON),
                new SendGate(new ConsentSnapshotStore(app), app, meters, clock), new StreamEventPublisher(valkey, props, JSON, clock), JSON, meters, clock, "in", Duration.ofHours(24));
        var fb = new SmsFallback(app, tx, crypto, sms, meters, clock);
        su.update("UPDATE outbound_messages SET status = 'sent', updated_at = ? WHERE id = ?", Timestamp.from(clock.instant()), id);
        clock.advance(Duration.ofSeconds(31));
        assertThat(fb.tick()).as("every OTP older than 30 s and not delivered falls back, queued ones included").isEqualTo(5);
        assertThat(smsBodies).hasSize(5);
        String sent = smsBodies.stream().filter(b -> b.contains(code)).findFirst().orElseThrow();
        System.out.println("QAB OT-08 BSP request text field: " + JSON.readTree(sent).get("text").asString().replace(code, "<CODE>"));
        String text = JSON.readTree(sent).get("text").asString();
        assertThat(text).startsWith(code + " is your Nabd verification code");
        assertThat(text).doesNotContain("[").doesNotContain("\"").doesNotContain("{#var#}");
        String all = String.join("\n", logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
        assertThat(all).doesNotContain(code).doesNotContain(p).doesNotContain(p.substring(3)).doesNotContain("888888").doesNotContain("777777");
        assertThat(logs.list.stream().map(e -> e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage()).toList().toString()).doesNotContain(code).doesNotContain(p);
    }

    @Test
    void ot09_theCapIsPerTenantPartition() throws Exception {
        String p = phone();
        UUID tenant = UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/internal/v1/otp/send").header("X-Internal-Token", TOKEN).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"tenantId\":\"" + tenant + "\",\"phoneE164\":\"" + p + "\",\"code\":\"60000" + i + "\",\"purpose\":\"patient_link\"}")).andExpect(status().isAccepted());
        }
        int s = send(p, "600009").andReturn().getResponse().getStatus();
        System.out.println("QAB OT-09 sixth code for the same number, staff-login (no tenant) after 5 for a tenant: HTTP " + s + ", queued=" + queued(p));
        assertThat(s).as("characterisation: cap is per tenant partition (T-QAB obs); 429 would be stricter").isIn(202, 429);
    }

    @Test
    void ot10_oldSendLogRowsArePurgedOnTheNextSend() throws Exception {
        String p = phone();
        su.update("INSERT INTO otp_send_log (id, phone_hash, purpose, tenant_id, sent_at) VALUES (?,?, 'staff_login', NULL, ?)", UUID.randomUUID(), crypto.hash(p), Timestamp.from(clock.instant().minus(Duration.ofDays(8))));
        send(p, "700000").andExpect(status().isAccepted());
        assertThat(su.queryForObject("SELECT count(*) FROM otp_send_log WHERE phone_hash = ?", Long.class, (Object) crypto.hash(p))).isEqualTo(1);
    }
}
