package com.nabd.hms.clinical;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-034: exchange.rx.dispense_claimed.v1 -> the issuing clinic's audit row (the claim itself is audited on the pharmacy's side in the claim
 * transaction). Runs in the issuer's tenant; the payload has the pharmacy's display name and ids, never a patient. Redelivery writes a second row
 * only if the ledger lets it through, and the rows are the same fact, so the DB ledger on the event id is the guard.
 */
@Component
class RxNetworkClaimConsumer implements OutboxEventHandler, EventConsumer {

    private final AuditService audit;
    private final TenantScope tenantScope;
    private final ObjectMapper json;

    RxNetworkClaimConsumer(AuditService audit, TenantScope tenantScope, ObjectMapper json) {
        this.audit = audit;
        this.tenantScope = tenantScope;
        this.json = json;
    }

    @Override
    public String eventType() {
        return DomainEventType.RX_DISPENSE_CLAIMED.type();
    }

    @Override
    public void handle(OutboxEvent event) throws Exception {
        JsonNode d = json.readTree(event.payloadJson());
        tenantScope.run(event.tenantId(), () -> apply(event.tenantId(), d));
    }

    @Override
    public String group() {
        return "rx-claim-audit";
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
        apply(event.tenantId(), event.data());
    }

    private void apply(UUID tenantId, JsonNode d) {
        audit.record(tenantId, "system", null, "e-Rx network", "exchange", null, "prescription.network_dispensed", "prescription",
                UUID.fromString(d.path("rxId").asString()), null, Map.of("claimantDisplayName", d.path("claimantDisplayName").asString("")));
    }
}
