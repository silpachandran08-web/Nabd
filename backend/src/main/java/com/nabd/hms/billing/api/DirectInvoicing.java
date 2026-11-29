package com.nabd.hms.billing.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * PHL-057: how the lab front desk bills a walk-in that has no visit: one invoice for the patient, one line per price-list head, tax by
 * the tax engine from each head, payments taken with it. Runs in the caller's transaction, so the order and the invoice commit together.
 */
public interface DirectInvoicing {

    /** @param method cash, card, upi or other */
    record Payment(String method, BigDecimal amount, String reference) {
    }

    record Issued(UUID invoiceId, String invoiceNumber, BigDecimal total, String currency) {
    }

    /** The payments, when given, must add up to the invoice total (422 payment-mismatch); none leaves the invoice open. */
    Issued invoice(UUID tenantId, UUID staffId, String ip, UUID patientId, List<String> chargeCodes, List<Payment> payments);
}
