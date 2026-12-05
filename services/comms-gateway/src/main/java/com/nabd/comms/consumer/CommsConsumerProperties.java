package com.nabd.comms.consumer;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("comms")
public record CommsConsumerProperties(String region, Consumer consumer) {
    public record Consumer(boolean enabled, int batchSize, int maxAttempts, long claimIdleMs) {
    }

    public String stream() {
        return "ev:" + region + ":comms";
    }

    /** COM-024: organization events (messaging settings) are read from the same group; every stream here is XREADGROUP'd by CommsConsumer. */
    public java.util.List<String> streams() {
        return java.util.List.of(stream(), "ev:" + region + ":organization");
    }

    public String dlq() {
        return "ev:" + region + ":dlq";
    }
}
