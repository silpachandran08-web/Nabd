package com.nabd.hms.engagement;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-047: what the engagement module hands over in a patient's data export (its own tables only; see PatientDataExporter). */
@Component
class EngagementPatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "engagement";
    }

    @Override
    public List<Table> tables() {
        Table complaints = Table.of("complaints").retain("audit"); // COM-058: the grievance record stays for the regulator (the text is binary and never exported)
        return List.of(complaints, Table.child("complaint_events", "complaint_id", complaints).retain("audit"), Table.of("recall_orders").delete(), Table.of("engagement_checkins").delete(), Table.of("review_requests").delete(),
                Table.of("feedback_responses").delete(), // W17 CI: the patient's own answers; declared by no module
                Table.of("referral_codes").delete(), Table.of("referral_attributions", "referred_patient_id").delete()); // COM-059
    }
}
