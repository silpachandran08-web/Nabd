package com.nabd.hms.organization.setup.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** ADM-029: weekendDays are full lowercase English day names (at most three); fridayBreak is the Jumu'ah window, absent for none. */
@Schema(name = "CalendarProfileRequest")
public record CalendarProfileRequest(@NotNull @Size(max = 3) List<@Pattern(regexp = "^(monday|tuesday|wednesday|thursday|friday|saturday|sunday)$", flags = Pattern.Flag.CASE_INSENSITIVE) String> weekendDays,
                                     @Valid FridayBreak fridayBreak,
                                     @NotNull Boolean showHijri) {

    @Schema(name = "CalendarFridayBreakRequest")
    public record FridayBreak(@NotNull @Pattern(regexp = "^([01]\\d|2[0-3]):[0-5]\\d$") String from,
                              @NotNull @Pattern(regexp = "^([01]\\d|2[0-3]):[0-5]\\d$") String to) {
    }
}
