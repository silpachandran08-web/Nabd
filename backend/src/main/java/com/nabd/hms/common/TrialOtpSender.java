package com.nabd.hms.common;

/**
 * ADM-003 / PLG-OTP: delivers the sign-up OTP to a visitor who has no tenant yet. The production bean is the comms-gateway client
 * in messaging (purpose trial_signup, no tenant); without a bean, starting a trial answers 503 rather than pretending the code was
 * sent. Lives in common so platform (the caller) and messaging (the implementation) do not depend on each other. Never log the code.
 */
public interface TrialOtpSender {

    void send(String mobileE164, String code, String channel);
}
