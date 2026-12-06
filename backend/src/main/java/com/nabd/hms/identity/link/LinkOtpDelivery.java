package com.nabd.hms.identity.link;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.WhatsAppOtpSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** IDC-033: sends the link code with the same WhatsApp authentication-template sender the staff login uses. No transaction: the code is committed first. */
@Component
class LinkOtpDelivery {

    private static final Logger log = LoggerFactory.getLogger(LinkOtpDelivery.class);
    private final WhatsAppOtpSender sender;

    LinkOtpDelivery(WhatsAppOtpSender sender) {
        this.sender = sender;
    }

    void send(PersonLinkService.Otp otp) {
        try {
            sender.send(otp.phone(), otp.code());
        } catch (RuntimeException e) {
            log.warn("person link OTP delivery failed"); // no number, no code
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "otp-send-failed", "Code not sent", "We could not send the code. Try again in a moment.");
        }
    }
}
