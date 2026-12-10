package com.nabd.comms.provider;

import java.util.UUID;

/**
 * The port to the messaging provider (Meta Cloud API / SMS BSP). The real HTTP client is COM-007's and needs Meta (external action);
 * tests use the fault-injecting stub in src/test (COM-010).
 */
public interface Provider {

    /** language and params are the template's (COM-007 send path); copyCodeButton = an AUTHENTICATION template whose one param is also the copy-code button (COM-009); the 4-argument form is the shape the simulations use. */
    record OutboundRequest(UUID messageId, String phoneNumberId, String to, String templateName, String language, java.util.List<String> params,
                           boolean copyCodeButton, String flowToken, java.util.List<String> buttonPayloads) {
        /** COM-043: reminder templates whose three quick-reply buttons (Confirm, Reschedule, Cancel) carry signed payloads; Core adds the appointment id as the last value. */
        public static final java.util.Set<String> REMINDER_TEMPLATES = java.util.Set.of("appt_reminder_24h", "appt_reminder_2h", "appt_nudge");
        private static final java.util.regex.Pattern APPOINTMENT_REF = java.util.regex.Pattern.compile("[0-9a-f]{32}");

        public OutboundRequest {
            buttonPayloads = buttonPayloads == null ? java.util.List.of() : java.util.List.copyOf(buttonPayloads);
        }

        public OutboundRequest(UUID messageId, String phoneNumberId, String to, String templateName, String language, java.util.List<String> params,
                               boolean copyCodeButton, String flowToken) {
            this(messageId, phoneNumberId, to, templateName, language, params, copyCodeButton, flowToken, java.util.List.of());
        }

        /** COM-043: the appointment id (32 hex) a reminder's last stored value holds, or null when Core did not add one. */
        public static String appointmentRef(String templateName, java.util.List<String> stored) {
            if (!REMINDER_TEMPLATES.contains(templateName) || stored.isEmpty()) return null;
            String last = stored.get(stored.size() - 1);
            return APPOINTMENT_REF.matcher(last).matches() ? last : null;
        }

        /** COM-047: templates whose last value is the single-use token of a WhatsApp Flow button, not a body value. */
        public static final java.util.Set<String> FLOW_TEMPLATES = java.util.Set.of("visit_intake_offer");

        public OutboundRequest(UUID messageId, String phoneNumberId, String to, String templateName, String language, java.util.List<String> params, boolean copyCodeButton) {
            this(messageId, phoneNumberId, to, templateName, language, params, copyCodeButton, null);
        }

        public OutboundRequest(UUID messageId, String phoneNumberId, String to, String templateName, String language, java.util.List<String> params) {
            this(messageId, phoneNumberId, to, templateName, language, params, false, null);
        }

        public OutboundRequest(UUID messageId, String phoneNumberId, String to, String templateName) {
            this(messageId, phoneNumberId, to, templateName, "en", java.util.List.of(), false, null);
        }

        /** The request as the claim reads it: for a Flow template the last stored value moves out of the body values into flowToken. */
        public static OutboundRequest of(UUID messageId, String phoneNumberId, String to, String templateName, String language, java.util.List<String> stored, boolean copyCode) {
            if (FLOW_TEMPLATES.contains(templateName) && !stored.isEmpty()) {
                return new OutboundRequest(messageId, phoneNumberId, to, templateName, language, stored.subList(0, stored.size() - 1), false, stored.get(stored.size() - 1));
            }
            if (appointmentRef(templateName, stored) != null) { // the reference is for signing the buttons, never shown in the text
                return new OutboundRequest(messageId, phoneNumberId, to, templateName, language, stored.subList(0, stored.size() - 1), false, null);
            }
            return new OutboundRequest(messageId, phoneNumberId, to, templateName, language, stored, copyCode, null);
        }

        /** The same request with signed quick-reply payloads, in button order. */
        public OutboundRequest withButtons(java.util.List<String> payloads) {
            return new OutboundRequest(messageId, phoneNumberId, to, templateName, language, params, copyCodeButton, flowToken, payloads);
        }
    }

    sealed interface SendResult permits Accepted, RateLimited, Transient, Rejected {}

    record Accepted(String providerMessageId) implements SendResult {}

    /** HTTP 429 / error 130429: the sender's bucket must shrink; the message is retried, never dropped. */
    record RateLimited(String code) implements SendResult {}

    /** 5xx, timeout, provider down: retry with backoff. */
    record Transient(String code) implements SendResult {}

    /** 4xx that retrying cannot fix: dead letter. */
    record Rejected(String code) implements SendResult {}

    /** quality_rating: GREEN, YELLOW, RED or UNKNOWN; tier e.g. TIER_1K. */
    record PhoneStatus(String rating, String tier) {}

    SendResult send(OutboundRequest request);

    PhoneStatus phoneStatus(String phoneNumberId);
}
