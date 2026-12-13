package com.nabd.comms.send;

import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.inbox.FieldCrypto;
import com.nabd.comms.onboarding.SenderTokenVault;
import com.nabd.comms.provider.MetaCloudProvider;
import com.nabd.comms.provider.Provider;
import com.nabd.comms.quality.ThrottleGate;
import com.nabd.comms.schedule.ScheduledSendStore;
import com.nabd.comms.sender.JdbcRouteStore;
import com.nabd.comms.sender.JdbcSenderDirectory;
import com.nabd.comms.sender.RouteStore;
import com.nabd.comms.sender.SenderClientFactory;
import com.nabd.comms.sender.SenderSelector;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.UUID;

/**
 * COM-007: the WhatsApp send path exists only where everything it needs is configured: the field key (recipients at rest), the secret key
 * (sender tokens), and Core's /internal/v1 (claim check for intake and the scheduler, which also provides the leader lock). Anything missing
 * means the gateway does not send, never that it sends half-configured. Meta's host: comms.meta.base-url / graph-version (as COM-017).
 */
@Configuration
@ConditionalOnProperty({"comms.field-key", "comms.secret-key", "comms.core.base-url"})
class SendConfig {

    @Bean
    RouteStore routeStore(JdbcTemplate jdbc) {
        return new JdbcRouteStore(jdbc);
    }

    @Bean
    NotificationIntake notificationIntake(JdbcTemplate jdbc, ScheduledSendStore store, FieldCrypto crypto, ObjectMapper json, Clock clock,
                                          @Value("${comms.core.base-url}") String coreBaseUrl, @Value("${comms.core.token:}") String coreToken) {
        return new NotificationIntake(new HttpCoreClaims(coreBaseUrl, coreToken), store, jdbc, crypto, json, clock);
    }

    @Bean
    WhatsAppSendWorker whatsAppSendWorker(JdbcTemplate jdbc, TransactionTemplate tx, SenderSelector selector, FieldCrypto crypto, SendGate gate, @Value("${comms.secret-key}") String secretKey,
                                          JdbcSenderDirectory directory, StringRedisTemplate valkey, ThrottleGate throttle, RouteStore routes, StreamEventPublisher events,
                                          MeterRegistry metrics, Clock clock, @Value("${comms.meta.base-url:https://graph.facebook.com}") String metaBase,
                                          @Value("${comms.meta.graph-version:v21.0}") String version, @Value("${comms.send.per-second:80}") double perSecond,
                                          @Value("${comms.send.max-attempts:5}") int maxAttempts, @Value("${comms.send.batch:500}") int batch,
                                          @Value("${comms.button-key:}") String buttonKey) {
        SenderClientFactory.Directory admin = id -> tx.execute(st -> { // the pump has no tenant: read the sender under the admin switch
            jdbc.queryForObject("SELECT set_config('app.sender_admin', 'on', true)", String.class);
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, new UUID(0, 0).toString());
            return directory.find(id);
        });
        // the same sealed store COM-017 writes (its own key, not the field key); a second instance of the stateless class, no second bean
        var vault = new SenderTokenVault(jdbc, tx, new FieldCrypto(java.util.Base64.getDecoder().decode(secretKey)));
        var factory = new SenderClientFactory<Provider>(admin, vault, c -> new MetaCloudProvider(metaBase, version, c.accessToken()));
        // COM-043: without a button key the reminders still go out, just without the three buttons
        var claim = new OutboundClaim(jdbc, tx, crypto, clock, buttonKey.isBlank() ? null : new com.nabd.comms.sender.ButtonTokens(java.util.Base64.getDecoder().decode(buttonKey), clock));
        return new WhatsAppSendWorker(jdbc, tx, selector, claim, gate, factory, new TokenBucket(valkey), throttle, routes, events, metrics, clock, perSecond, maxAttempts, batch);
    }

    @Bean
    SendTicker sendTicker(WhatsAppSendWorker worker) {
        return new SendTicker(worker);
    }

    static class SendTicker {
        private final WhatsAppSendWorker worker;

        SendTicker(WhatsAppSendWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${comms.send.tick-ms:1000}")
        @SchedulerLock(name = "comms-whatsapp-send", lockAtMostFor = "PT5M", lockAtLeastFor = "PT0S")
        void tick() {
            try {
                worker.tick();
            } catch (RuntimeException e) { // DB or Valkey down: the next tick retries
                org.slf4j.LoggerFactory.getLogger(SendTicker.class).warn("whatsapp send tick failed: {}", e.getClass().getSimpleName());
            }
        }
    }
}
