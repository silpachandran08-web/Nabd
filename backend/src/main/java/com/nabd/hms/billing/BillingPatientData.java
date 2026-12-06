package com.nabd.hms.billing;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-047: what the billing module hands over in a patient's data export (its own tables only; see PatientDataExporter). */
@Component
class BillingPatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "billing";
    }

    @Override
    public List<Table> tables() {
        Table invoices = Table.of("invoices").retain("tax");
        Table estimates = Table.of("estimates").retain("tax");
        return List.of(invoices,
                Table.child("invoice_line_items", "invoice_id", invoices).retain("tax"),
                Table.child("invoice_discounts", "invoice_id", invoices).retain("tax"),
                Table.child("invoice_payments", "invoice_id", invoices).omit("idempotency_key", "gateway_ref", "payer_ref").retain("tax"),
                Table.child("credit_notes", "invoice_id", invoices).retain("tax"),
                Table.child("refund_requests", "invoice_id", invoices).retain("tax"),
                Table.child("invoice_write_offs", "invoice_id", invoices).retain("tax"),
                Table.of("patient_advances").omit("gateway_ref").retain("tax"),
                Table.of("membership_enrolments", "holder_patient_id").retain("tax"), // FIN-031
                Table.of("membership_members").delete(),
                Table.of("membership_usage").retain("tax"),
                Table.of("claim_packs").retain("tax"),
                estimates,
                Table.child("estimate_items", "estimate_id", estimates).retain("tax"),
                Table.of("dues_reminders").omit("message_ref").delete());
    }
}
