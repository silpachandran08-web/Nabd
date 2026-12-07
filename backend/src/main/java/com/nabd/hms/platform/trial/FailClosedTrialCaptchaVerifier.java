package com.nabd.hms.platform.trial;

import com.nabd.hms.common.ApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** PLG-OTP: the default. No captcha provider is wired yet (a product decision), so a public sign-up is refused rather than left open to bots. */
@Component
@ConditionalOnProperty(name = "app.trial.captcha.test-noop", havingValue = "false", matchIfMissing = true)
class FailClosedTrialCaptchaVerifier implements TrialCaptchaVerifier {

    @Override
    public void verify(String token, String clientIp) {
        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "captcha-unavailable", "Sign-up unavailable", "Trial sign-up is not available right now.");
    }
}
