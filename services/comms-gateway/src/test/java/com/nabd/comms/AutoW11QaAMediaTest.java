package com.nabd.comms;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxException;
import com.nabd.comms.inbox.InboxService;
import com.nabd.comms.media.InboundMediaService;
import com.nabd.comms.media.InboundMediaService.Outcome;
import com.nabd.comms.media.MediaPorts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** QA-A (wave 11) COM-033 G-01..G-08 of auto-w11-qa-a-testcases.md. */
class AutoW11QaAMediaTest {

    static final Instant NOW = Instant.parse("2026-11-02T10:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final UUID SENDER = UUID.randomUUID();
    static JdbcTemplate su;
    static InboxService inbox;
    static InboundMediaService media;
    static FieldCrypto crypto;
    static StringRedisTemplate valkey;
    static final Map<String, byte[]> objects = new HashMap<>();
    static final Map<String, MediaPorts.Downloaded> meta = new HashMap<>();
    static final AtomicInteger fetches = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        String db = "qamedia_" + UUID.randomUUID().toString().replace("-", "");
        TestInfra.freshComms(db);
        var ds = new DriverManagerDataSource(TestInfra.url(db), "comms_app", TestInfra.APP_PW);
        var app = new JdbcTemplate(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        su = new JdbcTemplate(new DriverManagerDataSource(TestInfra.url(db), TestInfra.PG.getUsername(), TestInfra.PG.getPassword()));
        var cf = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", TestInfra.redisPort));
        cf.afterPropertiesSet();
        valkey = new StringRedisTemplate(cf);
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        crypto = new FieldCrypto(key);
        var props = new CommsConsumerProperties("qamed", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        var publisher = new StreamEventPublisher(valkey, props, JsonMapper.builder().build(), CLOCK);
        inbox = new InboxService(app, tx, crypto, publisher, new StaticListableBeanFactory(Map.of()).getBeanProvider(com.nabd.comms.inbox.PatientDirectory.class), CLOCK);
        MediaPorts.MetaMedia fetcher = (t, s, id) -> {
            fetches.incrementAndGet();
            MediaPorts.Downloaded d = meta.get(id);
            if (d == null) throw new MediaPorts.Expired();
            return d;
        };
        MediaPorts.MediaScanner scanner = d -> new String(d, StandardCharsets.ISO_8859_1).contains("EICAR-STANDARD-ANTIVIRUS-TEST-FILE");
        MediaPorts.MediaObjectStore store = new MediaPorts.MediaObjectStore() {
            public void put(String k, byte[] c) { objects.put(k, c); }
            public Optional<byte[]> get(String k) { return Optional.ofNullable(objects.get(k)); }
        };
        media = new InboundMediaService(app, tx, crypto, fetcher, scanner, store, publisher, CLOCK);
    }

    @BeforeEach
    void reset() {
        fetches.set(0);
    }

    static byte[] ogg(String tail) {
        byte[] head = "OggS\0\2\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1);
        byte[] t = tail.getBytes(StandardCharsets.ISO_8859_1);
        byte[] out = Arrays.copyOf(head, head.length + t.length);
        System.arraycopy(t, 0, out, head.length, t.length);
        return out;
    }

    /** A stored inbound audio message; returns {messageId, mediaRef}. */
    UUID[] message(UUID tenant, String metaId, MediaPorts.Downloaded d) {
        if (d != null) meta.put(metaId, d);
        UUID ref = UUID.randomUUID();
        var r = inbox.recordInbound(tenant, SENDER, "+9198" + (10000000 + (int) (Math.random() * 89999999)),
                new InboxService.Inbound("wamid." + UUID.randomUUID(), "audio", null, null, ref, null, NOW.minusSeconds(60)));
        return new UUID[]{r.inboundId(), ref};
    }

    byte[] padded(byte[] head, int total) {
        return Arrays.copyOf(head, total);
    }

    @Test
    void g01_sniffBoundaryElevenBytesRefusedTwelveAccepted() {
        UUID tenant = UUID.randomUUID();
        byte[] eleven = padded("OggS".getBytes(StandardCharsets.ISO_8859_1), 11);
        byte[] twelve = padded("OggS".getBytes(StandardCharsets.ISO_8859_1), 12);
        UUID[] a = message(tenant, "s11", new MediaPorts.Downloaded(eleven, "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, a[1], "s11", "audio/ogg")).isEqualTo(Outcome.UNSUPPORTED);
        UUID[] b = message(tenant, "s12", new MediaPorts.Downloaded(twelve, "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, b[1], "s12", "audio/ogg")).isEqualTo(Outcome.STORED);
    }

    @Test
    void g02_sizeBoundaryExactlySixteenMiBIsAcceptedOneByteMoreIsNot_andAnEmptyBodyFails() {
        UUID tenant = UUID.randomUUID();
        int max = (int) InboundMediaService.MAX_BYTES;
        UUID[] ok = message(tenant, "max", new MediaPorts.Downloaded(padded(ogg(""), max), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, ok[1], "max", "audio/ogg")).as("exactly 16 MiB").isEqualTo(Outcome.STORED);
        UUID[] over = message(tenant, "max1", new MediaPorts.Downloaded(padded(ogg(""), max + 1), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, over[1], "max1", "audio/ogg")).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(su.queryForObject("SELECT failure_reason FROM inbound_media WHERE id = ?", String.class, over[1])).isEqualTo("TOO_LARGE");
        UUID[] empty = message(tenant, "empty", new MediaPorts.Downloaded(new byte[0], "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, empty[1], "empty", "audio/ogg")).isNotEqualTo(Outcome.STORED);
    }

    @Test
    void g03_g04_activeContentTypesAndLabelMismatchAreRefused_mimeParametersAndCaseAreNormalised() {
        UUID tenant = UUID.randomUUID();
        for (String t : new String[]{"image/svg+xml", "text/html", "application/pdf", "video/mp4", "text/plain"}) {
            UUID[] m = message(tenant, "t" + t, new MediaPorts.Downloaded(ogg("<svg onload=alert(1)>"), t));
            assertThat(media.ingest(tenant, SENDER, m[1], "t" + t, t)).as(t).isEqualTo(Outcome.UNSUPPORTED);
        }
        UUID[] png = message(tenant, "pngasogg", new MediaPorts.Downloaded(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13, 'I'}, "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, png[1], "pngasogg", "audio/ogg")).as("PNG bytes labelled audio/ogg").isEqualTo(Outcome.UNSUPPORTED);
        UUID[] up = message(tenant, "upper", new MediaPorts.Downloaded(ogg("fine"), "AUDIO/OGG; codecs=opus"));
        assertThat(media.ingest(tenant, SENDER, up[1], "upper", "AUDIO/OGG; codecs=opus")).isEqualTo(Outcome.STORED);
        assertThat(media.content(tenant, up[1]).mime()).isEqualTo("audio/ogg");
        UUID[] none = message(tenant, "nomime", new MediaPorts.Downloaded(ogg("x"), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, none[1], "nomime", null)).as("no declared type").isEqualTo(Outcome.UNSUPPORTED);
    }

    @Test
    void g05_g06_anotherTenantCannotReachOrIngestOrAttachThisMedia() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        UUID[] m = message(a, "xt", new MediaPorts.Downloaded(ogg("phi"), "audio/ogg"));
        assertThat(media.ingest(a, SENDER, m[1], "xt", "audio/ogg")).isEqualTo(Outcome.STORED);
        assertThatThrownBy(() -> media.content(b, m[1])).hasMessage("MEDIA_UNAVAILABLE");
        assertThatThrownBy(() -> media.infoForMessage(b, m[0])).isInstanceOf(InboxException.class).hasMessage("NO_MEDIA");
        assertThatThrownBy(() -> media.markAttached(b, m[0], UUID.randomUUID(), UUID.randomUUID())).hasMessage("NO_MEDIA");
        assertThatThrownBy(() -> media.ingest(b, SENDER, m[1], "xt", "audio/ogg")).as("tenant B cannot re-ingest A's media ref").isInstanceOf(InboxException.class);
        assertThat(media.infoForMessage(a, m[0]).attachedEncounterId()).as("A's row untouched").isNull();
        assertThat(media.content(a, m[1]).bytes()).isEqualTo(ogg("phi"));
    }

    @Test
    void g07_theInternalControllerNeedsTheServiceToken() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(newController(media, "tok")).setControllerAdvice(errors()).build();
        UUID t = UUID.randomUUID(), id = UUID.randomUUID();
        mvc.perform(get("/internal/v1/inbox/messages/" + id + "/media").header("X-Tenant-Id", t)).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/inbox/messages/" + id + "/media").header("X-Tenant-Id", t).header("X-Internal-Token", "bad")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/inbox/media/" + id + "/content").header("X-Tenant-Id", t)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/inbox/messages/" + id + "/media/attached").header("X-Tenant-Id", t).contentType("application/json")
                .content("{\"encounterId\":\"" + id + "\",\"documentId\":\"" + id + "\"}")).andExpect(status().isUnauthorized());
        var closed = MockMvcBuilders.standaloneSetup(newController(media, "")).setControllerAdvice(errors()).build();
        closed.perform(get("/internal/v1/inbox/media/" + id + "/content").header("X-Tenant-Id", t).header("X-Internal-Token", "")).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/inbox/messages/" + id + "/media/attached").header("X-Tenant-Id", t).header("X-Internal-Token", "tok").contentType("application/json")
                .content("{}")).andExpect(status().isBadRequest());
    }

    private static Object errors() throws Exception {
        var c = Class.forName("com.nabd.comms.inbox.InboxErrors").getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    private static Object newController(InboundMediaService s, String token) throws Exception {
        var c = Class.forName("com.nabd.comms.media.InboundMediaController").getDeclaredConstructors()[0];
        c.setAccessible(true);
        return c.newInstance(s, token);
    }

    @Test
    void g08_theStubScannerOnlyKnowsEicar_aNonEicarPayloadInsideAValidOggIsStored_declaredShortcut() {
        UUID tenant = UUID.randomUUID();
        UUID[] m = message(tenant, "mal", new MediaPorts.Downloaded(ogg("MZ\u0090\u0000 pretend-malware-payload"), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, m[1], "mal", "audio/ogg")).isEqualTo(Outcome.STORED);
    }
}
