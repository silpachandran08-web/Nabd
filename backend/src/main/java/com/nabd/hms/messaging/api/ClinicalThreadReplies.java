package com.nabd.hms.messaging.api;

import java.util.List;
import java.util.UUID;

/**
 * CLN-016: what the nurse's clinical inbox asks of the Comms Gateway. The text and the thread live in the Gateway; Core passes the tenant and the
 * acting staff member. A refusal keeps its code (SESSION_WINDOW_CLOSED, TEMPLATE_NOT_SENDABLE, OPTED_OUT); an unreachable Gateway is a 503.
 * Never call inside a transaction.
 */
public interface ClinicalThreadReplies {

    /** Sends an approved template to the thread's patient; returns the Gateway's message id. */
    UUID sendTemplate(UUID tenant, UUID staff, UUID threadId, UUID templateId, String idempotencyKey);

    /** Free text; only inside the 24 h session window (409 SESSION_WINDOW_CLOSED otherwise). */
    UUID sendText(UUID tenant, UUID staff, UUID threadId, String text, String idempotencyKey);

    /** Pushes the clinic's routing word lists so the Gateway (which sees the text) can say which rule fired. */
    void pushRoutingRules(UUID tenant, List<String> keywords, List<String> urgentKeywords);
}
