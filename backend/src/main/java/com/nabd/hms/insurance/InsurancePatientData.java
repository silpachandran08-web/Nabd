package com.nabd.hms.insurance;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-048-D1: the insurance module's patient tables were declared by no module, so export and erasure skipped them. */
@Component
class InsurancePatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "insurance";
    }

    @Override
    public List<Table> tables() {
        // retained, not deleted: visit_coverages (the insured visit's payer split) keeps pointing at the policy. DPO to review the kept member-id ciphertext.
        Table preauths = Table.of("preauth_requests").retain("tax"); // FIN-037: claims paperwork is kept with the invoice for the tax period
        return List.of(Table.of("patient_policies").omit("member_id_enc", "policy_number_enc", "card_document_ids").retain("tax"), preauths,
                Table.child("preauth_events", "preauth_id", preauths).retain("tax"));
    }
}
