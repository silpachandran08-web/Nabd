package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.CheckoutRequest;
import com.nabd.hms.billing.dto.LineItemRequest;
import com.nabd.hms.billing.dto.PaymentRequest;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.pharmacy.api.DispenseInvoicing;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** PHL-014: pharmacy.api.DispenseInvoicing. A dispense is a counter sale whose lines are linked to prescription lines. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DispenseInvoicingService implements DispenseInvoicing {

    private static final String OFFLINE_SHORTFALL = "Offline sale: the shelf held fewer units when it synced";
    private final CheckoutService checkout;
    private final TenantContext tenant;
    private final CheckoutRepository repo;

    DispenseInvoicingService(CheckoutService checkout, TenantContext tenant, CheckoutRepository repo) {
        this.checkout = checkout;
        this.repo = repo;
        this.tenant = tenant;
    }

    @Override
    public Issued invoiceOffline(java.util.UUID staffId, String ip, List<Line> lines, List<Payment> payments, String deviceId, String provisionalNo,
                                 java.time.Instant soldAt) {
        Issued issued = invoice(staffId, ip, lines, payments, OFFLINE_SHORTFALL); // PHL-037: the sale happened, so a short shelf is a stock discrepancy (the pharmacy raises the conflict), not a refusal
        repo.stampOffline(tenant.current(), issued.invoiceId(), provisionalNo, soldAt, deviceId);
        return issued;
    }

    @Override
    public Issued invoice(java.util.UUID staffId, String ip, List<Line> lines, List<Payment> payments) {
        return invoice(staffId, ip, lines, payments, null);
    }

    private Issued invoice(java.util.UUID staffId, String ip, List<Line> lines, List<Payment> payments, String shortfallReason) {
        List<LineItemRequest> items = lines.stream()
                .map(l -> new LineItemRequest(l.chargeCode(), null, null, l.qty(), null, null, null, l.prescriptionItemId(), null, shortfallReason, null,
                        l.scheduleAckReason())).toList();
        List<PaymentRequest> pay = payments.stream().map(p -> new PaymentRequest(p.method(), p.amount(), p.reference())).toList();
        var inv = checkout.counterSale(tenant.current(), staffId, false, ip, new CheckoutRequest(items, null, null, null, null, pay), false);
        return new Issued(inv.id(), inv.invoiceNumber());
    }
}
