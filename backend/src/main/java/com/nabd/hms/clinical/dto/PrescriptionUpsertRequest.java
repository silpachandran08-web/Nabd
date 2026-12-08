package com.nabd.hms.clinical.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.List;

/** teleModality (CLN-060, optional): how a teleconsult is actually being held (video | audio | text), used by the tele-Rx drug-list
 * rules. Absent = keep what is recorded (a teleconsult booked as video counts as video). Ignored on an ordinary visit. */
public record PrescriptionUpsertRequest(@NotNull @Valid List<PrescriptionItemRequest> items,
                                        @Pattern(regexp = "video|audio|text", flags = Pattern.Flag.CASE_INSENSITIVE) String teleModality) {
}
