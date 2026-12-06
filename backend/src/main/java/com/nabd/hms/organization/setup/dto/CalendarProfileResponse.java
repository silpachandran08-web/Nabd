package com.nabd.hms.organization.setup.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/** ADM-029: {@code saved} false = the clinic never saved a profile and these are its region's defaults. Hijri is Umm al-Qura; a moon-sighting month can differ by one day. */
@Schema(name = "CalendarProfileResponse")
public record CalendarProfileResponse(List<String> weekendDays, FridayBreak fridayBreak, boolean showHijri, String hijriVariant, int profileVersion, boolean saved) {

    @Schema(name = "CalendarFridayBreakResponse")
    public record FridayBreak(String from, String to) {
    }
}
