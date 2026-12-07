package com.nabd.hms.patient.proxy;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.UUID;

/** CLN-048: specialty.session.completed.v1 -> the clinic's post-care text for the procedure as an OTP secure link (the message carries a first name and the link only). Group "care-procedure-post-care"; the outbox dispatcher calls it without Valkey.
 * Idempotent: the DB ledger on the event id, and one notification dedupe key per session and recipient. */
@Component
class ProcedurePostCareConsumer implements OutboxEventHandler, EventConsumer {

    private final CareFanoutService service;
    private final TenantScope tenantScope;
    private final ObjectMapper json;

    ProcedurePostCareConsumer(CareFanoutService service, TenantScope tenantScope, ObjectMapper json) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.json = json;
    }

    @Override
    public String eventType() {
        return DomainEventType.SPECIALTY_SESSION_COMPLETED.type();
    }

    @Override
    public void handle(OutboxEvent event) throws Exception {
        JsonNode d = json.readTree(event.payloadJson());
        tenantScope.run(event.tenantId(), () -> apply(d));
    }

    @Override
    public String group() {
        return "care-procedure-post-care";
    }

    @Override
    public Set<String> types() {
        return Set.of(eventType());
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.DB_LEDGER;
    }

    @Override
    public void handle(Event event) {
        apply(event.data());
    }

    private void apply(JsonNode d) {
        if (d.hasNonNull("sessionId")) {
            service.procedurePostCare(UUID.fromString(d.path("sessionId").asString()));
        }
    }
}
