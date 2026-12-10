package com.nabd.hms.messaging;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TrialOtpSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * PLG-OTP: delivers the public trial sign-up code through the comms gateway (POST /internal/v1/otp/send, purpose trial_signup, no tenant:
 * the visitor has no clinic yet; the gateway accepts a null tenant for staff login and for this purpose only). The gateway queues a
 * WhatsApp authentication template and its COM-027 timer sends the SMS when Meta has not delivered (WhatsApp, then SMS). Never logs the
 * code or the number (except WHATSAPP_LOG_OTP on a test server: the code and the last 4 digits). No gateway, or an unreachable one: 503, the visitor is told to retry (a trial has no in-process sender to fall back on).
 */
@Component
class CommsGatewayTrialOtpSender implements TrialOtpSender {

    static final String PURPOSE = "trial_signup";
    private static final Logger log = LoggerFactory.getLogger(CommsGatewayTrialOtpSender.class);

    private final OtpGatewayClient gateway;
    private final WhatsAppProperties props;

    CommsGatewayTrialOtpSender(OtpGatewayClient gateway, WhatsAppProperties props) {
        this.gateway = gateway;
        this.props = props;
    }

    @Override
    public void send(String mobileE164, String code, String channel) {
        if (!gateway.send(mobileE164, code, PURPOSE, props.otpLanguage())) {
            if (props.logOtp()) { // test servers only (WHATSAPP_LOG_OTP; OtpLoggingGuard refuses it under prod): no gateway yet, so the tester reads the code here
                // spaced digits: PhiMasker blanks any 6-digit run in the JSON log
                log.warn("TEST ONLY trial sign-up code for ...{}: {} (type it without spaces)",
                        mobileE164.substring(Math.max(0, mobileE164.length() - 4)), String.join(" ", code.split("")));
                return;
            }
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "trial-signup-unavailable", "Sign-up unavailable", "Trial sign-up is not available right now.");
        }
    }
}
