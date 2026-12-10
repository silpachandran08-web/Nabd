package com.nabd.comms.send;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.provider.Provider;
import com.nabd.comms.quality.ThrottleGate;
import com.nabd.comms.sender.JdbcRouteStore;
import com.nabd.comms.sender.JdbcSenderDirectory;
import com.nabd.comms.sender.SenderClientFactory;
import com.nabd.comms.sender.SenderSelector;
import com.nabd.comms.store.ConsentSnapshotStore;
import com.nabd.comms.testkit.Infra;
import com.nabd.comms.testkit.ProviderStub;
import com.nabd.comms.testkit.TestClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-007 send path against a real Postgres (forced RLS as comms_app): queued rows of several clinics go out through the selector, the
 * consent gate, the atomic claim and the sender's provider (a ProviderStub; Meta itself is not called), and the outcomes land on the rows.
 */
class WhatsAppSendWorkerDbTest {

    static final String DB = "comms_send_worker";
    static final FieldCrypto CRYPTO = new FieldCrypto(new byte[32]);
    static JdbcTemplate app, su;
    static TransactionTemplate tx;
    static StringRedisTemplate valkey;
    static UUID shared;
    final Map<UUID, ProviderStub> stubs = new ConcurrentHashMap<>();
    TestClock clock;
    WhatsAppSendWorker worker;
    UUID tenant;

    @BeforeAll
    static void start() {
        Infra.freshComms(DB);
        su = Infra.superuser(DB);
        var ds = Infra.appDataSource(DB);
        app = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var cf = new LettuceConnectionFactory("127.0.0.1", Infra.redisPort());
        cf.afterPropertiesSet();
        valkey = new StringRedisTemplate(cf);
        valkey.afterPropertiesSet();
        shared = sender(null, "SHARED", "active", "pn-shared");
    }

    static UUID sender(UUID t, String kind, String status, String pn) {
        UUID id = UUID.randomUUID();
        su.update("INSERT INTO sender_accounts (id, tenant_id, kind, provider, phone_number_id, access_token_ref, status, created_at) VALUES (?,?,?,'meta_cloud',?,?,?, now())",
                id, t, kind, pn + "-" + id, "ref-" + id, status);
        return id;
    }

