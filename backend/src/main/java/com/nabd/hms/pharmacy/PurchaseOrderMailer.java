package com.nabd.hms.pharmacy;

import com.nabd.hms.common.EmailSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Sends the mail after the surrounding transaction commits. Not transactional itself, so the SMTP seam stays outside the service's transaction. */
@Component
class PurchaseOrderMailer {

    private static final Logger log = LoggerFactory.getLogger(PurchaseOrderMailer.class);

    private final EmailSender email;

    PurchaseOrderMailer(EmailSender email) {
        this.email = email;
    }

    /** Best effort: a mail failure is logged, never rolls the send back (the PO is sent; staff can read the link channel in the audit). */
    void sendAfterCommit(String to, String subject, String body) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    email.send(to, subject, body);
                } catch (RuntimeException e) {
                    log.warn("PurchaseOrderMailer email was not delivered: {}", e.toString());
                }
            }
        });
    }
}
