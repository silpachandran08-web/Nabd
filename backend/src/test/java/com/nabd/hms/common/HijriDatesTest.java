package com.nabd.hms.common;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-029: golden Umm al-Qura conversions 1446-1450 AH (the same values Intl islamic-umalqura gives, which the staff-web helper uses). */
class HijriDatesTest {

    private static final Locale AR = Locale.forLanguageTag("ar");

    @Test
    void goldenEnglish() {
        assertThat(HijriDates.hijri(LocalDate.of(2024, 8, 1), Locale.ENGLISH)).isEqualTo("26 Muharram 1446 AH");
        assertThat(HijriDates.hijri(LocalDate.of(2025, 6, 26), Locale.ENGLISH)).isEqualTo("1 Muharram 1447 AH");
        assertThat(HijriDates.hijri(LocalDate.of(2026, 6, 21), Locale.ENGLISH)).isEqualTo("6 Muharram 1448 AH");
        assertThat(HijriDates.hijri(LocalDate.of(2027, 3, 10), Locale.ENGLISH)).isEqualTo("2 Shawwal 1448 AH");
        assertThat(HijriDates.hijri(LocalDate.of(2028, 1, 1), Locale.ENGLISH)).startsWith("4 Sha").endsWith("n 1449 AH");
        assertThat(HijriDates.hijri(LocalDate.of(2029, 5, 5), Locale.ENGLISH)).startsWith("21 Dhu").endsWith("1450 AH");
    }

    @Test
    void goldenArabic() {
        assertThat(HijriDates.hijri(LocalDate.of(2025, 6, 26), AR)).contains("محرم").contains("1447");
        assertThat(HijriDates.hijri(LocalDate.of(2027, 3, 10), AR)).contains("شوال").contains("1448");
    }

    @Test
    void dualShowsBothCalendarsOnlyWhenOn() {
        assertThat(HijriDates.dual(LocalDate.of(2026, 6, 21), true, Locale.ENGLISH)).isEqualTo("21 Jun 2026 (6 Muharram 1448 AH)");
        assertThat(HijriDates.dual(LocalDate.of(2026, 6, 21), false, Locale.ENGLISH)).isEqualTo("21 Jun 2026");
    }
}
