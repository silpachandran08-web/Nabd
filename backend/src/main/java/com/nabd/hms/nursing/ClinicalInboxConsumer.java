package com.nabd.hms.nursing;

import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/**
 * CLN-016: the 'clinical-inbox' consumer group (DB ledger: a redelivered event is applied once). Routes by the rule the Gateway names on
 * comms.inbound.received.v1 (clinicalRule: bot_button | keyword | urgent_keyword; the Gateway sees the text, Core never does) and by
 * reception's clinical tag on comms.thread.tagged_clinical.v1. Ids only.
 */
@Component
class ClinicalInboxConsumer implements EventConsumer {

    static final String INBOUND = "comms.inbound.received.v1";
    static final String TAGGED = "comms.thread.tagged_clinical.v1";

    private final ClinicalInboxService service;

    ClinicalInboxConsumer(ClinicalInboxService service) {
        this.service = service;
    }

    @Override
    public String group() {
        return "clinical-inbox";
    }

    @Override
    public Set<String> types() {
        return Set.of(INBOUND, TAGGED);
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.DB_LEDGER;
    }

    @Override
    public void handle(Event e) {
        String thread = e.data().path("threadId").asString("");
        if (thread.isEmpty()) return; // an inbound message not filed in an inbox thread cannot be routed
        UUID conversation;
        try {
            conversation = UUID.fromString(thread);
        } catch (IllegalArgumentException bad) {
            return; // a malformed id can never be routed; retrying it would only poison the stream
        }
        if (INBOUND.equals(e.type())) {
            String rule = e.data().path("clinicalRule").asString("");
            if (ClinicalInboxService.RULES.contains(rule)) service.route(e.tenantId(), conversation, rule);
        } else if (e.data().path("clinical").asBoolean(false)) {
            service.route(e.tenantId(), conversation, "reception_forward");
        } else {
            service.tagCleared(e.tenantId(), conversation);
        }
    }
}
