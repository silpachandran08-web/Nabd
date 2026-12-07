package com.nabd.hms.engagement;

import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import com.nabd.hms.patient.api.PrivacyRequests;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-033 + COM-058: the patient-requests light (no Docker). A privacy request past its statutory date is red and links to the privacy queue; a complaint past its deadline is amber; at the top level it is red. */
class Adm033PatientRequestsLightTest {

    private static ComplaintService.Health c(int open, int pastSla, int escalated, int exhausted, int pastStatutory) {
        return new ComplaintService.Health(open, pastSla, escalated, exhausted, pastStatutory);
    }

    @Test
    void aDataSubjectRequestPastItsDueDateIsRedAndLinksToThePrivacyQueue() {
        Light l = PatientRequestsLight.rule(new PrivacyRequests.Health(2, 0, 1), c(0, 0, 0, 0, 0));
        assertThat(l.status()).isEqualTo("red");
        assertThat(l.fixUrl()).isEqualTo("/compliance");
        assertThat(l.summary()).contains("1 privacy request(s) past the legal due date");
    }

    @Test
    void complaintsPastTheirDeadlineAreAmberTopLevelOnesRedAndAPrivacyComplaintPastTheLawIsRed() {
        assertThat(PatientRequestsLight.rule(new PrivacyRequests.Health(0, 0, 0), c(1, 1, 0, 0, 0)).status()).isEqualTo("amber");
        assertThat(PatientRequestsLight.rule(new PrivacyRequests.Health(0, 0, 0), c(1, 0, 1, 0, 0)).status()).as("escalated").isEqualTo("amber");
        assertThat(PatientRequestsLight.rule(new PrivacyRequests.Health(0, 0, 0), c(1, 1, 1, 1, 0)).status()).isEqualTo("red");
        Light legal = PatientRequestsLight.rule(new PrivacyRequests.Health(0, 0, 0), c(1, 0, 1, 0, 1));
        assertThat(legal.status()).isEqualTo("red");
        assertThat(legal.fixUrl()).isEqualTo("/compliance");
    }

    @Test
    void dueSoonIsAmberAndNothingLateIsGreen() {
        assertThat(PatientRequestsLight.rule(new PrivacyRequests.Health(1, 1, 0), c(0, 0, 0, 0, 0)).status()).isEqualTo("amber");
        assertThat(PatientRequestsLight.rule(new PrivacyRequests.Health(0, 0, 0), c(0, 0, 0, 0, 0))).extracting(Light::status, Light::summary).containsExactly("green", "No open patient requests or complaints");
        assertThat(PatientRequestsLight.rule(new PrivacyRequests.Health(1, 0, 0), c(2, 0, 0, 0, 0))).extracting(Light::status, Light::summary).containsExactly("green", "3 open, none late");
    }
}
