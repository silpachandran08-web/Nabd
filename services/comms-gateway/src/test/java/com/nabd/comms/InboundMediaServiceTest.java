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

/** COM-033 against a real Postgres (RLS as comms_app): download, type check, scan, encrypted storage, unavailable states, attach. */
class InboundMediaServiceTest {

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
        String db = "media_" + UUID.randomUUID().toString().replace("-", "");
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
        var props = new CommsConsumerProperties("med", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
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

    @Test
    void aCleanVoiceNoteIsStoredEncryptedAndPlayableOnlyForItsTenant() {
        UUID tenant = UUID.randomUUID();
        byte[] audio = ogg("voice-note-bytes-that-are-phi");
        UUID[] m = message(tenant, "m1", new MediaPorts.Downloaded(audio, "audio/ogg; codecs=opus"));
        assertThat(media.ingest(tenant, SENDER, m[1], "m1", "audio/ogg; codecs=opus")).isEqualTo(Outcome.STORED);
        assertThat(media.ingest(tenant, SENDER, m[1], "m1", "audio/ogg")).as("idempotent: not fetched again").isEqualTo(Outcome.STORED);
        assertThat(fetches.get()).isEqualTo(1);
        String key = su.queryForObject("SELECT object_key FROM inbound_media WHERE id = ?", String.class, m[1]);
        assertThat(key).startsWith("tenant/" + tenant + "/");
        assertThat(objects.get(key)).as("ciphertext at rest").isNotEqualTo(audio);
        assertThat(new String(objects.get(key), StandardCharsets.ISO_8859_1)).doesNotContain("voice-note");
        assertThat(media.content(tenant, m[1]).bytes()).isEqualTo(audio);
        assertThat(media.content(tenant, m[1]).mime()).isEqualTo("audio/ogg");
        var page = inbox.messages(tenant, media.infoForMessage(tenant, m[0]).mediaRef() == null ? null : threadOf(m[0]), null, 10);
        assertThat(page.items()).singleElement().satisfies(i -> {
            assertThat(i.mediaStatus()).isEqualTo("ready");
            assertThat(i.mediaMime()).isEqualTo("audio/ogg");
        });
        UUID other = UUID.randomUUID();
        assertThatThrownBy(() -> media.content(other, m[1])).isInstanceOf(InboxException.class).hasMessage("MEDIA_UNAVAILABLE");
    }

    UUID threadOf(UUID messageId) {
        return su.queryForObject("SELECT thread_id FROM inbound_messages WHERE id = ?", UUID.class, messageId);
    }

    @Test
    void anInfectedFileIsQuarantinedNotStoredNotShown() {
        UUID tenant = UUID.randomUUID();
        UUID[] m = message(tenant, "bad", new MediaPorts.Downloaded(ogg("X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, m[1], "bad", "audio/ogg")).isEqualTo(Outcome.QUARANTINED);
        assertThat(su.queryForObject("SELECT scan_status || coalesce(object_key, '-') FROM inbound_media WHERE id = ?", String.class, m[1])).isEqualTo("infected-");
        assertThat(inbox.messages(tenant, threadOf(m[0]), null, 10).items()).singleElement().satisfies(i -> assertThat(i.mediaStatus()).isEqualTo("unavailable"));
        assertThatThrownBy(() -> media.content(tenant, m[1])).hasMessage("MEDIA_UNAVAILABLE");
    }

    @Test
    void anExpiredMetaUrlIsRecordedAndARetryCanStillSucceed() {
        UUID tenant = UUID.randomUUID();
        UUID[] m = message(tenant, "late", null);
        assertThat(media.ingest(tenant, SENDER, m[1], "late", "audio/ogg")).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(su.queryForObject("SELECT failure_reason FROM inbound_media WHERE id = ?", String.class, m[1])).isEqualTo("MEDIA_EXPIRED");
        assertThatThrownBy(() -> media.content(tenant, m[1])).hasMessage("MEDIA_UNAVAILABLE");
        meta.put("late", new MediaPorts.Downloaded(ogg("ok"), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, m[1], "late", "audio/ogg")).isEqualTo(Outcome.STORED);
    }

    @Test
    void unsupportedTypesTooLargeAndRenamedFilesAreRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] a = message(tenant, "exe", new MediaPorts.Downloaded(ogg("x"), "application/x-msdownload"));
        assertThat(media.ingest(tenant, SENDER, a[1], "exe", "application/x-msdownload")).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(fetches.get()).as("an unsupported type is not even downloaded").isZero();
        UUID[] b = message(tenant, "big", new MediaPorts.Downloaded(ogg("x".repeat((int) InboundMediaService.MAX_BYTES)), "audio/ogg"));
        assertThat(media.ingest(tenant, SENDER, b[1], "big", "audio/ogg")).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(su.queryForObject("SELECT failure_reason FROM inbound_media WHERE id = ?", String.class, b[1])).isEqualTo("TOO_LARGE");
        UUID[] c = message(tenant, "fake", new MediaPorts.Downloaded("#!/bin/sh\nrm -rf /\n".getBytes(StandardCharsets.UTF_8), "image/jpeg"));
        assertThat(media.ingest(tenant, SENDER, c[1], "fake", "image/jpeg")).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(su.queryForObject("SELECT failure_reason FROM inbound_media WHERE id = ?", String.class, c[1])).isEqualTo("TYPE_MISMATCH");
    }

    @Test
    void attachIsRememberedOncePublishesTheEventAndNeedsCleanMedia() {
        UUID tenant = UUID.randomUUID();
        UUID[] m = message(tenant, "att", new MediaPorts.Downloaded(ogg("hi"), "audio/ogg"));
        UUID enc = UUID.randomUUID(), doc = UUID.randomUUID();
        assertThatThrownBy(() -> media.markAttached(tenant, m[0], enc, doc)).as("not downloaded yet").hasMessage("MEDIA_UNAVAILABLE");
        assertThat(media.ingest(tenant, SENDER, m[1], "att", "audio/ogg")).isEqualTo(Outcome.STORED);
        var first = media.markAttached(tenant, m[0], enc, doc);
        var second = media.markAttached(tenant, m[0], UUID.randomUUID(), UUID.randomUUID());
        assertThat(second).as("first writer wins").isEqualTo(first);
        assertThat(media.infoForMessage(tenant, m[0]).attachedDocumentId()).isEqualTo(doc);
        long events = valkey.opsForStream().range("ev:med:comms", org.springframework.data.domain.Range.unbounded()).stream()
                .map(r -> String.valueOf(r.getValue().get("ce"))).filter(ce -> ce.contains("comms.media.attached.v1") && ce.contains(m[1].toString())).count();
        assertThat(events).isEqualTo(1);
        UUID plain = inbox.recordInbound(tenant, SENDER, "+919811112222", new InboxService.Inbound("wamid." + UUID.randomUUID(), "text", "hello", null, null, null, NOW)).inboundId();
        assertThatThrownBy(() -> media.infoForMessage(tenant, plain)).hasMessage("NO_MEDIA");
    }

    static byte[] jpeg(String tail) {
        byte[] head = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16};
        byte[] t = tail.getBytes(StandardCharsets.ISO_8859_1);
        byte[] out = Arrays.copyOf(head, head.length + t.length);
        System.arraycopy(t, 0, out, head.length, t.length);
        return out;
    }

    @Test
    void aFlowPhotoIsScannedStoredEncryptedAndReadableOnlyByItsClinic() {
        UUID tenant = UUID.randomUUID();
        byte[] photo = jpeg("insurance-card-bytes-that-are-phi");
        var up = media.ingestUpload(tenant, photo, "image/jpeg");
        assertThat(up.outcome()).isEqualTo(Outcome.STORED);
        String key = su.queryForObject("SELECT object_key FROM inbound_media WHERE id = ?", String.class, up.mediaRef());
        assertThat(key).startsWith("tenant/" + tenant + "/");
        assertThat(new String(objects.get(key), StandardCharsets.ISO_8859_1)).doesNotContain("insurance-card");
        assertThat(su.queryForObject("SELECT source || scan_status FROM inbound_media WHERE id = ?", String.class, up.mediaRef())).isEqualTo("flowclean");
        assertThat(media.content(tenant, up.mediaRef()).bytes()).isEqualTo(photo);
        assertThatThrownBy(() -> media.content(UUID.randomUUID(), up.mediaRef())).hasMessage("MEDIA_UNAVAILABLE");
    }

    @Test
    void aFlowPhotoThatIsInfectedOrNotAnImageOrEmptyIsDroppedWithoutARow() {
        UUID tenant = UUID.randomUUID();
        int before = su.queryForObject("SELECT count(*) FROM inbound_media WHERE tenant_id = ?", Integer.class, tenant);
        assertThat(media.ingestUpload(tenant, jpeg("X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"), "image/jpeg").outcome()).isEqualTo(Outcome.QUARANTINED);
        assertThat(media.ingestUpload(tenant, "MZ-not-an-image-at-all".getBytes(StandardCharsets.ISO_8859_1), "image/jpeg").outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(media.ingestUpload(tenant, ogg("audio"), "audio/ogg").outcome()).as("a Flow photo is an image only").isEqualTo(Outcome.UNSUPPORTED);
        assertThat(media.ingestUpload(tenant, new byte[0], "image/jpeg").outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(media.ingestUpload(tenant, jpeg("x".repeat(20)), null).outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(su.queryForObject("SELECT count(*) FROM inbound_media WHERE tenant_id = ?", Integer.class, tenant)).isEqualTo(before);
    }
}
