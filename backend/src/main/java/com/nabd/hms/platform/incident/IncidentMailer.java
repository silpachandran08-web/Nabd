package com.nabd.hms.platform.incident;

import com.nabd.hms.common.EmailSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-051: the one place an incident mail leaves the process. Not transactional, so no DB connection is held across the SMTP call (ExternalIoBoundaryTest). */
@Component
class IncidentMailer {

    private static final Logger log = LoggerFactory.getLogger(IncidentMailer.class);

    private final EmailSender sender;

    IncidentMailer(EmailSender sender) {
        this.sender = sender;
    }

    /** Sends one mail per address; returns how many were accepted. Addresses are never logged. */
    int send(List<String> to, String subject, String body) {
        int sent = 0;
        for (String address : to) {
            try {
                sender.send(address, subject, body);
                sent++;
            } catch (RuntimeException e) {
                log.warn("incident mail was not accepted by the sender ({})", e.getClass().getSimpleName()); // log-phi-ok: exception class name only
            }
        }
        return sent;
    }
}
