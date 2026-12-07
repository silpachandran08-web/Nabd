package com.nabd.hms.clinical;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** CLN-060: the audit row for a refused tele-Rx signing. Own transaction (REQUIRES_NEW) because the refused sign rolls back. No drug text. */
@Component
class TeleRxHardStopRecorder {

    private final AuditService auditService;
    private final TenantContext tenantContext;

    TeleRxHardStopRecorder(AuditService auditService, TenantContext tenantContext) {
        this.auditService = auditService;
        this.tenantContext = tenantContext;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(UUID tenantId, UUID staffId, String actorName, String actorRole, String ip, UUID prescriptionId, String modality, List<String> reasons) {
        tenantContext.set(tenantId);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("modality", modality == null ? "unknown" : modality);
        after.put("lists", reasons);
        auditService.record(tenantId, "staff", staffId, actorName, actorRole, ip, "clinical.tele_rx_hard_stop", "prescription", prescriptionId, null, after);
    }
}
