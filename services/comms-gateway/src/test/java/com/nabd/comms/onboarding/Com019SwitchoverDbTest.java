package com.nabd.comms.onboarding;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxService;
import com.nabd.comms.inbox.PatientDirectory;
import com.nabd.comms.provider.Provider;
import com.nabd.comms.send.JdbcOutcomeStore;
import com.nabd.comms.send.Lane;
import com.nabd.comms.send.LaneScheduler;
import com.nabd.comms.send.OutboundClaim;
import com.nabd.comms.send.SenderLoop;
import com.nabd.comms.send.TokenBucket;
import com.nabd.comms.sender.InboundRouter;
import com.nabd.comms.sender.JdbcRouteStore;
import com.nabd.comms.sender.PhoneNumberRouter;
import com.nabd.comms.testkit.Infra;
import com.nabd.comms.testkit.ProviderStub;
import com.nabd.comms.testkit.TestClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-019 against a real Postgres (V45, forced RLS as comms_app): a clinic's number becomes active and the clinic moves off the shared number.
 * Sends go through SenderLoop with the atomic OutboundClaim and the fake provider (ProviderStub); nothing here talks to Meta.
 */
class Com019SwitchoverDbTest {

    static final String DB = "comms_switchover";
    static final UUID SHARED = UUID.fromString("00000000-0000-4000-8000-0000000000aa");
    static final FieldCrypto CRYPTO = new FieldCrypto(new byte[32]);
    static final ObjectMapper JSON = new ObjectMapper();
    static JdbcTemplate app, su;
    static TransactionTemplate tx;
    static StringRedisTemplate valkey;
    static SenderTokenVault vault;
    StubMetaGraph meta;
    TestClock clock;
    SenderOnboardingService service;
    UUID tenant;
    String phone;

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
        vault = new SenderTokenVault(app, tx, CRYPTO);
        su.update("INSERT INTO sender_accounts (id, kind, provider, phone_number_id, access_token_ref, status, created_at) VALUES (?, 'SHARED', 'meta_cloud', 'shared-pn', 'shared-ref', 'active', now() - interval '1 day') ON CONFLICT DO NOTHING",
                SHARED);
    }

    @BeforeEach
    void perTest() {
        meta = new StubMetaGraph();
        clock = new TestClock(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        service = new SenderOnboardingService(app, tx, meta, vault, new SenderActivatedEvents(valkey, JSON, clock, "in"), clock, "in");
        tenant = UUID.randomUUID();
        phone = String.valueOf(100000000000L + (long) (Math.random() * 899999999999L));
    }

    // ---------------------------------------------------------------- AC1: scheduled sends move, each goes exactly once

    @Test
    void ac1_500ScheduledRemindersGoFromTheNewNumberOnceAndTheInFlightOneFromTheSharedNumberOnce() {
        UUID other = UUID.randomUUID();
        List<UUID> reminders = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            reminders.add(outbound(tenant, "scheduled", "+96650" + (1000000 + i)));
        }
        UUID inFlight = outbound(tenant, "queued", "+966509999999");
        UUID otherClinic = outbound(other, "scheduled", "+966508888888");
        var recorder = new Recording();
        var shared = new Loop(SHARED, recorder);
        UUID sender = service.start(req()).senderAccountId();

        // the shared loop has claimed one message when the switch happens
        Provider.OutboundRequest claimed = shared.claim.claim(SHARED, item(inFlight));
        assertThat(claimed).isNotNull();
        UUID newSender = activate(sender);
        assertThat(newSender).isEqualTo(sender);
        assertThat(su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, inFlight)).as("claimed before the switch").isEqualTo(SHARED);
        assertThat(new Loop(sender, recorder).claim.claim(sender, item(inFlight))).as("new number cannot take a claimed send").isNull();
        shared.finish(item(inFlight), recorder.send(claimed));

        // the scheduler settles the 500 to queued; both loops still hold every id (worst case), each sends only what names its sender
        su.update("UPDATE outbound_messages SET status = 'queued' WHERE tenant_id = ? AND status = 'scheduled'", tenant);
        var own = new Loop(sender, recorder);
        for (UUID id : reminders) {
            shared.sch.add(item(id));
            own.sch.add(item(id));
        }
        drain(shared, own);

        assertThat(recorder.from).hasSize(501);
        assertThat(recorder.from.values()).allMatch(l -> l.size() == 1); // none sent twice, none from both numbers
        assertThat(reminders).allMatch(id -> recorder.from.get(id).equals(List.of(phone)));
        assertThat(recorder.from.get(inFlight)).containsExactly("shared-pn");
        assertThat(recorder.stub.duplicates()).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM outbound_messages WHERE tenant_id = ? AND status = 'sent' AND sender_account_id = ?", Integer.class, tenant, sender)).isEqualTo(500);
        assertThat(su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, otherClinic)).as("other clinic untouched").isEqualTo(SHARED);
        assertThat(su.queryForObject("SELECT switched_over_at FROM sender_accounts WHERE id = ?", Timestamp.class, sender)).isNotNull();
    }

    @Test
    void ac1_aSendLoopRacingTheSwitchSendsEachMessageExactlyOnceFromTheNumberThatClaimedIt() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            ids.add(outbound(tenant, "queued", "+96651" + (1000000 + i)));
        }
        var recorder = new Recording();
        var shared = new Loop(SHARED, recorder);
        ids.forEach(id -> shared.sch.add(item(id)));
        UUID sender = service.start(req()).senderAccountId();
        meta.nameStatus = "APPROVED";
        var go = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        Thread sending = new Thread(() -> run(go, errors, () -> drain(shared)));
        Thread switching = new Thread(() -> run(go, errors, () -> assertThat(service.poll(sender)).isEqualTo("active")));
        sending.start();
        switching.start();
        go.countDown();
        sending.join();
        switching.join();
        assertThat(errors).isEmpty();

        var own = new Loop(sender, recorder);
        ids.forEach(id -> own.sch.add(item(id)));
        drain(own);

        assertThat(recorder.from).hasSize(300);
        for (UUID id : ids) {
            UUID rowSender = su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, id);
            assertThat(recorder.from.get(id)).as("message sent once, from the sender its row names").containsExactly(rowSender.equals(SHARED) ? "shared-pn" : phone);
        }
        assertThat(su.queryForObject("SELECT count(*) FROM outbound_messages WHERE tenant_id = ? AND status <> 'sent'", Integer.class, tenant)).isZero();
    }

    // ---------------------------------------------------------------- AC2: late replies on the shared number, 30 days

    @Test
    void ac2_aReplyOnTheSharedNumberWithin30DaysLandsInTheSameClinicThreadAndNotAfter() {
        UUID older = UUID.randomUUID();
        String patient = "+966522" + (100000 + (int) (Math.random() * 899999));
        byte[] hash = CRYPTO.hash(patient);
        var routes = new JdbcRouteStore(app);
        tx.executeWithoutResult(st -> routes.recordOutbound(older, SHARED, hash, clock.instant().minus(Duration.ofDays(3))));
        tx.executeWithoutResult(st -> routes.recordOutbound(tenant, SHARED, hash, clock.instant().minus(Duration.ofDays(2))));
        var inbox = inbox();
        UUID thread = inbox.recordInbound(tenant, SHARED, patient, text(clock.instant().minus(Duration.ofDays(2)))).threadId();

        activate(service.start(req()).senderAccountId());
        Instant switched = clock.instant();
        assertThat(su.queryForObject("SELECT expires_at FROM phone_routes WHERE tenant_id = ? AND phone_hash = ?", Timestamp.class, tenant, hash).toInstant())
                .isEqualTo(switched.plus(Duration.ofDays(30)));
        assertThat(su.queryForObject("SELECT expires_at FROM phone_routes WHERE tenant_id = ? AND phone_hash = ?", Timestamp.class, older, hash)).as("other clinic's route").isNull();

        var router = new PhoneNumberRouter(app, tx, new InboundRouter(routes, null, clock));
        clock.advance(Duration.ofDays(29));
        var day29 = (InboundRouter.Routed) router.route("shared-pn", hash, null);
        assertThat(day29.tenantId()).as("the patient's most recent clinic, not a guess").isEqualTo(tenant);
        assertThat(inbox.recordInbound(day29.tenantId(), SHARED, patient, text(clock.instant())).threadId()).isEqualTo(thread);

        clock.advance(Duration.ofDays(2));
        var day31 = (InboundRouter.Routed) router.route("shared-pn", hash, null);
        assertThat(day31.tenantId()).as("past the window the moved clinic is no longer a candidate").isEqualTo(older);
        su.update("DELETE FROM phone_routes WHERE tenant_id = ?", older);
        assertThat(router.route("shared-pn", hash, null)).isInstanceOf(InboundRouter.NoRoute.class);
    }

    // ---------------------------------------------------------------- AC3 + AC4: one notice per recent patient, opted-out skipped

    @Test
    void ac3_eachPatientActiveIn90DaysGetsExactlyOneBulkNoticeEvenOnReRun() {
        UUID recent = patientThread(tenant, 10, true, false);
        UUID yesterday = patientThread(tenant, 1, true, false);
        thread(tenant, recent, UUID.randomUUID(), 5); // a second thread of the same patient: still one notice
        patientThread(tenant, 100, true, false);       // not active in 90 days

        UUID sender = activate(service.start(req()).senderAccountId());

        List<Map<String, Object>> notices = notices(tenant);
        assertThat(notices).extracting(n -> n.get("patient_ref")).containsExactlyInAnyOrder(recent, yesterday);
        assertThat(notices).allMatch(n -> "bulk".equals(n.get("priority")) && "queued".equals(n.get("status")) && sender.equals(n.get("sender_account_id")));
        assertThat(Lane.of("bulk")).isEqualTo(Lane.BULK);
        assertThat(su.queryForObject("SELECT switchover_notices FROM sender_accounts WHERE id = ?", Integer.class, sender)).isEqualTo(2);

        // a re-run or a retried transaction sends nothing twice
        var again = tx.execute(st -> {
            app.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
            app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return new SenderSwitchover(app).run(tenant, sender, clock.instant());
        });
        assertThat(again.notices()).isZero();
        assertThat(service.poll(sender)).isEqualTo("active");
        assertThat(notices(tenant)).hasSize(2);
    }

    @Test
    void ac4_optedOutAndNoConsentPatientsGetNoNotice() {
        UUID ok = patientThread(tenant, 3, true, false);
        patientThread(tenant, 3, true, true);   // STOP on the thread
        patientThread(tenant, 3, false, false); // messaging consent withdrawn
        thread(tenant, UUID.randomUUID(), SHARED, 3); // no consent record at all (counts as no consent)

        activate(service.start(req()).senderAccountId());

        assertThat(notices(tenant)).extracting(n -> n.get("patient_ref")).containsExactly(ok);
    }

    // ---------------------------------------------------------------- cross-tenant

    @Test
    void crossTenant_theSwitchTouchesOnlyThisClinicAndTheAppRoleSeesNoOtherClinicsRows() {
        UUID other = UUID.randomUUID();
        UUID otherSend = outbound(other, "queued", "+966507777777");
        patientThread(other, 2, true, false);
        byte[] hash = CRYPTO.hash("+966506666666");
        tx.executeWithoutResult(st -> new JdbcRouteStore(app).recordOutbound(other, SHARED, hash, clock.instant()));
        outbound(tenant, "queued", "+966505555555");

        activate(service.start(req()).senderAccountId());

        assertThat(su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, otherSend)).isEqualTo(SHARED);
        assertThat(notices(other)).isEmpty();
        assertThat(su.queryForObject("SELECT count(*) FROM phone_routes WHERE tenant_id = ? AND expires_at IS NOT NULL", Integer.class, other)).isZero();
        Integer visible = tx.execute(st -> {
            app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return app.queryForObject("SELECT count(*) FROM outbound_messages WHERE tenant_id = ?", Integer.class, other);
        });
        assertThat(visible).isZero();
        // and the claim refuses another clinic's message even for the right sender
        assertThat(new OutboundClaim(app, tx, CRYPTO, clock).claim(SHARED, new LaneScheduler.Item(otherSend, tenant, Lane.REMINDER, clock.instant(), clock.instant(), 0))).isNull();
    }

    // ---------------------------------------------------------------- helpers

    SenderOnboardingService.Request req() {
        String waba = String.valueOf(200000000000L + (long) (Math.random() * 899999999999L));
        return new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, phone, waba,
                List.of(new MetaGraph.Template("appointment_reminder", "en", "UTILITY", "Your visit is on {{1}}.")));
    }

    UUID activate(UUID sender) {
        meta.nameStatus = "APPROVED";
        assertThat(service.poll(sender)).isEqualTo("active");
        return sender;
    }

    UUID outbound(UUID t, String status, String to) {
        UUID id = UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, channel, sender_account_id, to_address_enc, to_hash, template_name, language, priority, status, not_before) "
                + "VALUES (?,?,'whatsapp',?,?,?,'appointment_reminder','en','reminder',?,?)", id, t, SHARED, CRYPTO.encrypt(to), CRYPTO.hash(to), status, Timestamp.from(clock.instant()));
        return id;
    }

    /** A patient's thread on the shared number, last inbound daysAgo; consent = messaging consent snapshot. */
    UUID patientThread(UUID t, int daysAgo, boolean consent, boolean optedOut) {
        UUID patient = UUID.randomUUID();
        UUID thread = thread(t, patient, SHARED, daysAgo);
        su.update("UPDATE inbox_threads SET opted_out = ? WHERE id = ?", optedOut, thread);
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'messaging',?,1)", t, patient, consent);
        return patient;
    }

    UUID thread(UUID t, UUID patient, UUID sender, int daysAgo) {
        UUID id = UUID.randomUUID();
        String p = "+96653" + (1000000 + (int) (Math.random() * 8999999));
        su.update("INSERT INTO inbox_threads (id, tenant_id, sender_account_id, phone_hash, phone_enc, patient_ref, last_inbound_at) VALUES (?,?,?,?,?,?,?)",
                id, t, sender, CRYPTO.hash(p), CRYPTO.encrypt(p), patient, Timestamp.from(clock.instant().minus(Duration.ofDays(daysAgo))));
        return id;
    }

    List<Map<String, Object>> notices(UUID t) {
        return su.queryForList("SELECT patient_ref, priority, status, sender_account_id, idempotency_key FROM outbound_messages WHERE tenant_id = ? AND template_name = ?",
                t, SenderSwitchover.NOTICE_TEMPLATE);
    }

    LaneScheduler.Item item(UUID id) {
        return new LaneScheduler.Item(id, tenant, Lane.REMINDER, clock.instant(), clock.instant(), 0);
    }

    InboxService inbox() {
        var props = new CommsConsumerProperties("sw", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        PatientDirectory dir = (t, p) -> List.of();
        return new InboxService(app, tx, CRYPTO, new StreamEventPublisher(valkey, props, tools.jackson.databind.json.JsonMapper.builder().build(), clock),
                new StaticListableBeanFactory(Map.of("dir", dir)).getBeanProvider(PatientDirectory.class), clock);
    }

    static InboxService.Inbound text(Instant at) {
        return new InboxService.Inbound("wamid." + UUID.randomUUID(), "text", "hello", null, null, null, at);
    }

    static void run(CountDownLatch go, List<Throwable> errors, Runnable r) {
        try {
            go.await();
            r.run();
        } catch (Throwable e) {
            errors.add(e);
        }
    }

    static void drain(Loop... loops) {
        for (int i = 0; i < 100_000 && java.util.Arrays.stream(loops).anyMatch(l -> l.sch.depth() > 0); i++) {
            for (Loop l : loops) {
                l.loop.tick();
            }
        }
    }

    /** The fake provider, recording which phone_number_id each message left from. */
    static class Recording implements Provider {
        final ProviderStub stub = new ProviderStub();
        final Map<UUID, List<String>> from = new ConcurrentHashMap<>();

        public SendResult send(OutboundRequest r) {
            from.computeIfAbsent(r.messageId(), k -> new CopyOnWriteArrayList<>()).add(r.phoneNumberId());
            return stub.send(r);
        }

        public PhoneStatus phoneStatus(String phoneNumberId) {
            return stub.phoneStatus(phoneNumberId);
        }
    }

    /** A SenderLoop for one sender whose requestOf is the atomic claim; outcomes land in outbound_messages under the item's tenant. */
    class Loop implements SenderLoop.Outcomes {
        final LaneScheduler sch = new LaneScheduler();
        final OutboundClaim claim = new OutboundClaim(app, tx, CRYPTO, clock);
        final JdbcOutcomeStore store = new JdbcOutcomeStore(app);
        final SenderLoop loop;

        Loop(UUID sender, Provider provider) {
            TokenBucket open = new TokenBucket(valkey) {
                @Override
                public boolean tryAcquire(UUID s, double perSecond, Instant now) {
                    return true; // rate limiting is COM-010's; this test is about who sends
                }
            };
            loop = new SenderLoop(sender, it -> claim.claim(sender, it), 1000, 3, sch, open, provider, this, id -> EnumSet.allOf(Lane.class), clock,
                    new SimpleMeterRegistry());
        }

        void finish(LaneScheduler.Item it, Provider.SendResult r) {
            sent(it, ((Provider.Accepted) r).providerMessageId(), clock.instant());
        }

        public void sent(LaneScheduler.Item it, String wamid, Instant at) {
            inTenant(it.tenantId(), () -> store.sent(it, wamid, at));
        }

        public void deadLettered(LaneScheduler.Item it, String code, Instant at) {
            inTenant(it.tenantId(), () -> store.deadLettered(it, code, at));
        }

        void inTenant(UUID t, Runnable r) {
            tx.executeWithoutResult(st -> {
                app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, t.toString());
                r.run();
            });
        }
    }
}
