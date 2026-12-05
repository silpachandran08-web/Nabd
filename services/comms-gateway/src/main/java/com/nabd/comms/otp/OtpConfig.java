package com.nabd.comms.otp;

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

/** COM-009: the OTP endpoint exists only with the field key (the recipient is encrypted at rest). Template: comms.otp.template (the approved AUTHENTICATION template). */
@Configuration
@ConditionalOnProperty("comms.field-key")
class OtpConfig {

    @Bean
    OtpService otpService(JdbcTemplate jdbc, TransactionTemplate tx, FieldCrypto crypto, ObjectMapper json, MeterRegistry metrics, Clock clock,
                          @Value("${comms.otp.template:nabd_otp}") String template) {
        return new OtpService(jdbc, tx, crypto, json, metrics, clock, template);
    }
}
