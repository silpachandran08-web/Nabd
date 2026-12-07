package com.nabd.comms.email;

import com.nabd.comms.events.StreamEventPublisher;
import com.nabd.comms.gate.SendGate;
import com.nabd.comms.inbox.FieldCrypto;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * Email exists only where an in-region relay is configured (comms.email.relay.url), with the field key that encrypts addresses and the
 * Nabd sending address (comms.email.from-address, on the domain whose SPF, DKIM and DMARC records ops publish per region).
 */
@Configuration
@ConditionalOnProperty({"comms.field-key", "comms.email.relay.url", "comms.email.from-address"})
class EmailConfig {

    @Bean
    EmailProvider emailProvider(@Value("${comms.email.provider:ses}") String name, @Value("${comms.email.relay.url}") String url,
                                @Value("${comms.email.relay.api-key:}") String apiKey, @Value("${comms.email.sns.allowed-topics:}") String topics,
                                @Value("${comms.email.sns.max-age-minutes:15}") long maxAgeMinutes, ObjectMapper json) {
        return new HttpEmailProvider(name, url, apiKey, json,
                Arrays.stream(topics.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet()),
                java.time.Duration.ofMinutes(maxAgeMinutes));
    }

    @Bean
    EmailService emailService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, EmailProvider provider, SendGate gate, StreamEventPublisher events,
                              ObjectMapper json, MeterRegistry metrics, Clock clock, @Value("${comms.email.from-address}") String fromAddress) {
        return new EmailService(jdbc, tx, crypto, provider, gate, events, json, metrics, clock, fromAddress);
    }
}
