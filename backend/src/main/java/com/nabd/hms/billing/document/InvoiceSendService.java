package com.nabd.hms.billing.document;

import com.nabd.hms.billing.CheckoutService;
import com.nabd.hms.billing.dto.InvoiceResponse;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.SecureDocumentLinks;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/** IDC-015: staff send the A4 invoice PDF to the patient (or their guardian) as an OTP-protected secure link, same recipient rules as the Rx and claim-pack sends. */
@Service
class InvoiceSendService {

    private final InvoiceRecordItems invoices;
    private final CheckoutService checkout;
    private final SecureDocumentLinks links;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final TenantContext tenantContext;

    InvoiceSendService(InvoiceRecordItems invoices, CheckoutService checkout, SecureDocumentLinks links, AuditService audit, ActorDirectory actors,
                       TenantContext tenantContext) {
        this.invoices = invoices;
        this.checkout = checkout;
        this.links = links;
        this.audit = audit;
        this.actors = actors;
        this.tenantContext = tenantContext;
    }

    @Transactional
    SecureDocumentLinks.Issued send(UUID staffId, String ip, UUID invoiceId, UUID recipientPatientId, String language) {
        UUID tenantId = tenantContext.current();
        InvoiceResponse inv = checkout.getInvoice(tenantId, invoiceId); // 404 for an unknown or foreign invoice
        if (inv.patientId() == null || invoices.find(invoiceId).isEmpty()) { // void and cancelled bills are not sent (same rule as the chat menu)
            throw new ApiException(HttpStatus.CONFLICT, "invoice-not-sendable", "Invoice cannot be sent", "Only an invoice of a patient that is not void or cancelled can be sent.");
        }
        UUID fileId = invoices.file(invoiceId);
        SecureDocumentLinks.Issued issued = links.issueForFile(staffId, ip, fileId, recipientPatientId == null ? inv.patientId() : recipientPatientId, language);
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(null);
        audit.record(tenantId, "staff", staffId, a == null ? "Unknown" : a.name(), a == null ? "Unknown" : a.role(), ip, "billing.invoice_sent", "invoice", invoiceId, null,
                Map.of("secureLinkId", issued.linkId()));
        return issued;
    }
}
