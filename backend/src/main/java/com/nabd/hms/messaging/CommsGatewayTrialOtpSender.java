package com.nabd.hms.messaging;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TrialOtpSender;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * PLG-OTP: delivers the public trial sign-up code through the comms gateway (POST /internal/v1/otp/send, purpose trial_signup, no tenant:
 * the visitor has no clinic yet; the gateway accepts a null tenant for staff login and for this purpose only). The gateway queues a
 * WhatsApp authentication template and its COM-027 timer sends the SMS when Meta has not delivered (WhatsApp, then SMS). Never logs the
 * code or the number. No gateway, or an unreachable one: 503, the visitor is told to retry (a trial has no in-process sender to fall back on).
 */
@Component
class CommsGatewayTrialOtpSender implements TrialOtpSender {

    static final String PURPOSE = "trial_signup";

    private final OtpGatewayClient gateway;
    private final WhatsAppProperties props;

    CommsGatewayTrialOtpSender(OtpGatewayClient gateway, WhatsAppProperties props) {
        this.gateway = gateway;
        this.props = props;
    }

    @Override
    public void send(String mobileE164, String code, String channel) {
        if (!gateway.send(mobileE164, code, PURPOSE, props.otpLanguage())) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "trial-signup-unavailable", "Sign-up unavailable", "Trial sign-up is not available right now.");
        }
    }
}
