package com.nabd.comms.onboarding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * COM-017: every 30 s finishes half-done onboardings (the "within 5 minutes" promise survives a Meta hiccup), polls verifying numbers until Meta approves
 * the display name, and re-publishes comms.sender.activated.v1 where an earlier publish failed. No lock: every step is idempotent (see QualityJobs, OPS-013).
 */
@Component
@ConditionalOnProperty("comms.meta.app-id")
class SenderOnboardingJob {

    private static final Logger log = LoggerFactory.getLogger(SenderOnboardingJob.class);

    private final SenderOnboardingService service;

    SenderOnboardingJob(SenderOnboardingService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${comms.onboarding.tick-ms:30000}", initialDelayString = "${comms.onboarding.tick-ms:30000}")
    void tick() {
        for (UUID id : service.work()) {
            try {
                if ("pending".equals(service.advance(id))) {
                    continue; // still half done: next tick
                }
                service.poll(id);
            } catch (RuntimeException e) { // one sender must not stop the others
                log.warn("onboarding tick failed for sender {}: {}", id, e.getClass().getSimpleName());
            }
        }
        service.publishActivated();
    }
}
