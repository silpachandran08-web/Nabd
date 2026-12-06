package com.nabd.hms.packages;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.WhatsAppOtpSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sends the transfer code after the request transaction commits, so the gateway call holds no database connection. A failed send
 * surfaces as 503 but the transfer stays open: the holder asks again, which cancels the pending row and sends a fresh code.
 * Not transactional itself, so the WhatsApp seam is not a field of a transactional bean.
 */
@Component
class PackageTransferOtpSender {

    private static final Logger log = LoggerFactory.getLogger(PackageTransferOtpSender.class);

    private final WhatsAppOtpSender sender;

    PackageTransferOtpSender(WhatsAppOtpSender sender) {
        this.sender = sender;
    }

    void sendAfterCommit(String phone, String code) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    sender.send(phone, code);
                } catch (RuntimeException e) {
                    log.warn("package transfer code delivery failed");
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "otp-send-failed", "Code not sent", "We could not send the code. Try again in a moment.");
                }
            }
        });
    }
}
