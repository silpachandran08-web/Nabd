package com.nabd.hms.organization.api;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * ADM-033: one light of the owner's compliance health card, computed by the module that owns the data (so no module reads another's tables). Every module that
 * has something to say implements this as a bean; the card (organization.health) runs each in its own tenant transaction with the clinic bound and gives it
 * 500 ms, so a provider must be read-only and quick. A provider that throws or is late shows as 'unknown'.
 */
public interface ComplianceLightProvider {

    String GREEN = "green", AMBER = "amber", RED = "red", UNKNOWN = "unknown";

    /** @param status green, amber, red or unknown; @param summary plain words with counts, never a patient; @param fixUrl where the owner goes to fix it (or read more) */
    @Schema(name = "Adm033ComplianceLight")
    record Light(String code, String status, String summary, String fixUrl) {
    }

    /** One of the nine card codes: licences, tax_registration, dpa, data_residency, retention, consent_coverage, patient_requests, message_templates, breach_drill. */
    String code();

    /** Where the owner goes when this light is not green (used for the 'unknown' fallback too). */
    String fixUrl();

    Light light();
}
