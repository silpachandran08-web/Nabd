package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.EmailSender;
import com.nabd.hms.platform.provisioning.ProvisioningModels.Email;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** Sends the mail a cell command queued, after its transaction committed. Kept out of CellProvisioningCommands because
 * that bean is transactional and must not hold an external-call seam (ExternalIoBoundaryTest). */
@Service
class CellProvisioningMailer {

    private static final Logger log = LoggerFactory.getLogger(CellProvisioningMailer.class);

    private final EmailSender emailSender;

    CellProvisioningMailer(EmailSender emailSender) {
        this.emailSender = emailSender;
    }

    void sendAll(List<Email> emails, UUID tenantId) {
        for (Email e : emails) {
            try {
                emailSender.send(e.to(), e.subject(), e.body());
            } catch (Exception ex) {
                log.warn("{} email failed to send for clinic {}", e.what(), tenantId, ex); // log-phi-ok: no address logged
            }
        }
    }
}
