package com.nabd.hms.platform.trial;

/**
 * PLG-OTP: the bot check on the public sign-up. Fail-closed: {@link FailClosedTrialCaptchaVerifier} refuses every request until a real
 * provider bean replaces it. The only no-op is {@link TestTrialCaptchaVerifier}, switched on by a test-only property.
 */
public interface TrialCaptchaVerifier {

    /** Throws (ApiException) unless {@code token} proves a human; never returns false silently. */
    void verify(String token, String clientIp);
}
