package com.nabd.hms.platform.trial;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** PLG-OTP: accepts everything. Only the test configuration sets app.trial.captcha.test-noop=true; no deployed profile does. */
@Component
@ConditionalOnProperty(name = "app.trial.captcha.test-noop", havingValue = "true")
class TestTrialCaptchaVerifier implements TrialCaptchaVerifier {

    @Override
    public void verify(String token, String clientIp) {
        // intentionally empty
    }
}
