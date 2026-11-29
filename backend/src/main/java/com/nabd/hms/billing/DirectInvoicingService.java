package com.nabd.hms.billing;

import com.nabd.hms.billing.api.DirectInvoicing;
import com.nabd.hms.billing.dto.CheckoutRequest;
import com.nabd.hms.billing.dto.LineItemRequest;
import com.nabd.hms.billing.dto.PaymentRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** PHL-057: billing.api.DirectInvoicing over CheckoutService's standalone invoice. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DirectInvoicingService implements DirectInvoicing {

    private final CheckoutService checkout;

    DirectInvoicingService(CheckoutService checkout) {
        this.checkout = checkout;
    }

    @Override
    public Issued invoice(UUID tenantId, UUID staffId, String ip, UUID patientId, List<String> chargeCodes, List<Payment> payments) {
        List<LineItemRequest> items = chargeCodes.stream().map(c -> new LineItemRequest(c, null, null, 1, null, null, null, null, null, null, null, null)).toList();
        List<PaymentRequest> pay = payments.stream().map(p -> new PaymentRequest(p.method(), p.amount(), p.reference())).toList();
        var inv = checkout.directInvoice(tenantId, staffId, ip, patientId, new CheckoutRequest(items, null, null, null, null, pay));
        return new Issued(inv.id(), inv.invoiceNumber(), inv.total(), inv.currency());
    }
}
