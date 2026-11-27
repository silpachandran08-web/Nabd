package com.nabd.comms.onboarding;

import com.nabd.comms.inbox.FieldCrypto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Base64;

/**
 * COM-017: own-number onboarding exists only where the Meta app is configured (comms.meta.app-id + comms.meta.app-secret) and a secret key
 * (comms.secret-key, base64, 32 bytes) seals the tokens. Neither is ever in this repo: they come from the secret store at deploy time.
 * Missing secret or key with an app id set is a boot failure, not a silent downgrade.
 */
@Configuration
@ConditionalOnProperty("comms.meta.app-id")
class OnboardingConfig {

    @Bean
    MetaGraph metaGraph(@Value("${comms.meta.app-id}") String appId, @Value("${comms.meta.app-secret:}") String appSecret,
                        @Value("${comms.meta.base-url:https://graph.facebook.com}") String baseUrl, @Value("${comms.meta.graph-version:v21.0}") String version) {
        if (appSecret.isBlank()) {
            throw new IllegalStateException("comms.meta.app-secret (META_APP_SECRET) must be set when comms.meta.app-id is");
        }
        return new HttpMetaGraph(baseUrl, version, appId, appSecret);
    }

    @Bean
    SenderTokenVault senderTokenVault(JdbcTemplate jdbc, TransactionTemplate tx, @Value("${comms.secret-key:}") String b64) {
        if (b64.isBlank()) {
            throw new IllegalStateException("comms.secret-key (COMMS_SECRET_KEY) must be set when comms.meta.app-id is");
        }
        return new SenderTokenVault(jdbc, tx, new FieldCrypto(Base64.getDecoder().decode(b64)));
    }

    @Bean
    SenderActivatedEvents senderActivatedEvents(StringRedisTemplate valkey, ObjectMapper json, Clock clock, @Value("${comms.region:in}") String region) {
        return new SenderActivatedEvents(valkey, json, clock, region);
    }

    @Bean
    SenderOnboardingService senderOnboardingService(JdbcTemplate jdbc, TransactionTemplate tx, MetaGraph meta, SenderTokenVault vault, SenderActivatedEvents events,
                                                    Clock clock, @Value("${comms.region:in}") String region) {
        return new SenderOnboardingService(jdbc, tx, meta, vault, events, clock, region);
    }
}
