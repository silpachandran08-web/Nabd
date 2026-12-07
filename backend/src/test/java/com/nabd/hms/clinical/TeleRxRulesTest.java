package com.nabd.hms.clinical;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-060: the TPG 2020 tele-Rx rule matrix (modality x first/follow-up x list) and the fail-closed paths. The drug terms are the story's
 * own acceptance examples (amoxicillin List A, alprazolam prohibited) or synthetic ("t60ob" List O, "t60bb" List B): test input only,
 * not clinical content.
 */
class TeleRxRulesTest {

    private static SafetyDictionary dict(String region, SafetyDictionary.Entry... tele) {
        return SafetyDictionary.fromEntries(region, 3, null, null, List.of(tele), Map.of("en", "x"));
    }

    private static SafetyDictionary.Entry e(String list, String value) {
        return new SafetyDictionary.Entry(SafetyDictionary.KIND_TELE_RX, list, "term", value, null, List.of());
    }

    private static final SafetyDictionary IN = dict("IN", e("list_o", "t60ob"), e("list_a", "amoxicillin"), e("list_b", "t60bb"),
            e("prohibited", "alprazolam"), e("prohibited", "t60narc"));

    private static final String[] MODALITIES = {"video", "audio", "text"};
    private static final String[] TYPES = {"first", "follow_up"};

    private static RxSafetyService.Finding eval(SafetyDictionary d, String drug, String modality, String type) {
        return TeleRxRules.evaluate(d, drug, null, null, new TeleRxRules.Context(modality, type));
    }

    @Test
    void listOIsAllowedInEveryModalityAndConsultType() {
        for (String m : MODALITIES) {
            for (String t : TYPES) {
                assertThat(eval(IN, "t60ob 10 mg", m, t)).as("%s %s", m, t).isNull();
            }
        }
    }

    @Test
    void listAIsAllowedOnVideoAndOnAnyFollowUpButNotOnAudioOrTextFirstConsult() {
        for (String m : MODALITIES) {
            for (String t : TYPES) {
                boolean allowed = "video".equals(m) || "follow_up".equals(t);
                RxSafetyService.Finding f = eval(IN, "Amoxicillin 500 mg", m, t);
                if (allowed) {
                    assertThat(f).as("%s %s", m, t).isNull();
                } else {
                    assertThat(f).as("%s %s", m, t).isNotNull();
                    assertThat(f.kind()).isEqualTo("tele_rx");
                    assertThat(f.tier()).isEqualTo("hard_stop");
                    assertThat(f.requiresDecision()).as("not overridable").isFalse();
                }
            }
        }
        assertThat(eval(IN, "Amoxicillin 500 mg", "audio", "first").message())
                .isEqualTo("Not permitted on audio for a first consult (TPG 2020 List A)");
    }

    @Test
    void listBIsAllowedOnlyOnAFollowUp() {
        for (String m : MODALITIES) {
            assertThat(eval(IN, "t60bb", m, "follow_up")).as(m).isNull();
            assertThat(eval(IN, "t60bb", m, "first")).as(m).isNotNull();
        }
        assertThat(eval(IN, "t60bb", "video", "first").message()).isEqualTo("Not permitted on video for a first consult (TPG 2020 List B)");
    }

    @Test
    void aProhibitedMedicineIsBlockedEverywhereWhateverTheModalityOrConsultType() {
        for (String m : MODALITIES) {
            for (String t : TYPES) {
                RxSafetyService.Finding f = eval(IN, "Alprazolam 0.25 mg", m, t);
                assertThat(f).as("%s %s", m, t).isNotNull();
                assertThat(f.tier()).isEqualTo("hard_stop");
                assertThat(f.requiresDecision()).isFalse();
                assertThat(f.message()).contains("Prohibited");
            }
        }
    }

    @Test
    void prohibitedInTheBrandOrGenericTextBlocksEvenWhenTheTypedNameIsBenign() {
        assertThat(TeleRxRules.evaluate(IN, "t60ob", "Some Brand t60narc", null, new TeleRxRules.Context("video", "follow_up"))).isNotNull();
        assertThat(TeleRxRules.evaluate(IN, "t60ob", null, "t60ob + t60narc", new TeleRxRules.Context("video", "follow_up"))).isNotNull();
    }

    // ── fail closed ──

    @Test
    void aMedicineOnNoListIsBlocked() {
        RxSafetyService.Finding f = eval(IN, "Zzzunlisted 5 mg", "video", "follow_up");
        assertThat(f).isNotNull();
        assertThat(f.tier()).isEqualTo("hard_stop");
        assertThat(f.message()).contains("Not on any tele-Rx list");
    }

    @Test
    void aDictionaryWithNoTeleRxContentBlocksEveryMedicineEvenListOAndVideoFollowUp() {
        SafetyDictionary empty = dict("IN");
        for (String drug : new String[] {"t60ob", "Amoxicillin", "Paracetamol 500 mg"}) {
            assertThat(eval(empty, drug, "video", "follow_up")).as(drug).isNotNull();
        }
    }

    @Test
    void aCombinationIsJudgedPerComponentAndAnUnlistedComponentBlocksIt() {
        assertThat(eval(IN, "t60ob + amoxicillin", "video", "first")).isNull();
        assertThat(eval(IN, "t60ob + Zzzunlisted", "video", "first")).as("one unclassified component").isNotNull();
        assertThat(eval(IN, "t60ob + t60bb", "video", "first")).as("one component needs a follow-up").isNotNull();
        assertThat(eval(IN, "t60ob and alprazolam", "video", "follow_up")).as("one component prohibited").isNotNull();
    }

    @Test
    void aCodedLineIsJudgedOnItsGenericNames() {
        assertThat(TeleRxRules.evaluate(IN, "Brandname", null, "Amoxicillin", new TeleRxRules.Context("video", "first"))).isNull();
        assertThat(TeleRxRules.evaluate(IN, "Brandname", null, "Amoxicillin + Zzzunlisted", new TeleRxRules.Context("video", "first"))).isNotNull();
    }

    @Test
    void unknownModalityIsAudioAndUnknownConsultTypeIsAFirstConsult() {
        assertThat(eval(IN, "amoxicillin", null, null)).isNotNull();
        assertThat(eval(IN, "amoxicillin", null, "follow_up")).as("a follow-up is allowed on any modality").isNull();
        assertThat(eval(IN, "t60bb", "video", null)).isNotNull();
    }

    @Test
    void aRegionWithoutTpgRulesIsNotJudgedByThem() {
        assertThat(TeleRxRules.evaluate(dict("SA"), "anything", null, null, new TeleRxRules.Context("audio", "first", false))).isNull();
    }

    @Test
    void stemEntriesMatchAnywhereInTheName() {
        SafetyDictionary stems = dict("IN", new SafetyDictionary.Entry(SafetyDictionary.KIND_TELE_RX, "prohibited", "stem", "t60mor", null, List.of()));
        assertThat(eval(stems, "xt60morphine", "video", "follow_up").message()).contains("Prohibited");
    }
}
