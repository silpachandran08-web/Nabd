package com.nabd.comms.onboarding;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.inbox.InboxService;
import com.nabd.comms.inbox.PatientDirectory;
import com.nabd.comms.inbox.ReplyService;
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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S28 QA for COM-019 (independent of Com019SwitchoverDbTest): real Postgres with forced RLS as comms_app, fake provider, no Meta.
 * Each open defect is a @Disabled test that passes once fixed.
 */
class S28QaCom019SwitchoverTest {

    static final String DB = "comms_s28qa_com019";
    static final UUID SHARED = UUID.fromString("00000000-0000-4000-8000-0000000000ab");
    static final FieldCrypto CRYPTO = new FieldCrypto(new byte[32]);
    static JdbcTemplate app, su;
    static TransactionTemplate tx;
    static StringRedisTemplate valkey;
    static SenderTokenVault vault;
    StubMetaGraph meta;
    TestClock clock;
    SenderOnboardingService service;
    UUID tenant;
    String pnId;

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
        su.update("INSERT INTO sender_accounts (id, kind, provider, phone_number_id, access_token_ref, status, created_at) VALUES (?, 'SHARED', 'meta_cloud', 'qa-shared-pn', 'qa-shared-ref', 'active', now() - interval '1 day') ON CONFLICT DO NOTHING",
                SHARED);
    }

    @BeforeEach
    void perTest() {
        meta = new StubMetaGraph();
        clock = new TestClock(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        service = new SenderOnboardingService(app, tx, meta, vault, new SenderActivatedEvents(valkey, new ObjectMapper(), clock, "in"), clock, "in");
        tenant = UUID.randomUUID();
        pnId = String.valueOf(300000000000L + (long) (Math.random() * 599999999999L));
    }

    // ---------------------------------------------------------------- AC1

    @Test
    void ac1_500RemindersIncludingNullSenderRowsGoOnceFromTheNewNumber_inFlightAndFreeTextStayOnShared() {
        UUID other = UUID.randomUUID();
        List<UUID> reminders = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            reminders.add(outbound(tenant, i % 5 == 0 ? null : SHARED, "scheduled", "+96655" + (1000000 + i), null));
        }
        UUID inFlight = outbound(tenant, SHARED, "queued", "+966559999990", null);
        UUID freeText = outbound(tenant, SHARED, "queued", "+966559999991", CRYPTO.encrypt("see you soon"));
        UUID otherNull = outbound(other, null, "scheduled", "+966559999992", null);
        var rec = new Recording();
        var shared = new Loop(SHARED, rec);
        UUID sender = service.start(req()).senderAccountId();

        Provider.OutboundRequest claimed = shared.claim.claim(SHARED, item(inFlight));
        assertThat(claimed).isNotNull();
        activate(sender);
        assertThat(sender(inFlight)).as("claimed ('sending') at the switch stays on the shared number").isEqualTo(SHARED);
        assertThat(sender(freeText)).as("free text stays on the number the patient wrote to").isEqualTo(SHARED);
        assertThat(sender(otherNull)).as("another clinic's NULL-sender row is not taken").isNull();
        assertThat(su.queryForObject("SELECT count(*) FROM outbound_messages WHERE tenant_id = ? AND status = 'scheduled' AND sender_account_id = ?", Integer.class,
                tenant, sender)).isEqualTo(500);
        assertThat(new OutboundClaim(app, tx, CRYPTO, clock).claim(sender, item(inFlight))).as("new number cannot take the claimed send").isNull();
        shared.sent(item(inFlight), ((Provider.Accepted) rec.send(claimed)).providerMessageId(), clock.instant());

        su.update("UPDATE outbound_messages SET status = 'queued' WHERE tenant_id = ? AND status = 'scheduled'", tenant);
        var own = new Loop(sender, rec);
        for (UUID id : reminders) { // worst case: both loops hold every id
            shared.sch.add(item(id));
            own.sch.add(item(id));
        }
        shared.sch.add(item(freeText));
        own.sch.add(item(freeText));
        drain(shared, own);

        assertThat(rec.from).hasSize(502);
        assertThat(rec.from.values()).allMatch(l -> l.size() == 1);
        assertThat(reminders).allMatch(id -> rec.from.get(id).equals(List.of(pnId)));
        assertThat(rec.from.get(inFlight)).containsExactly("qa-shared-pn");
        assertThat(rec.from.get(freeText)).containsExactly("qa-shared-pn");
        assertThat(rec.stub.duplicates()).isZero();
    }

    // ---------------------------------------------------------------- AC2

    @Test
    void ac2_lateReplyOnSharedNumberLandsInTheSameThreadUntilDay30_thenNoRoute() {
        String patient = "+966566" + (100000 + (int) (Math.random() * 899999));
        byte[] hash = CRYPTO.hash(patient);
        var routes = new JdbcRouteStore(app);
        tx.executeWithoutResult(st -> routes.recordOutbound(tenant, SHARED, hash, clock.instant().minus(Duration.ofDays(1))));
        var inbox = inbox();
        UUID thread = inbox.recordInbound(tenant, SHARED, patient, text(clock.instant().minus(Duration.ofHours(20)))).threadId();
        activate(service.start(req()).senderAccountId());

        var router = new PhoneNumberRouter(app, tx, new InboundRouter(routes, null, clock));
        clock.advance(Duration.ofDays(30).minusMinutes(1));
        var late = router.route("qa-shared-pn", hash, null);
        assertThat(late).isInstanceOf(InboundRouter.Routed.class);
        assertThat(((InboundRouter.Routed) late).tenantId()).isEqualTo(tenant);
        assertThat(inbox.recordInbound(tenant, SHARED, patient, text(clock.instant())).threadId()).isEqualTo(thread);

        clock.advance(Duration.ofMinutes(2));
        assertThat(router.route("qa-shared-pn", hash, null)).as("day 30 passed, no other clinic: nothing routed").isInstanceOf(InboundRouter.NoRoute.class);
    }

    // ---------------------------------------------------------------- AC3

    @Test
    void ac3_oneNoticePerActivePatient_concurrentAndRepeatedPollsAddNone() throws Exception {
        UUID a = patientThread(tenant, 1, true, false);
        UUID b = patientThread(tenant, 89, true, false);
        thread(tenant, a, 40);                     // second thread (another phone) of patient a
        thread(tenant, a, 2);                      // third
        patientThread(tenant, 91, true, false);    // outside 90 days
        UUID sender = service.start(req()).senderAccountId();
        meta.nameStatus = "APPROVED";

        var go = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        Runnable poll = () -> {
            try {
                go.await();
                service.poll(sender);
            } catch (Throwable e) {
                errors.add(e);
            }
        };
        Thread t1 = new Thread(poll), t2 = new Thread(poll);
        t1.start();
        t2.start();
        go.countDown();
        t1.join();
        t2.join();
        assertThat(errors).isEmpty();
        assertThat(service.poll(sender)).isEqualTo("active");
        tx.executeWithoutResult(st -> { // a retried switch-over
            app.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
            app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            assertThat(new SenderSwitchover(app).run(tenant, sender, clock.instant()).notices()).isZero();
        });

        assertThat(notices(tenant)).extracting(n -> n.get("patient_ref")).containsExactlyInAnyOrder(a, b);
        assertThat(notices(tenant)).allMatch(n -> "bulk".equals(n.get("priority")) && sender.equals(n.get("sender_account_id")));
        assertThat(su.queryForObject("SELECT switchover_notices FROM sender_accounts WHERE id = ?", Integer.class, sender)).isEqualTo(2);
    }

    // ---------------------------------------------------------------- AC4

    @Test
    void ac4_optedOutAndUnconsentedPatientsAreSkipped() {
        UUID ok = patientThread(tenant, 5, true, false);
        patientThread(tenant, 5, true, true);
        patientThread(tenant, 5, false, false);
        activate(service.start(req()).senderAccountId());
        assertThat(notices(tenant)).extracting(n -> n.get("patient_ref")).containsExactly(ok);
    }

    // ---------------------------------------------------------------- restricted, rollback, PHI in logs, cross-tenant

    @Test
    void restricted_leavesSendsRoutesAndNoticesUntouched() {
        UUID send = outbound(tenant, SHARED, "scheduled", "+966571111111", null);
        patientThread(tenant, 3, true, false);
        byte[] hash = CRYPTO.hash("+966571111112");
        tx.executeWithoutResult(st -> new JdbcRouteStore(app).recordOutbound(tenant, SHARED, hash, clock.instant()));
        UUID sender = service.start(req()).senderAccountId();
        meta.nameStatus = "DECLINED";
        assertThat(service.poll(sender)).isEqualTo("restricted");

        assertThat(sender(send)).isEqualTo(SHARED);
        assertThat(notices(tenant)).isEmpty();
        assertThat(su.queryForObject("SELECT count(*) FROM phone_routes WHERE tenant_id = ? AND expires_at IS NOT NULL", Integer.class, tenant)).isZero();
        assertThat(su.queryForObject("SELECT switched_over_at FROM sender_accounts WHERE id = ?", Timestamp.class, sender)).isNull();
    }

    @Test
    void aFailedSwitchoverRollsBackTheActivation_jobRetriesIt_andNoPhiIsLogged() {
        String patientPhone = "+966579876543";
        UUID send = outbound(tenant, SHARED, "scheduled", "+966571234567", null);
        UUID p = UUID.randomUUID();
        UUID th = UUID.randomUUID();
        su.update("INSERT INTO inbox_threads (id, tenant_id, sender_account_id, phone_hash, phone_enc, patient_ref, last_inbound_at) VALUES (?,?,?,?,?,?,?)",
                th, tenant, SHARED, CRYPTO.hash(patientPhone), CRYPTO.encrypt(patientPhone), p, Timestamp.from(clock.instant().minus(Duration.ofDays(1))));
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'messaging',true,1)", tenant, p);
        UUID sender = service.start(req()).senderAccountId();
        meta.nameStatus = "APPROVED";
        su.execute("CREATE OR REPLACE FUNCTION qa_com019_fail() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.template_name = 'clinic_new_number' AND NEW.tenant_id = '" + tenant + "' THEN RAISE EXCEPTION 'qa: notice insert fails'; END IF; RETURN NEW; END $$");
        su.execute("CREATE TRIGGER qa_com019_fail BEFORE INSERT ON outbound_messages FOR EACH ROW EXECUTE FUNCTION qa_com019_fail()");
        var root = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        root.addAppender(logs);
        try {
            assertThatThrownBy(() -> service.poll(sender)).isInstanceOf(RuntimeException.class);
            new SenderOnboardingJob(service).tick(); // the job swallows it per sender and logs
            assertThat(su.queryForObject("SELECT status FROM sender_accounts WHERE id = ?", String.class, sender)).as("activation rolled back").isEqualTo("verifying");
            assertThat(sender(send)).isEqualTo(SHARED);
            assertThat(su.queryForObject("SELECT switched_over_at FROM sender_accounts WHERE id = ?", Timestamp.class, sender)).isNull();
        } finally {
            su.execute("DROP TRIGGER IF EXISTS qa_com019_fail ON outbound_messages");
            root.detachAppender(logs);
        }
        assertThat(service.poll(sender)).isEqualTo("active");
        assertThat(sender(send)).isEqualTo(sender);
        assertThat(notices(tenant)).hasSize(1);

        String all = String.join("\n", logs.list.stream().map(e -> e.getFormattedMessage() + " " + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage())).toList());
        assertThat(logs.list).as("the failed tick was logged").isNotEmpty();
        for (String phi : List.of("966579876543", "9876543", "966571234567", "90000 00000", "Test Clinic", "hello")) {
            assertThat(all).as("no PHI in logs").doesNotContain(phi);
        }
    }

    @Test
    void crossTenant_otherClinicsSendsRoutesAndThreadsUntouched() {
        UUID other = UUID.randomUUID();
        UUID otherShared = outbound(other, SHARED, "scheduled", "+966581111111", null);
        UUID otherNull = outbound(other, null, "queued", "+966581111112", null);
        UUID otherPatient = patientThread(other, 2, true, false);
        byte[] hash = CRYPTO.hash("+966581111113");
        tx.executeWithoutResult(st -> new JdbcRouteStore(app).recordOutbound(other, SHARED, hash, clock.instant()));
        tx.executeWithoutResult(st -> new JdbcRouteStore(app).recordOutbound(tenant, SHARED, hash, clock.instant().minusSeconds(60)));
        UUID mine = patientThread(tenant, 2, true, false);

        activate(service.start(req()).senderAccountId());

        assertThat(sender(otherShared)).isEqualTo(SHARED);
        assertThat(sender(otherNull)).isNull();
        assertThat(notices(other)).isEmpty();
        assertThat(notices(tenant)).extracting(n -> n.get("patient_ref")).containsExactly(mine).doesNotContain(otherPatient);
        assertThat(su.queryForObject("SELECT expires_at FROM phone_routes WHERE tenant_id = ? AND phone_hash = ?", Timestamp.class, other, hash)).isNull();
        assertThat(su.queryForObject("SELECT expires_at FROM phone_routes WHERE tenant_id = ? AND phone_hash = ?", Timestamp.class, tenant, hash)).isNotNull();
        assertThat(su.queryForObject("SELECT count(*) FROM inbox_threads WHERE tenant_id = ? AND sender_account_id <> ?", Integer.class, other, SHARED)).isZero();
    }

    // ---------------------------------------------------------------- open defects

    @Test
    @Disabled("COM-019-D1 open: after the switch a template reply in the clinic's existing thread still names the shared sender (ReplyService.enqueue uses inbox_threads.sender_account_id, SenderSwitchover never moves it)")
    void d1_theNextTemplateReplyInAnExistingThreadUsesTheNewSender() {
        UUID p = patientThread(tenant, 1, true, false);
        UUID thread = su.queryForObject("SELECT id FROM inbox_threads WHERE tenant_id = ? AND patient_ref = ?", UUID.class, tenant, p);
        UUID tpl = UUID.randomUUID();
        su.update("INSERT INTO whatsapp_templates (id, tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?,?,'slot_back',?,'en','UTILITY','h','Hello {{1}}',1,'approved')",
                tpl, tenant, "m_" + tpl);
        UUID sender = activate(service.start(req()).senderAccountId());

        var sent = new ReplyService(app, tx, CRYPTO, clock).sendTemplate(tenant, thread, UUID.randomUUID(), tpl, List.of("Asha"), null);

        assertThat(sender(sent.messageId())).as("next outbound uses the new sender").isEqualTo(sender);
    }

    @Test
    @Disabled("COM-019-D2 open: past day 30 a reply meant for the moved clinic falls through to another clinic's older, window-closed route on the shared number (InboundRouter.route filters expired routes before the recency pick)")
    void d2_afterDay30AReplyToTheMovedClinicIsNotHandedToAnotherClinic() {
        byte[] hash = CRYPTO.hash("+966591111111");
        UUID older = UUID.randomUUID();
        var routes = new JdbcRouteStore(app);
        tx.executeWithoutResult(st -> routes.recordOutbound(older, SHARED, hash, clock.instant().minus(Duration.ofDays(200))));
        tx.executeWithoutResult(st -> routes.recordOutbound(tenant, SHARED, hash, clock.instant().minus(Duration.ofDays(1))));
        activate(service.start(req()).senderAccountId());
        clock.advance(Duration.ofDays(31));

        var d = new PhoneNumberRouter(app, tx, new InboundRouter(routes, null, clock)).route("qa-shared-pn", hash, null);

        assertThat(d).as("the patient last heard from the moved clinic; a clinic from 200 days ago must not get the text")
                .isNotEqualTo(new InboundRouter.Routed(older, "recent"));
    }

    @Test
    @Disabled("COM-019-D3 open: a shared-number route first recorded after the switch (e.g. the in-flight send or a free-text reply) gets expires_at NULL and never expires (JdbcRouteStore.recordOutbound / SenderSwitchover.run)")
    void d3_aSharedRouteRecordedAfterTheSwitchAlsoEndsAtDay30() {
        byte[] hash = CRYPTO.hash("+966592222222");
        activate(service.start(req()).senderAccountId());
        var routes = new JdbcRouteStore(app);
        tx.executeWithoutResult(st -> routes.recordOutbound(tenant, SHARED, hash, clock.instant().plusSeconds(5)));
        clock.advance(Duration.ofDays(31));

        assertThat(new PhoneNumberRouter(app, tx, new InboundRouter(routes, null, clock)).route("qa-shared-pn", hash, null))
                .isInstanceOf(InboundRouter.NoRoute.class);
    }

    // ---------------------------------------------------------------- helpers

    SenderOnboardingService.Request req() {
        String waba = String.valueOf(400000000000L + (long) (Math.random() * 499999999999L));
        return new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, pnId, waba,
                List.of(new MetaGraph.Template("appointment_reminder", "en", "UTILITY", "Your visit is on {{1}}.")));
    }

    UUID activate(UUID sender) {
        meta.nameStatus = "APPROVED";
        assertThat(service.poll(sender)).isEqualTo("active");
        return sender;
    }

    UUID sender(UUID messageId) {
        return su.queryForObject("SELECT sender_account_id FROM outbound_messages WHERE id = ?", UUID.class, messageId);
    }

    UUID outbound(UUID t, UUID sender, String status, String to, byte[] freeText) {
        UUID id = UUID.randomUUID();
        su.update("INSERT INTO outbound_messages (id, tenant_id, channel, sender_account_id, to_address_enc, to_hash, template_name, language, priority, status, not_before, free_text_enc) "
                + "VALUES (?,?,'whatsapp',?,?,?,'appointment_reminder','en','reminder',?,?,?)", id, t, sender, CRYPTO.encrypt(to), CRYPTO.hash(to), status,
                Timestamp.from(clock.instant()), freeText);
        return id;
    }

    UUID patientThread(UUID t, int daysAgo, boolean consent, boolean optedOut) {
        UUID patient = UUID.randomUUID();
        UUID thread = thread(t, patient, daysAgo);
        su.update("UPDATE inbox_threads SET opted_out = ? WHERE id = ?", optedOut, thread);
        su.update("INSERT INTO channel_consent_snapshot (tenant_id, patient_ref, purpose, granted, version) VALUES (?,?,'messaging',?,1)", t, patient, consent);
        return patient;
    }

    UUID thread(UUID t, UUID patient, int daysAgo) {
        UUID id = UUID.randomUUID();
        String p = "+96654" + (1000000 + (int) (Math.random() * 8999999));
        su.update("INSERT INTO inbox_threads (id, tenant_id, sender_account_id, phone_hash, phone_enc, patient_ref, last_inbound_at) VALUES (?,?,?,?,?,?,?)",
                id, t, SHARED, CRYPTO.hash(p), CRYPTO.encrypt(p), patient, Timestamp.from(clock.instant().minus(Duration.ofDays(daysAgo))));
        return id;
    }

    List<Map<String, Object>> notices(UUID t) {
        return su.queryForList("SELECT patient_ref, priority, status, sender_account_id FROM outbound_messages WHERE tenant_id = ? AND template_name = ?",
                t, SenderSwitchover.NOTICE_TEMPLATE);
    }

    LaneScheduler.Item item(UUID id) {
        return new LaneScheduler.Item(id, tenant, Lane.REMINDER, clock.instant(), clock.instant(), 0);
    }

    InboxService inbox() {
        var props = new CommsConsumerProperties("qa19", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        PatientDirectory dir = (t, p) -> List.of();
        return new InboxService(app, tx, CRYPTO, new StreamEventPublisher(valkey, props, tools.jackson.databind.json.JsonMapper.builder().build(), clock),
                new StaticListableBeanFactory(Map.of("dir", dir)).getBeanProvider(PatientDirectory.class), clock);
    }

    static InboxService.Inbound text(Instant at) {
        return new InboxService.Inbound("wamid." + UUID.randomUUID(), "text", "hello", null, null, null, at);
    }

    static void drain(Loop... loops) {
        for (int i = 0; i < 100_000 && java.util.Arrays.stream(loops).anyMatch(l -> l.sch.depth() > 0); i++) {
            for (Loop l : loops) {
                l.loop.tick();
            }
        }
    }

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

    class Loop implements SenderLoop.Outcomes {
        final LaneScheduler sch = new LaneScheduler();
        final OutboundClaim claim = new OutboundClaim(app, tx, CRYPTO, clock);
        final JdbcOutcomeStore store = new JdbcOutcomeStore(app);
        final SenderLoop loop;

        Loop(UUID sender, Provider provider) {
            TokenBucket open = new TokenBucket(valkey) {
                @Override
                public boolean tryAcquire(UUID s, double perSecond, Instant now) {
                    return true;
                }
            };
            loop = new SenderLoop(sender, it -> claim.claim(sender, it), 1000, 3, sch, open, provider, this, id -> EnumSet.allOf(Lane.class), clock,
                    new SimpleMeterRegistry());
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
