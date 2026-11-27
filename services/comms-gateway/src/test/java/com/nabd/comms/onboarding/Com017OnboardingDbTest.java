package com.nabd.comms.onboarding;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.onboarding.SenderOnboardingService.OnboardingException;
import com.nabd.comms.sender.InboundRouter;
import com.nabd.comms.sender.PhoneNumberRouter;
import com.nabd.comms.sender.RouteStore;
import com.nabd.comms.sender.SenderSelector;
import com.nabd.comms.testkit.Infra;
import com.nabd.comms.testkit.TestClock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-017 against a real Postgres (V43/V44, forced RLS as comms_app) and the Valkey stand-in, with the Meta Graph API stubbed. Nothing here talks to Meta. */
class Com017OnboardingDbTest {

    static final String DB = "comms_onboarding";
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
    String waba;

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
        vault = new SenderTokenVault(app, tx, new FieldCrypto(new byte[32]));
        su.update("INSERT INTO sender_accounts (id, kind, provider, phone_number_id, access_token_ref, status, created_at) VALUES (?, 'SHARED', 'meta_cloud', 'shared-pn', 'shared-ref', 'active', now() - interval '1 day') ON CONFLICT DO NOTHING",
                UUID.fromString("00000000-0000-4000-8000-0000000000aa"));
    }

    @BeforeEach
    void perTest() {
        meta = new StubMetaGraph();
        clock = new TestClock(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        service = new SenderOnboardingService(app, tx, meta, vault, new SenderActivatedEvents(valkey, JSON, clock, "in"), clock, "in");
        tenant = UUID.randomUUID();
        phone = String.valueOf(100000000000L + (long) (Math.random() * 899999999999L));
        waba = String.valueOf(200000000000L + (long) (Math.random() * 899999999999L));
    }

    List<MetaGraph.Template> templates() {
        return List.of(new MetaGraph.Template("appointment_reminder", "en", "UTILITY", "Your visit is on {{1}}."),
                new MetaGraph.Template("visit_followup", "en", "UTILITY", "How are you feeling after {{1}}?"));
    }

    SenderOnboardingService.Request req() {
        return new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, phone, waba, templates());
    }

    String status(UUID id) {
        return su.queryForObject("SELECT status FROM sender_accounts WHERE id = ?", String.class, id);
    }

    @Test
    void ac1_finishedSignupGivesAVerifyingTenantSenderWithWebhooksAndTemplates() {
        var r = service.start(req());

        assertThat(r.status()).isEqualTo("verifying");
        Map<String, Object> row = su.queryForMap("SELECT * FROM sender_accounts WHERE id = ?", r.senderAccountId());
        assertThat(row.get("kind")).isEqualTo("TENANT");
        assertThat(row.get("tenant_id")).isEqualTo(tenant);
        assertThat(row.get("onboarding_step")).isEqualTo("templates_submitted");
        assertThat(row.get("templates_submitted")).isEqualTo(2);
        assertThat(((java.sql.Timestamp) row.get("onboarding_started_at"))).isNotNull();
        assertThat(meta.calls).contains("exchange", "register", "subscribe:" + waba, "template:appointment_reminder", "template:visit_followup");
        assertThat(meta.templatesCreated).hasSize(2);
        assertThat(meta.tokensSeen).containsOnly(StubMetaGraph.TOKEN); // every Graph call used the clinic's token
    }

    @Test
    void ac2_tokenCodeAndPinAreOnlyEverInTheSealedVault() {
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.addAppender(logs);
        try {
            meta.registerFailures = 1; // a failed step logs a warning: it must not carry a secret either
            var r = service.start(req());
            service.advance(r.senderAccountId());
            String response = JSON.writeValueAsString(r) + JSON.writeValueAsString(service.views(tenant));

            String pin = meta.pinsSeen.get(0);
            for (String secret : List.of(StubMetaGraph.TOKEN, StubMetaGraph.CODE, pin)) {
                assertThat(response).doesNotContain(secret);
                for (ILoggingEvent e : logs.list) {
                    assertThat(e.getFormattedMessage()).doesNotContain(secret);
                    if (e.getThrowableProxy() != null) assertThat(e.getThrowableProxy().getMessage()).doesNotContain(secret);
                }
                // no plaintext in any text column of the onboarding tables, nor in the sealed bytes
                assertThat(su.queryForObject("SELECT count(*) FROM sender_accounts s WHERE s::text LIKE ?", Integer.class, "%" + secret + "%")).isZero();
                assertThat(su.queryForObject("SELECT count(*) FROM sender_template_submissions s WHERE s::text LIKE ?", Integer.class, "%" + secret + "%")).isZero();
                assertThat(su.queryForObject("SELECT count(*) FROM sender_secrets WHERE position(convert_to(?, 'UTF8') in sealed) > 0", Integer.class, secret)).isZero();
            }
            assertThat(su.queryForObject("SELECT access_token_ref FROM sender_accounts WHERE id = ?", String.class, r.senderAccountId()))
                    .isEqualTo("comms/sender/" + r.senderAccountId() + "/token");
            assertThat(vault.get("comms/sender/" + r.senderAccountId() + "/token")).isEqualTo(StubMetaGraph.TOKEN); // it IS recoverable, by the service only
        } finally {
            root.detachAppender(logs);
        }
    }

    @Test
    void ac2_aClinicAndAnyoneWithoutTheAdminSwitchCannotReadASealedToken() {
        var r = service.start(req());
        Integer visible = tx.execute(st -> {
            app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return app.queryForObject("SELECT count(*) FROM sender_secrets", Integer.class);
        });
        assertThat(visible).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM sender_secrets WHERE sender_account_id = ?", Integer.class, r.senderAccountId())).isEqualTo(2); // token + pin
    }

    @Test
    void anotherClinicSeesNothingOfThisOne() {
        service.start(req());
        assertThat(service.views(UUID.randomUUID())).isEmpty();
        assertThat(service.views(tenant)).hasSize(1);
    }

    @Test
    void replayOfTheSameSignupIsTheSameSenderAndExchangesNothingTwice() {
        var first = service.start(req());
        var again = service.start(req());
        assertThat(again.senderAccountId()).isEqualTo(first.senderAccountId());
        assertThat(meta.calls.stream().filter("exchange"::equals).count()).isEqualTo(1);
    }

    @Test
    void aSecondNumberForTheSameClinicOrTheSameNumberForAnotherClinicIsSenderExists() {
        service.start(req());
        var other = new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, phone + "1", waba, templates());
        assertThatThrownBy(() -> service.start(other)).isInstanceOf(OnboardingException.class).hasMessage("SENDER_EXISTS");
        var theft = new SenderOnboardingService.Request(UUID.randomUUID(), StubMetaGraph.CODE, phone, waba, templates());
        assertThatThrownBy(() -> service.start(theft)).isInstanceOf(OnboardingException.class).hasMessage("SENDER_EXISTS");
        assertThat(su.queryForObject("SELECT count(*) FROM sender_accounts WHERE phone_number_id = ?", Integer.class, phone)).isEqualTo(1);
    }

    @Test
    void aBadOrUnreachableMetaLeavesNoRowAndNoSecretBehind() {
        var bad = new SenderOnboardingService.Request(tenant, "wrong-code", phone, waba, templates());
        assertThatThrownBy(() -> service.start(bad)).hasMessage("META_CODE_INVALID");
        meta.exchangeDown = true;
        assertThatThrownBy(() -> service.start(req())).hasMessage("META_UNAVAILABLE");
        assertThat(su.queryForObject("SELECT count(*) FROM sender_accounts WHERE tenant_id = ?", Integer.class, tenant)).isZero();
        meta.exchangeDown = false;
        assertThat(service.start(req()).status()).isEqualTo("verifying"); // and the clinic may simply try again
    }

    @Test
    void invalidInputIsRefusedBeforeAnythingIsExchanged() {
        for (var bad : List.of(new SenderOnboardingService.Request(tenant, "", phone, waba, templates()),
                new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, "12ab", waba, templates()),
                new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, phone, "../x", templates()),
                new SenderOnboardingService.Request(tenant, StubMetaGraph.CODE, phone, waba, List.of(new MetaGraph.Template("Bad Name", "en", "UTILITY", "x"))))) {
            assertThatThrownBy(() -> service.start(bad)).hasMessage("INVALID_REQUEST");
        }
        assertThat(meta.calls).isEmpty();
    }

    @Test
    void aTransientFailureLeavesItPendingAndTheNextTickFinishesIt() {
        meta.registerFailures = 1;
        var r = service.start(req());
        assertThat(r.status()).isEqualTo("pending");
        assertThat(service.work()).contains(r.senderAccountId());
        assertThat(service.advance(r.senderAccountId())).isEqualTo("verifying");
        assertThat(meta.pinsSeen).hasSize(2).containsOnly(meta.pinsSeen.get(0)); // the retry re-registers with the same PIN
        assertThat(meta.templatesCreated).hasSize(2); // not submitted twice
    }

    @Test
    void oneRefusedTemplateDoesNotBlockTheSender() {
        meta.permanentTemplateFailures.put("visit_followup", 400);
        var r = service.start(req());
        assertThat(r.status()).isEqualTo("verifying");
        assertThat(su.queryForObject("SELECT templates_submitted FROM sender_accounts WHERE id = ?", Integer.class, r.senderAccountId())).isEqualTo(1);
        assertThat(su.queryForObject("SELECT status FROM sender_template_submissions WHERE sender_account_id = ? AND name = 'visit_followup'", String.class, r.senderAccountId())).isEqualTo("failed");
    }

    @Test
    void ac4_theClinicSenderIsUsedOnlyOnceActiveAndTheSharedOneUntilThen() {
        var shared = new SenderSelector(app, tx);
        var r = service.start(req());
        assertThat(shared.forTenant(tenant).orElseThrow().kind()).isEqualTo("SHARED"); // verifying: still the shared number

        meta.nameStatus = "PENDING_REVIEW";
        assertThat(service.poll(r.senderAccountId())).isEqualTo("verifying");
        assertThat(shared.forTenant(tenant).orElseThrow().kind()).isEqualTo("SHARED");

        meta.nameStatus = "APPROVED";
        assertThat(service.poll(r.senderAccountId())).isEqualTo("active");
        var own = shared.forTenant(tenant).orElseThrow();
        assertThat(own.kind()).isEqualTo("TENANT");
        assertThat(own.senderAccountId()).isEqualTo(r.senderAccountId());
        assertThat(shared.forTenant(UUID.randomUUID()).orElseThrow().kind()).isEqualTo("SHARED"); // another clinic is unaffected
    }

    @Test
    void activationPublishesTheEventOnceAndADeclinedNameRestrictsInstead() {
        var r = service.start(req());
        meta.nameStatus = "APPROVED";
        service.poll(r.senderAccountId());
        service.poll(r.senderAccountId());
        service.publishActivated();
        List<JsonNode> events = published(r.senderAccountId());
        assertThat(events).hasSize(1);
        JsonNode ce = events.get(0);
        assertThat(ce.path("type").asString()).isEqualTo("comms.sender.activated.v1");
        assertThat(ce.path("tenantid").asString()).isEqualTo(tenant.toString());
        assertThat(ce.path("data").path("senderAccountId").asString()).isEqualTo(r.senderAccountId().toString());
        assertThat(ce.path("data").has("at")).isTrue();
        assertThat(su.queryForObject("SELECT activated_published_at FROM sender_accounts WHERE id = ?", java.sql.Timestamp.class, r.senderAccountId())).isNotNull();

        UUID t2 = UUID.randomUUID();
        String p2 = phone + "9";
        var declined = service.start(new SenderOnboardingService.Request(t2, StubMetaGraph.CODE, p2, waba, List.of()));
        meta.nameStatus = "DECLINED";
        assertThat(service.poll(declined.senderAccountId())).isEqualTo("restricted");
        assertThat(published(declined.senderAccountId())).isEmpty();
    }

    @Test
    void ac3_aWebhookOnTheClinicsNumberRoutesToThatClinicWithoutTheSharedHeuristics() {
        var r = service.start(req());
        RouteStore noHeuristics = new RouteStore() {
            public void recordOutbound(UUID t, UUID s, byte[] p, Instant at) { throw new AssertionError("heuristics must not run"); }
            public List<Route> candidates(UUID s, byte[] p) { throw new AssertionError("heuristics must not run"); }
        };
        var inbound = new InboundRouter(noHeuristics, null, clock);
        var router = new PhoneNumberRouter(app, tx, inbound);

        var d = (InboundRouter.Routed) router.route(phone, new byte[] {1}, null);
        assertThat(d.tenantId()).isEqualTo(tenant);
        assertThat(d.routing()).isEqualTo("sender");
        assertThat(router.route("999999999999", new byte[] {1}, null)).isInstanceOf(InboundRouter.NoRoute.class); // unknown number

        // a number that was disabled routes nowhere
        su.update("UPDATE sender_accounts SET status = 'disabled' WHERE id = ?", r.senderAccountId());
        assertThat(router.route(phone, new byte[] {1}, null)).isInstanceOf(InboundRouter.NoRoute.class);
    }

    @Test
    void ac3_theSharedNumberStillUsesTheHeuristics() {
        boolean[] asked = {false};
        RouteStore store = new RouteStore() {
            public void recordOutbound(UUID t, UUID s, byte[] p, Instant at) {}
            public List<Route> candidates(UUID s, byte[] p) { asked[0] = true; return List.of(new Route(tenant, clock.instant(), clock.instant().plus(Duration.ofHours(1)))); }
        };
        var router = new PhoneNumberRouter(app, tx, new InboundRouter(store, null, clock));
        var d = (InboundRouter.Routed) router.route("shared-pn", new byte[] {2}, null);
        assertThat(asked[0]).isTrue();
        assertThat(d.routing()).isEqualTo("recent");
    }

    @Test
    void rotationReplacesTheTokenInPlace() {
        var r = service.start(req());
        service.rotateToken(r.senderAccountId(), "EAAB-rotated-token-not-real-0002");
        assertThat(vault.get("comms/sender/" + r.senderAccountId() + "/token")).isEqualTo("EAAB-rotated-token-not-real-0002");
        assertThat(su.queryForObject("SELECT count(*) FROM sender_secrets WHERE ref = ? AND rotated_at IS NOT NULL", Integer.class, "comms/sender/" + r.senderAccountId() + "/token")).isEqualTo(1);
    }

    List<JsonNode> published(UUID sender) {
        List<JsonNode> out = new ArrayList<>();
        for (var rec : valkey.opsForStream().range("ev:in:comms", Range.unbounded())) {
            String raw = String.valueOf(rec.getValue().get("ce"));
            if (!raw.startsWith("{")) continue;
            JsonNode ce = JSON.readTree(raw);
            if (ce.path("subject").asString().equals(sender.toString())) out.add(ce);
        }
        return out;
    }
}
