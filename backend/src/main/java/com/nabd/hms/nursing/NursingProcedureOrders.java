package com.nabd.hms.nursing;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.nursing.api.ProcedureOrders;
import com.nabd.hms.nursing.dto.ProcedureStatusRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-048: nursing.api.ProcedureOrders on the same completion path as PATCH of a procedure order, so the consent rule is one rule. */
@Service
class NursingProcedureOrders implements ProcedureOrders {

    private final NursingRepository orders;
    private final ConsentRepository consents;
    private final ProcedureService procedures;

    NursingProcedureOrders(NursingRepository orders, ConsentRepository consents, ProcedureService procedures) {
        this.orders = orders;
        this.consents = consents;
        this.procedures = procedures;
    }

    @Override
    @Transactional
    public boolean chargeActive(UUID tenantId, String chargeCode) {
        return orders.findActiveCharge(tenantId, chargeCode).isPresent();
    }

    @Override
    @Transactional
    public Optional<UUID> consentTemplateId(UUID tenantId, String chargeCode) {
        return consents.activeLatest(tenantId, chargeCode, "en").stream().filter(t -> !t.placeholder()).map(ConsentRepository.Template::id).findFirst();
    }

    @Override
    @Transactional
    public UUID completeOpenOrder(UUID tenantId, UUID staffId, UUID queueEntryId, String chargeCode) {
        UUID id = orders.findOpenOrderId(tenantId, queueEntryId, chargeCode).orElseThrow(ApiException::notFound);
        procedures.updateStatus(tenantId, staffId, id, new ProcedureStatusRequest("completed"));
        return id;
    }

    @Override
    @Transactional(readOnly = true)
    public List<PendingConsent> pendingConsents(UUID tenantId, Collection<String> chargeCodes, Instant since) {
        return orders.pendingConsents(tenantId, chargeCodes, since);
    }
}
