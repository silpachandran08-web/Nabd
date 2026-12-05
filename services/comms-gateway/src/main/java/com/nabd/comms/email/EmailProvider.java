package com.nabd.comms.email;

import com.nabd.comms.provider.Provider;

import java.util.List;
import java.util.UUID;

/**
 * COM-029.1: the port to the email provider (SES in the deployment's own region, or an SMTP relay behind a small HTTPS endpoint).
 * Outcomes reuse the WhatsApp {@link Provider.SendResult} mapping. The endpoint is configuration, so a region's mail never leaves it.
 */
public interface EmailProvider {

    record EmailRequest(UUID messageId, String fromName, String fromAddress, String to, String subject, String html, String text) {}

    /** type: 'delivered', 'hard_bounce' or 'complaint'. address is the recipient the provider names (null for 'delivered'). */
    record Event(String providerMessageId, String type, String address) {}

    /** The {provider} path segment of the webhook. */
    String name();

    Provider.SendResult send(EmailRequest request);

    /** True when the webhook body proves it came from the provider (SES: the SNS signature). Never throws. */
    boolean authentic(byte[] body);

    /** Soft bounces and other noise are dropped; a subscription handshake yields an empty list. @throws IllegalArgumentException when the body is not a notification (400) */
    List<Event> parseEvents(byte[] body);
}
