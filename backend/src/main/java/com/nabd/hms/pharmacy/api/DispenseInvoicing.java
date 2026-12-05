package com.nabd.hms.pharmacy.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * PHL-014: how the pharmacy gets a dispense billed. Billing owns the invoice, its lines, tax and payments; the pharmacy owns the
 * dispense and its batches. The call runs in the dispense's transaction, so the invoice, the stock movements and the dispense commit
 * together or not at all. The invoice goes through the same Rx gate and stock path as a counter sale (PHL-001, PHL-003).
 */
public interface DispenseInvoicing {

    /** One stocked line: the price-list code of the item and the prescription line it fills; @param scheduleAckReason the pharmacist's
     *  second confirmation of a scheduled class (PHL-023), null when the class asks for none */
    record Line(String chargeCode, int qty, UUID prescriptionItemId, String scheduleAckReason) {
    }

    /** @param method cash, card, upi or other */
    record Payment(String method, BigDecimal amount, String reference) {
    }

    record Issued(UUID invoiceId, String invoiceNumber) {
    }

    /** Bills the lines (the invoice carries the prescription's patient) and settles the payments, which must add up to the total. */
    Issued invoice(UUID staffId, String ip, List<Line> lines, List<Payment> payments);

    /** PHL-036: the same counter sale for a bill made offline; the invoice also records the device, its provisional number and the time of the sale. */
    Issued invoiceOffline(UUID staffId, String ip, List<Line> lines, List<Payment> payments, String deviceId, String provisionalNo, java.time.Instant soldAt);
}
