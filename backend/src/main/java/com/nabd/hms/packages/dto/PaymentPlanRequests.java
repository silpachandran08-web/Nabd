package com.nabd.hms.packages.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class PaymentPlanRequests {

    private PaymentPlanRequests() {
    }

    /** FIN-026: channel is how the patient agreed (the patient-edge relay sends 'whatsapp'); evidenceRef is the message or link reference, never PHI. */
    public record Agree(@NotNull @Pattern(regexp = "whatsapp|desk") String channel, @Size(max = 120) String evidenceRef) {
    }

    /** FIN-026: collect one instalment at the desk, by any method. */
    public record PayInstalment(@NotNull @Pattern(regexp = "cash|card|upi|other") String method, @Size(max = 100) String reference) {
    }
}
