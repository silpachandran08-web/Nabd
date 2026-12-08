package com.nabd.hms.common;

import java.util.UUID;

/**
 * PLG-OTP anti-spam: a trialing, unconverted clinic is a sandbox. Its WhatsApp sends may reach only the owner's verified mobile, and it
 * may not connect its own number (COM-017) until converted. Implemented by platform.trial; asked by messaging (common is the neutral ground).
 */
public interface SandboxMessagingLock {

    /** True while the clinic is trialing and not yet converted. Binds nothing: call inside the tenant scope. */
    boolean active(UUID tenantId);

    /** False when the clinic is a sandbox and {@code toE164} is not the owner's verified mobile. True for every other clinic. */
    boolean allowsRecipient(UUID tenantId, String toE164);
}
