package com.nabd.hms.clinical;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * COM-047: what the patient typed or tapped in the pre-visit Flow. PATIENT-REPORTED, never verified: Core stores it sealed and shows it
 * labelled as such. No clinical interpretation is made of any field.
 */
@Schema(name = "IntakeAnswers")
record IntakeAnswers(
        @NotNull @Size(max = 5) List<@Pattern(regexp = "[a-z_]{1,30}") String> reasonChips,
        @Size(max = 200) String reasonText,
        @NotNull Boolean hasAllergies,
        @NotNull @Size(max = 10) List<@Size(min = 1, max = 100) String> allergies,
        @Size(max = 500) String medicines) {
}
