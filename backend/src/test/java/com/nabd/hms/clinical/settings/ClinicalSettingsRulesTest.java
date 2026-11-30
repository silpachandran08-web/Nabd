package com.nabd.hms.clinical.settings;

import com.nabd.hms.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** CLN-011: resolution order doctor > clinic > Nabd, PATCH flattening/validation and change detection. */
class ClinicalSettingsRulesTest {

    @Test
    void eachFieldResolvesDoctorThenClinicThenNabd() {
        var r = ClinicalSettingsRules.resolve(
                Map.of("consultMinutes", 10, "noteSections", List.of("subjective", "assessment", "plan")),
                Map.of("consultMinutes", 20));
        assertThat(r.values()).containsEntry("consultMinutes", 20)
                .containsEntry("noteSections", List.of("subjective", "assessment", "plan"))
                .containsEntry("defaultFollowUpDays", 7).containsEntry("rxPrint.language", "en");
        assertThat(r.source()).containsEntry("consultMinutes", "doctor").containsEntry("noteSections", "clinic")
                .containsEntry("defaultFollowUpDays", "nabd");
        assertThat(ClinicalSettingsRules.resolve(Map.of(), Map.of()).source().values()).containsOnly("nabd");

        Map<String, Object> view = ClinicalSettingsRules.view(r);
        assertThat(view.get("rxPrint")).isEqualTo(Map.of("genericFirst", false, "language", "en"));
        assertThat(view).containsKey("source");
    }

    @Test
    void patchFlattensValidatesAndKeepsSoapOrder() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("noteSections", List.of("plan", "subjective"));
        body.put("rxPrint", Map.of("genericFirst", true, "language", "ar"));
        body.put("defaultFollowUpDays", null);
        Map<String, Object> p = ClinicalSettingsRules.patch(body);
        assertThat(p).containsEntry("noteSections", List.of("subjective", "plan")).containsEntry("rxPrint.genericFirst", true)
                .containsEntry("rxPrint.language", "ar").containsEntry("defaultFollowUpDays", null);

        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("consultMinutes", 4), Map.of("consultMinutes", 121),
                Map.of("consultMinutes", 10.5), Map.of("consultMinutes", "10"), Map.of("defaultFollowUpDays", 366),
                Map.of("noteSections", List.of()), Map.of("noteSections", List.of("vitals")), Map.of("rxPrint", Map.of("language", "fr")),
                Map.of("rxPrint", Map.of("genericFirst", "yes")), Map.of("rxPrint", "x"), Map.of("theme", "dark"))) {
            assertThatThrownBy(() -> ClinicalSettingsRules.patch(bad)).as(bad.toString()).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void applyReportsOnlyFieldsThatChanged() {
        Map<String, Object> stored = new HashMap<>(Map.of("consultMinutes", 10));
        assertThat(ClinicalSettingsRules.apply(stored, Map.of("consultMinutes", 10))).isEmpty();
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("consultMinutes", null);
        patch.put("defaultFollowUpDays", 14);
        assertThat(ClinicalSettingsRules.apply(stored, patch)).containsExactly("consultMinutes", "defaultFollowUpDays");
        assertThat(stored).isEqualTo(Map.of("defaultFollowUpDays", 14));
        assertThat(ClinicalSettingsRules.apply(stored, Map.of("consultMinutes", 5))).containsExactly("consultMinutes");
    }
}
