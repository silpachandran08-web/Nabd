package com.nabd.hms.clinical;

import com.nabd.hms.support.Hazard;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.nabd.hms.clinical.AllergyModels.AllergyRow;
import static org.assertj.core.api.Assertions.assertThat;

/** CLN-021 spec tests, pure: (1) coded vs text equivalence over EVERY class and term of the shipped IN and SA dictionaries
 * (the only catalogue in the repo; the real drug master is loaded by import), (2) India print generic-first with/without brand. */
@Hazard("H-09")
class Cln021CodedTextEquivalenceTest {

    final RxSafetyService safety = new LocalRulesRxSafetyService();

    private List<RxSafetyService.Finding> allergy(SafetyDictionary dict, String drug, DrugCoding.Codes codes, AllergyRow a) {
        return safety.checkLine(drug, null, codes, List.of(a), null, dict, java.time.LocalDate.of(2026, 1, 1)).stream()
                .filter(f -> RxSafetyChecks.KIND_ALLERGY.equals(f.kind())).toList();
    }

    @Test
    void aCodedClassAllergyAndTheTextAllergyGiveTheSameVerdictForEveryTermOfEveryDictionaryClass() {
        int checked = 0;
        for (SafetyDictionary dict : new SafetyDictionary[]{SafetyDictionaryFixtures.IN, SafetyDictionaryFixtures.SA}) {
            for (AllergyDrugClasses.DrugClass c : dict.classes()) {
                List<String> drugs = new ArrayList<>(c.terms());
                c.stems().forEach(s -> drugs.add(s + "x 500 mg")); // a stem matches anywhere in a word
                for (String severity : new String[]{"mild", "moderate", "severe"}) {
                    AllergyRow text = LocalRulesRxSafetyServiceTest.coded(c.id(), severity, null, null);
                    AllergyRow coded = LocalRulesRxSafetyServiceTest.coded(c.id(), severity, null, c.id());
                    DrugCoding.Codes line = new DrugCoding.Codes(Set.of(), Set.of(c.id()));
                    for (String drug : drugs) {
                        List<RxSafetyService.Finding> byText = allergy(dict, drug, null, text);
                        // coded allergy + coded line: the brand must not need to be known, so use a name no dictionary knows
                        List<RxSafetyService.Finding> byCode = allergy(dict, "Zzqx-unlisted", line, coded);
                        assertThat(byText).as("%s %s text %s", dict.region(), c.id(), drug).hasSize(1);
                        assertThat(byCode).as("%s %s coded", dict.region(), c.id()).hasSize(1);
                        assertThat(byCode.get(0)).as("%s %s/%s", dict.region(), c.id(), drug).isEqualTo(byText.get(0));
                        // and coded allergy + coded line + a dictionary-known name: still exactly one finding, same verdict
                        assertThat(allergy(dict, drug, line, coded)).containsExactly(byText.get(0));
                        checked++;
                    }
                }
            }
        }
        assertThat(checked).isGreaterThan(100);
    }

    @Test
    void aCodedAllergyNeverFiresForALineCodedToAnotherClassOrIngredient() {
        SafetyDictionary dict = SafetyDictionaryFixtures.IN;
        AllergyRow coded = LocalRulesRxSafetyServiceTest.coded("Penicillin", "severe", "ing-a", "cls-a");
        DrugCoding.Codes other = new DrugCoding.Codes(Set.of("ing-b"), Set.of("cls-b"));
        assertThat(allergy(dict, "Zzqx-unlisted", other, coded)).isEmpty();
        assertThat(allergy(dict, "Zzqx-unlisted", new DrugCoding.Codes(Set.of("ing-a"), Set.of()), coded)).hasSize(1);
        assertThat(allergy(dict, "Zzqx-unlisted", null, coded)).isEmpty(); // uncoded line: text only
    }

    @Test
    void indiaPrintIsGenericFirstWithBrandInBracketsOnlyWhenChosen_gccKeepsTheNameAsWritten() {
        assertThat(RxPdf.medicine("Amoxicillin 500 mg capsule", "Mox", "d", null, true).name()).isEqualTo("Amoxicillin 500 mg capsule (Mox)");
        assertThat(RxPdf.medicine("Amoxicillin 500 mg capsule", null, "d", null, true).name()).isEqualTo("Amoxicillin 500 mg capsule");
        assertThat(RxPdf.medicine("Amoxicillin 500 mg capsule", "  ", "d", null, true).name()).isEqualTo("Amoxicillin 500 mg capsule");
        RxPdf.Medicine gcc = RxPdf.medicine("Amoxicillin 500 mg capsule", "Amosa", "d", null, false);
        assertThat(gcc.name()).isEqualTo("Amoxicillin 500 mg capsule");
        assertThat(gcc.details()).startsWith("Brand: Amosa");
    }
}
