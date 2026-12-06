package com.nabd.hms.queue;

import com.nabd.hms.queue.api.TreatmentRequests;
import com.nabd.hms.common.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** FIN-030: writes {@code treatment_requests}. shortcut: no desk worklist screen yet, the rows are read by the booking desk story that follows. */
@Component
class TreatmentRequestStore implements TreatmentRequests {

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;

    TreatmentRequestStore(JdbcTemplate jdbc, TenantContext tenantContext) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID open(UUID patientId, UUID estimateItemId, String chargeCode) {
        UUID tenant = tenantContext.current();
        jdbc.update("INSERT INTO treatment_requests (tenant_id, patient_id, estimate_item_id, charge_code) VALUES (?,?,?,?) "
                + "ON CONFLICT (tenant_id, estimate_item_id) DO NOTHING", tenant, patientId, estimateItemId, chargeCode);
        return jdbc.queryForObject("SELECT id FROM treatment_requests WHERE tenant_id = ? AND estimate_item_id = ?", UUID.class, tenant, estimateItemId);
    }
}
