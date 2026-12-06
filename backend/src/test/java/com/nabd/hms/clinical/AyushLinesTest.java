package com.nabd.hms.clinical;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-057: golden print text of remedy and herbal lines, and the line-kind routing flag. */
class AyushLinesTest {

    @Test
    void remedyLinePrintsPotencyFormAndRepetition() {
        AyushLines.Printed p = AyushLines.printed("homeopathic", "Pulsatilla",
                "{\"name\":\"Pulsatilla\",\"potency\":\"200C\",\"form\":\"globules\",\"repetition\":\"4 pills once weekly x 4\"}", null);
        assertThat(p.name()).isEqualTo("Pulsatilla 200C");
        assertThat(p.details()).isEqualTo("Form: globules   Repetition: 4 pills once weekly x 4");
    }

    @Test
    void herbalLinePrintsDoseAnupanaTimingDuration() {
        AyushLines.Printed p = AyushLines.printed("ayurvedic", "x", null,
                "{\"formulationId\":\"6f1c0b2e-3d0f-4a52-8d63-0e1f0a7b9c11\",\"formulationName\":\"Triphala churna\",\"dose\":\"5 g\",\"anupana\":\"warm water\",\"timing\":\"at bedtime\",\"duration\":\"30 days\"}");
        assertThat(p.name()).isEqualTo("Triphala churna");
        assertThat(p.details()).isEqualTo("Dose: 5 g   Anupana: warm water   Timing: at bedtime   Duration: 30 days");
    }

    @Test
    void herbalLineWithoutOptionalPartsOmitsThem() {
        AyushLines.Printed p = AyushLines.printed("ayurvedic", "x", null,
                "{\"formulationId\":\"6f1c0b2e-3d0f-4a52-8d63-0e1f0a7b9c11\",\"formulationName\":\"Ashwagandha\",\"dose\":\"3 g\",\"anupana\":null,\"timing\":null,\"duration\":\"14 days\"}");
        assertThat(p.details()).isEqualTo("Dose: 3 g   Duration: 14 days");
    }

    @Test
    void allopathicLineHasNoAyushPrint() {
        assertThat(AyushLines.printed("allopathic", "Amoxicillin", null, null)).isNull();
        assertThat(AyushLines.printed(null, "Amoxicillin", null, null)).isNull();
    }

    @Test
    void onlyAyushKindsSkipTheAllopathicRules() {
        assertThat(AyushLines.isAyush("homeopathic")).isTrue();
        assertThat(AyushLines.isAyush("ayurvedic")).isTrue();
        assertThat(AyushLines.isAyush("allopathic")).isFalse();
        assertThat(AyushLines.isAyush(null)).isFalse();
    }

    @Test
    void theAllergyTextIsOneCanonicalValueForCreateAndRecheck() { // Opus M2
        assertThat(AyushLines.allergyText("  honey ")).isEqualTo("honey");
        assertThat(AyushLines.allergyText("  ")).isNull();
        assertThat(AyushLines.allergyText(null)).isNull();
    }
}
