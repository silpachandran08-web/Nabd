package com.nabd.hms.exchange;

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

/**
 * PHL-051: lab.report.released.v1 -> queue the report for the clinic's health exchanges (LabExchangeService.enqueue). A corrected report is released
 * again as a new report version, so this one event also carries the amendment (lab.result.amended.v1 itself only triggers the new version). Only
 * queues: the outbound call is the job's, outside any transaction. Same two entry points as PackageSoldConsumer (outbox dispatcher, OPS-017 group).
 */
@Component
class LabExchangeConsumer implements OutboxEventHandler, EventConsumer {

    private final LabExchangeService service;
    private final TenantScope tenantScope;
    private final ObjectMapper json;

    LabExchangeConsumer(LabExchangeService service, TenantScope tenantScope, ObjectMapper json) {
        this.service = service;
        this.tenantScope = tenantScope;
        this.json = json;
    }

    @Override
    public String eventType() {
        return DomainEventType.LAB_REPORT_RELEASED.type();
    }

    @Override
    public void handle(OutboxEvent event) throws Exception {
        JsonNode d = json.readTree(event.payloadJson());
        tenantScope.run(event.tenantId(), () -> apply(d));
    }

    @Override
    public String group() {
        return "lab-exchange";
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
        if (d.hasNonNull("reportId")) service.enqueue(UUID.fromString(d.path("reportId").asString()));
    }
}
