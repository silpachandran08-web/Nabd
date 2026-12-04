package com.nabd.comms.send;

import com.nabd.comms.consumer.CommsConsumerProperties;
import com.nabd.comms.consumer.CommsEventHandler;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.schedule.ScheduledSendStore;
import com.nabd.comms.schedule.ValkeyDueIndex;
import com.nabd.comms.testkit.Infra;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** COM-008: the gateway takes a WhatsApp request from Core only when Core says the tenant is switched to it, and only once. */
class NotificationIntakeTest {

    static final FieldCrypto CRYPTO = new FieldCrypto(new byte[32]);
    static JdbcTemplate app, su;
    static TransactionTemplate tx;
    static ScheduledSendStore store;
    static final Instant NOW = Instant.parse("2026-12-01T08:00:00Z");

    @BeforeAll
    static void start() {
        String db = "intake_" + UUID.randomUUID().toString().replace("-", "");
        Infra.freshComms(db);
        su = Infra.superuser(db);
        var ds = Infra.appDataSource(db);
        app = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var cf = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", Infra.redisPort()));
        cf.afterPropertiesSet();
        var props = new CommsConsumerProperties("intake", new CommsConsumerProperties.Consumer(true, 50, 5, 60000));
        store = new ScheduledSendStore(app, tx, new ValkeyDueIndex(new StringRedisTemplate(cf), props));
    }

    NotificationIntake intake(NotificationIntake.Core core) {
        return new NotificationIntake(core, store, app, CRYPTO, JsonMapper.builder().build(), Clock.fixed(NOW, java.time.ZoneOffset.UTC));
    }

    NotificationIntake.Claim claim(boolean remote) {
        return new NotificationIntake.Claim(remote, "appointment_reminder", "ar", List.of("Dr A", "10:30"), "+966 50 111 1111", UUID.randomUUID(), null, null);
    }

    CommsEventHandler.Event event(UUID tenant, UUID request, String policy) {
        return new CommsEventHandler.Event("e-" + UUID.randomUUID(), "comms.notification.requested.v1", tenant,
                "{\"requestId\":\"" + request + "\",\"purpose\":\"reminder\",\"priority\":\"REMINDER\",\"channelPolicy\":\"" + policy + "\"}");
    }

    int rows(UUID request) {
        return su.queryForObject("SELECT count(*) FROM outbound_messages WHERE request_id = ?", Integer.class, request);
    }

    @Test
    void aSwitchedTenantsRequestBecomesOneScheduledRowWithItsRecipientParamsAndPatient() {
        UUID t = UUID.randomUUID(), r = UUID.randomUUID();
        var c = claim(true);
        var h = intake(id -> Optional.of(c));

        tx.executeWithoutResult(s -> h.handle(event(t, r, "WHATSAPP_THEN_SMS")));
        tx.executeWithoutResult(s -> h.handle(event(t, r, "WHATSAPP_THEN_SMS"))); // redelivery

        assertThat(rows(r)).isEqualTo(1);
        var row = su.queryForMap("SELECT status, template_name, language, patient_ref, params_enc, to_address_enc FROM outbound_messages WHERE request_id = ?", r);
        assertThat(row.get("template_name")).isEqualTo("appointment_reminder");
        assertThat(row.get("patient_ref")).isEqualTo(c.patientId());
        assertThat(CRYPTO.decrypt((byte[]) row.get("params_enc"))).isEqualTo("[\"Dr A\",\"10:30\"]");
        assertThat(CRYPTO.decrypt((byte[]) row.get("to_address_enc"))).isEqualTo("+966501111111");
    }

    @Test
    void aTenantStillOnCoresOwnSenderIsLeftAlone() {
        UUID t = UUID.randomUUID(), r = UUID.randomUUID();
        var h = intake(id -> Optional.of(claim(false)));
        tx.executeWithoutResult(s -> h.handle(event(t, r, "WHATSAPP_THEN_SMS")));
        assertThat(rows(r)).isZero();
    }

    @Test
    void smsOnlyAndGoneRequestsScheduleNothingAndACoreOutageIsRetried() {
        UUID t = UUID.randomUUID(), sms = UUID.randomUUID(), gone = UUID.randomUUID(), down = UUID.randomUUID();
        tx.executeWithoutResult(s -> intake(id -> Optional.of(claim(true))).handle(event(t, sms, "SMS_ONLY")));
        tx.executeWithoutResult(s -> intake(id -> Optional.empty()).handle(event(t, gone, "WHATSAPP_ONLY")));
        assertThat(rows(sms) + rows(gone)).isZero();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> intake(id -> { throw new IllegalStateException("core down"); }).handle(event(t, down, "WHATSAPP_ONLY"))))
                .hasMessageContaining("core down");
        assertThat(rows(down)).isZero();
    }
}
