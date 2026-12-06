package com.nabd.hms.engagement.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

/** COM-055: snoozeDays applies to no_answer (the try-again date; the row stays) and snoozed (the row leaves the list until then); appointmentId names the visit a 'booked' call ended in (omitted = the patient's next scheduled one). */
public record CallOutcomeRequest(@NotNull @Pattern(regexp = "booked|declined|no_answer|wrong_number|snoozed|closed") String outcome,
                                 @Min(1) @Max(90) Integer snoozeDays, UUID appointmentId) {
}