    @BeforeEach
    void perTest() {
        clock = new TestClock(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        tenant = UUID.randomUUID();
        SenderClientFactory.Directory admin = id -> tx.execute(st -> {
            app.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
            app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, new UUID(0, 0).toString());
            return new JdbcSenderDirectory(app).find(id);
        });
        var factory = new SenderClientFactory<Provider>(admin, ref -> "token", c -> stubs.computeIfAbsent(c.sender().id(), i -> new ProviderStub()));
        var meters = new SimpleMeterRegistry();
        var props = new CommsConsumerProperties("in", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        var events = new StreamEventPublisher(valkey, props, JsonMapper.builder().build(), clock);
        worker = new WhatsAppSendWorker(app, tx, new SenderSelector(app, tx), new OutboundClaim(app, tx, CRYPTO, clock),
                new SendGate(new ConsentSnapshotStore(app), app, meters, clock), factory, new TokenBucket(valkey), new ThrottleGate(app, tx, clock),
                new JdbcRouteStore(app), events, meters, clock, 80, 3, 500);
    }

    UUID queued(UUID t, UUID sender, String to, UUID patient, Instant notAfter) {
        UUID id = UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, channel, sender_account_id, patient_ref, to_address_enc, to_hash, template_name, language, params_enc, priority, status, request_id, not_after) "
                        + "VALUES (?,?,'whatsapp',?,?,?,?,'appointment_reminder','en',?,'REMINDER','queued',?,?)", id, t, sender, patient, CRYPTO.encrypt(to), CRYPTO.hash(to),
                CRYPTO.encrypt("[\"Dr A\",\"10:30\"]"), UUID.randomUUID(), notAfter == null ? null : Timestamp.from(notAfter));
        return id;
    }

    String status(UUID id) {
        return su.queryForObject("SELECT status FROM outbound_messages WHERE id = ?", String.class, id);
    }

    @Test
    void aQueuedMessageWithNoSenderLeavesFromTheSharedNumberWithItsParamsAndLeavesAReplyRoute() {
        UUID id = queued(tenant, null, "+966501111111", null, null);

        assertThat(worker.tick()).isEqualTo(1);

        assertThat(status(id)).isEqualTo("sent");
        assertThat(su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, id)).isEqualTo(shared);
        assertThat(su.queryForObject("SELECT provider_message_id FROM outbound_messages WHERE id = ?", String.class, id)).isEqualTo("wamid." + id);
        assertThat(stubs.get(shared).sentTo("+966501111111")).hasSize(1);
        assertThat(su.queryForObject("SELECT count(*) FROM phone_routes WHERE tenant_id = ? AND sender_account_id = ?", Integer.class, tenant, shared))
                .as("inbound replies on the shared number can be routed back to this clinic").isEqualTo(1);
        assertThat(worker.tick()).as("nothing is sent twice").isZero();
        assertThat(stubs.get(shared).calls.get()).isEqualTo(1);
    }

    @Test
    void aClinicWithAnActiveOwnNumberSendsFromItAndOneStillVerifyingStaysOnTheSharedNumber() {
        UUID own = sender(tenant, "TENANT", "active", "pn-own");
        UUID verifying = UUID.randomUUID();
        UUID otherTenant = UUID.randomUUID();
        sender(otherTenant, "TENANT", "verifying", "pn-verifying");
        UUID mine = queued(tenant, null, "+966502222222", null, null);
        UUID theirs = queued(otherTenant, null, "+966503333333", null, null);

        worker.tick();

        assertThat(su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, mine)).isEqualTo(own);
        assertThat(su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, theirs)).as("not active yet: shared").isEqualTo(shared);
        assertThat(stubs.get(own).sentTo("+966502222222")).hasSize(1);
        assertThat(stubs.get(shared).sentTo("+966502222222")).isEmpty();
        assertThat(su.queryForObject("SELECT count(*) FROM phone_routes WHERE tenant_id = ?", Integer.class, tenant)).as("own number: no shared-number route").isZero();
        assertThat(verifying).isNotNull();
    }

    @Test
    void theSendTimeConsentGateBlocksAWithdrawnPatientWithoutCallingTheProvider() {
        UUID refused = UUID.randomUUID(), granted = UUID.randomUUID();
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'messaging',false,1)", tenant, refused);
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'messaging',true,1)", tenant, granted);
        UUID a = queued(tenant, shared, "+966504444444", refused, null);
        UUID b = queued(tenant, shared, "+966505555555", granted, null);

        worker.tick();

        assertThat(status(a)).isEqualTo("blocked");
        assertThat(su.queryForObject("SELECT error_code FROM outbound_messages WHERE id = ?", String.class, a)).isEqualTo("no-messaging-consent");
        assertThat(stubs.get(shared).sentTo("+966504444444")).isEmpty();
        assertThat(status(b)).isEqualTo("sent");
    }

    @Test
    void idc008AMarketingSendAboutAMinorIsBlockedOnTheLivePathEvenWithConsentAndAnAdultSubjectGoes() {
        su.update("INSERT INTO whatsapp_templates (id, tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?,?,'appointment_reminder','appointment_reminder','en','MARKETING','h','b',2,'approved')",
                UUID.randomUUID(), tenant);
        UUID child = UUID.randomUUID(), adult = UUID.randomUUID();
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'marketing',true,1)", tenant, child);
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'marketing',true,1)", tenant, adult);
        UUID a = queued(tenant, shared, "+966501010101", child, null);
        UUID b = queued(tenant, shared, "+966502020202", adult, null);
        su.update("UPDATE outbound_messages SET subject_is_minor = true WHERE id = ?", a);

        worker.tick();

        assertThat(status(a)).isEqualTo("blocked");
        assertThat(su.queryForObject("SELECT error_code FROM outbound_messages WHERE id = ?", String.class, a)).isEqualTo("minor-subject");
        assertThat(stubs.get(shared).sentTo("+966501010101")).isEmpty();
        assertThat(status(b)).isEqualTo("sent");
    }

    @Test
    void aMessagePastItsWindowExpiresInsteadOfGoingOutLate() {
        UUID late = queued(tenant, shared, "+966506666666", null, clock.instant().minusSeconds(60));

        worker.tick();

        assertThat(status(late)).isEqualTo("expired");
        assertThat(stubs.get(shared) == null || stubs.get(shared).sentTo("+966506666666").isEmpty()).isTrue();
    }

    @Test
    void aPermanentRejectionIsDeadLetteredAsFailedAndOtherClinicsAreUnaffected() {
        UUID bad = queued(tenant, shared, "+bad1", null, null);
        UUID otherTenant = UUID.randomUUID();
        UUID good = queued(otherTenant, shared, "+966507777777", null, null);

        worker.tick();

        assertThat(status(bad)).isEqualTo("failed");
        assertThat(su.queryForObject("SELECT error_code FROM outbound_messages WHERE id = ?", String.class, bad)).isEqualTo("131026");
        assertThat(status(good)).isEqualTo("sent");
        assertThat(su.queryForObject("SELECT count(*) FROM outbound_messages WHERE tenant_id = ? AND status = 'failed'", Integer.class, otherTenant)).isZero();
    }

    @Test
    void aProviderOutageKeepsTheMessageRetryingAndItGoesOnceWhenTheProviderReturns() {
        UUID id = queued(tenant, shared, "+966508888888", null, null);
        worker.tick(); // builds the shared sender's provider
        stubs.get(shared).mode = ProviderStub.Mode.DOWN;
        UUID second = queued(tenant, shared, "+966509999999", null, null);

        worker.tick();
        assertThat(status(second)).as("transient failure: waiting for retry, not lost").isEqualTo("sending");

        stubs.get(shared).mode = ProviderStub.Mode.NORMAL;
        clock.advance(Duration.ofSeconds(30));
        worker.tick();

        assertThat(status(second)).isEqualTo("sent");
        assertThat(stubs.get(shared).sentTo("+966509999999")).hasSize(1);
        assertThat(status(id)).isEqualTo("sent");
    }

    @Test
    void aSenderWithoutCredentialsLeavesTheMessageQueued() {
        UUID noSecret = sender(tenant, "TENANT", "active", "pn-nosecret");
        var failing = new SenderClientFactory<Provider>(id -> java.util.Optional.of(new SenderClientFactory.Sender(id, "pn", "w", "ref", "meta_cloud")),
                ref -> { throw new IllegalStateException("no secret"); }, c -> new ProviderStub());
        var w = new WhatsAppSendWorker(app, tx, new SenderSelector(app, tx), new OutboundClaim(app, tx, CRYPTO, clock), new SendGate(new ConsentSnapshotStore(app), app, new SimpleMeterRegistry(), clock),
                failing, new TokenBucket(valkey), new ThrottleGate(app, tx, clock), new JdbcRouteStore(app),
                new StreamEventPublisher(valkey, new CommsConsumerProperties("in", new CommsConsumerProperties.Consumer(true, 50, 5, 60000)), JsonMapper.builder().build(), clock),
                new SimpleMeterRegistry(), clock, 80, 3, 500);
        UUID id = queued(tenant, noSecret, "+966500000001", null, null);

        assertThat(w.tick()).isZero();

        assertThat(status(id)).isEqualTo("queued");
    }

    @Test
    void com043_aReminderClaimGetsThreeButtonsSignedForItsClinicAndAClaimWithoutAKeyOrReferenceGetsNone() {
        String ref = "0123456789abcdef0123456789abcdef";
        UUID id = UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, channel, sender_account_id, to_address_enc, to_hash, template_name, language, params_enc, priority, status, request_id) "
                        + "VALUES (?,?,'whatsapp',?,?,?,'appt_reminder_24h','en',?,'REMINDER','queued',?)", id, tenant, shared, CRYPTO.encrypt("+966504444444"), CRYPTO.hash("+966504444444"),
                CRYPTO.encrypt("[\"Asha\",\"12 December\",\"10:00\",\"" + ref + "\"]"), UUID.randomUUID());
        var tokens = new com.nabd.comms.sender.ButtonTokens(new byte[32], clock);
        var item = new LaneScheduler.Item(id, tenant, com.nabd.comms.send.Lane.REMINDER, clock.instant(), clock.instant(), 0);

        var req = new OutboundClaim(app, tx, CRYPTO, clock, tokens).claim(shared, item);

        assertThat(req.params()).containsExactly("Asha", "12 December", "10:00");
        assertThat(req.buttonPayloads()).hasSize(3);
        assertThat(req.buttonPayloads()).extracting(t -> tokens.verify(t).orElseThrow().action()).containsExactly("confirm:" + ref, "resched:" + ref, "cancel:" + ref);
        assertThat(req.buttonPayloads()).allSatisfy(t -> assertThat(tokens.verify(t).orElseThrow().tenantId()).isEqualTo(tenant));
        // no key configured: the reminder still goes, without buttons and without the reference in the text
        var plain = new OutboundClaim(app, tx, CRYPTO, clock).claim(shared, item);
        assertThat(plain.buttonPayloads()).isEmpty();
        assertThat(plain.params()).containsExactly("Asha", "12 December", "10:00");
    }
}
