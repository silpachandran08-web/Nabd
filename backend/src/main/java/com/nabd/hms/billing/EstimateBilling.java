package com.nabd.hms.billing;

import org.springframework.transaction.annotation.Transactional;
import com.nabd.hms.billing.dto.EstimateDtos.CheckoutItem;
import com.nabd.hms.billing.dto.LineItemRequest;
import com.nabd.hms.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** FIN-030: what checkout needs from an estimate (guard, price, link back). Kept apart from EstimateService, which itself prices through checkout. */
@Component
class EstimateBilling {

    private final EstimateRepository repo;
    private final JdbcTemplate jdbc;

    EstimateBilling(EstimateRepository repo, JdbcTemplate jdbc) {
        this.repo = repo;
        this.jdbc = jdbc;
    }

    /** The item must be this patient's, approved and not yet billed. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    CheckoutItem requireBillable(UUID estimateItemId, UUID patientId) {
        return repo.openApprovedItem(estimateItemId, patientId).orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT,
                "estimate-item-not-billable", "Estimate item not billable", "That estimate item is not approved for this patient or is already billed.",
                Map.of("code", "ESTIMATE_ITEM_NOT_BILLABLE")));
    }

    /** The estimate unit price in major units. shortcut: tax-exclusive price, as for every non-pharmacy head. */
    java.math.BigDecimal unitPrice(UUID estimateItemId) {
        return jdbc.queryForObject("SELECT i.net_minor / i.quantity, e.currency FROM estimate_items i JOIN estimates e ON e.id = i.estimate_id WHERE i.id = ?",
                (rs, n) -> new com.nabd.hms.shared.money.Money(rs.getLong(1), java.util.Currency.getInstance(rs.getString(2))).amount(), estimateItemId);
    }

    /** After the invoice lines are written: tie each estimate item to its line (same charge code, newest free line); close the estimate when all is billed. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void linkToInvoice(UUID invoiceId, List<LineItemRequest> requested) {
        for (LineItemRequest r : requested) {
            if (r.estimateItemId() == null) continue;
            String code = jdbc.queryForObject("SELECT charge_code FROM estimate_items WHERE id = ?", String.class, r.estimateItemId());
            List<UUID> line = jdbc.queryForList("SELECT l.id FROM invoice_line_items l WHERE l.invoice_id = ? AND l.charge_code = ? AND NOT EXISTS "
                    + "(SELECT 1 FROM estimate_items x WHERE x.invoice_line_id = l.id) ORDER BY l.display_order DESC LIMIT 1", UUID.class, invoiceId, code);
            if (line.isEmpty()) continue;
            repo.linkInvoiceLine(r.estimateItemId(), line.get(0));
            repo.convertIfBilled(r.estimateItemId());
        }
    }
}
