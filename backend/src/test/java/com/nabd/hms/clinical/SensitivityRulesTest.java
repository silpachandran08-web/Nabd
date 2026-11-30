package com.nabd.hms.clinical;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-028: the floor rules (department specialty, ICD-10 codes in free text). */
class SensitivityRulesTest {

    @Test
    void specialtyCodesMapToCategoriesWhateverTheirSpelling() {
        assertThat(SensitivityRules.forSpecialty("psychiatry")).containsExactly("mental_health");
        assertThat(SensitivityRules.forSpecialty(" Child Psychiatry ")).containsExactly("mental_health");
        assertThat(SensitivityRules.forSpecialty("sexual-health")).containsExactly("hiv_sti");
        assertThat(SensitivityRules.forSpecialty("IVF")).containsExactly("reproductive");
        assertThat(SensitivityRules.forSpecialty("de-addiction")).containsExactly("substance_use");
        assertThat(SensitivityRules.forSpecialty("medical genetics")).containsExactly("genetic");
        assertThat(SensitivityRules.forSpecialty("cardiology")).isEmpty();
        assertThat(SensitivityRules.forSpecialty(null)).isEmpty();
    }

    @Test
    void icdCodesInTextMapToCategories() {
        assertThat(SensitivityRules.forIcdText("F32.1 moderate depressive episode")).containsExactly("mental_health");
        assertThat(SensitivityRules.forIcdText("f10.2 alcohol dependence")).containsExactlyInAnyOrder("mental_health", "substance_use");
        assertThat(SensitivityRules.forIcdText("B20 HIV disease")).containsExactly("hiv_sti");
        assertThat(SensitivityRules.forIcdText("B24")).containsExactly("hiv_sti");
        assertThat(SensitivityRules.forIcdText("Z21 asymptomatic HIV")).containsExactly("hiv_sti");
        assertThat(SensitivityRules.forIcdText("O80 delivery; Z34.0 supervision")).containsExactly("reproductive");
        assertThat(SensitivityRules.forIcdText("Z30.0 contraception")).containsExactly("reproductive");
    }

    @Test
    void codesOutsideTheRulesAndCodeLikeWordsAreIgnored() {
        assertThat(SensitivityRules.forIcdText("B19 viral hepatitis, Z20 contact, Z40 surgery, J45 asthma")).isEmpty();
        assertThat(SensitivityRules.forIcdText("B25 cytomegalovirus")).isEmpty();
        assertThat(SensitivityRules.forIcdText("vitamin B12 low; room AF32; F321")).isEmpty();
        assertThat(SensitivityRules.forIcdText(null)).isEmpty();
        assertThat(SensitivityRules.forIcdText("  ")).isEmpty();
    }

    @Test
    void floorIsTheUnionOfSpecialtyAndCodes() {
        assertThat(SensitivityRules.floor("psychiatry", "B20")).containsExactly("hiv_sti", "mental_health");
        assertThat(SensitivityRules.floor(null, null)).isEmpty();
    }
}
