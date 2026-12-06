package com.nabd.hms.billing.document;

import com.nabd.hms.billing.CheckoutService;
import com.nabd.hms.billing.api.InvoiceLinks;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** COM-045: the invoice link of a WhatsApp package sale goes through the staff invoice send (IDC-015), after checking the patient can receive one. */
@Component
class InvoiceLinkSender implements InvoiceLinks {

    private final InvoiceSendService send;
    private final CheckoutService checkout;
    private final SecureDocumentLinks links;
    private final TenantContext tenantContext;

    InvoiceLinkSender(InvoiceSendService send, CheckoutService checkout, SecureDocumentLinks links, TenantContext tenantContext) {
        this.send = send;
        this.checkout = checkout;
        this.links = links;
        this.tenantContext = tenantContext;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean send(UUID staffId, UUID invoiceId) {
        UUID patientId = checkout.getInvoice(tenantContext.current(), invoiceId).patientId();
        if (patientId == null || !links.canReceiveLinks(patientId)) {
            return false;
        }
        send.send(staffId, null, invoiceId, null, null);
        return true;
    }
}
