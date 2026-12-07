package com.nabd.hms.platform.trial;

import com.nabd.hms.common.SandboxMessagingLock;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** PLG-OTP anti-spam: a trialing, unconverted clinic reaches only its owner's verified mobile (compared by HMAC; the number is never stored). */
@Component
class SandboxMessagingGuard implements SandboxMessagingLock {

    private final TrialRepository repo;
    private final TrialService trials;

    SandboxMessagingGuard(TrialRepository repo, TrialService trials) {
        this.repo = repo;
        this.trials = trials;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean active(UUID tenantId) {
        return repo.sandboxOwnerMobileHash(tenantId).isPresent();
    }

    @Override
    @Transactional(readOnly = true)
    public boolean allowsRecipient(UUID tenantId, String toE164) {
        return repo.sandboxOwnerMobileHash(tenantId).map(owner -> toE164 != null && java.security.MessageDigest.isEqual(
                owner.getBytes(java.nio.charset.StandardCharsets.UTF_8), trials.hmac("mobile:" + toE164).getBytes(java.nio.charset.StandardCharsets.UTF_8))).orElse(true);
    }
}
