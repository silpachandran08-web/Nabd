package com.nabd.hms.clinical.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.LocalDate;

/** icd10Code (IDC-028): the structured diagnosis code, e.g. "B20" or "F32.1"; the sensitivity floor is read from it, not from the text. */
public record ConditionWriteRequest(@NotBlank String condition, LocalDate reviewDueDate,
                                    @Pattern(regexp = "|[A-Za-z]\\d{2}(\\.[0-9A-Za-z]{1,4})?", message = "must be an ICD-10 code such as B20 or F32.1") String icd10Code) {
}
