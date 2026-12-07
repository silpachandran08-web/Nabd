package com.nabd.hms.engagement;

import com.nabd.hms.organization.api.ComplianceLightProvider;
import com.nabd.hms.patient.api.PrivacyRequests;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ADM-033 + COM-058: "Patient requests" = the data-subject requests (PLT-047) and the complaints (COM-058) together. Red: a privacy request or privacy complaint
 * past its legal due date, or a complaint past its deadline at the top level (nobody left to escalate to). Amber: something due soon, past its level's deadline
 * (the SLA job escalates it next pass) or escalated. Otherwise green.
 */
@Component
class PatientRequestsLight implements ComplianceLightProvider {

    private final PrivacyRequests requests;
    private final ComplaintService complaints;

    PatientRequestsLight(PrivacyRequests requests, ComplaintService complaints) {
        this.requests = requests;
        this.complaints = complaints;
    }

    static Light rule(PrivacyRequests.Health dsr, ComplaintService.Health c) {
        List<String> parts = new ArrayList<>();
        if (dsr.overdue() > 0) parts.add(dsr.overdue() + " privacy request(s) past the legal due date");
        if (c.pastStatutory() > 0) parts.add(c.pastStatutory() + " privacy complaint(s) past the legal limit");
        if (c.exhausted() > 0) parts.add(c.exhausted() + " complaint(s) past their deadline at the top level");
        if (dsr.dueSoon() > 0) parts.add(dsr.dueSoon() + " privacy request(s) due soon");
        if (c.pastSla() > 0) parts.add(c.pastSla() + " complaint(s) past their deadline");
        if (c.escalated() > 0) parts.add(c.escalated() + " complaint(s) escalated");
        boolean legal = dsr.overdue() > 0 || c.pastStatutory() > 0;
        boolean red = legal || c.exhausted() > 0;
        boolean amber = dsr.dueSoon() > 0 || c.pastSla() > 0 || c.escalated() > 0;
        int open = dsr.open() + c.open();
        String summary = !parts.isEmpty() ? String.join(", ", parts) : open == 0 ? "No open patient requests or complaints" : open + " open, none late";
        return new Light("patient_requests", red ? RED : amber ? AMBER : GREEN, summary, legal ? "/compliance" : "/growth");
    }

    @Override
    public String code() {
        return "patient_requests";
    }

    @Override
    public String fixUrl() {
        return "/compliance";
    }

    @Override
    public Light light() {
        return rule(requests.health(), complaints.health());
    }
}
