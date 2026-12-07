package com.nabd.hms.clinical;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** CLN-015: lab.result.validated.v1 (the moment a result is released to the ordering doctor) -> the doctor's results inbox. The outbox dispatcher
 * calls it without Valkey, the OPS-017 group "results-inbox" with it (same shape as pharmacy.RxSignedWorklistConsumer). Idempotent on (result, doctor). */
@Component
class ResultsInboxConsumer implements OutboxEventHandler, EventConsumer {

    private final ResultsInboxService service;
    private final TenantScope tenantScope;
    private final ObjectMapper json;

    ResultsInboxConsumer(ResultsInboxService service, TenantScope tenantScope, ObjectMapper json) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.json = json;
    }

    @Override
    public String eventType() {
        return DomainEventType.LAB_RESULT_VALIDATED.type();
    }

    @Override
    public void handle(OutboxEvent event) throws Exception {
        JsonNode d = json.readTree(event.payloadJson());
        tenantScope.run(event.tenantId(), () -> apply(d));
    }

    @Override
    public String group() {
        return "results-inbox";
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

    private int apply(JsonNode d) {
        List<UUID> ids = new ArrayList<>();
        d.path("resultIds").forEach(n -> ids.add(UUID.fromString(n.asString())));
        return service.onLabResultsReleased(ids);
    }
}
