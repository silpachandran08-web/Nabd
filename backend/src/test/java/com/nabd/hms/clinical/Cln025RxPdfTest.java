package com.nabd.hms.clinical;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-025: the PDF sections, the unrouted bytes unchanged, and the template lint (no discount, ad or pharmacy suggestion). */
class Cln025RxPdfTest {

    @Test
    void routedLinesPrintUnderHereAndOutsideHeadingsAndUnroutedBytesAreUnchanged() {
        RxPdf.Sheet s = Cln023RxPdfTest.in(null);
        RxPdf.Medicine a = RxPdf.medicine("Paracetamol 500 mg tablet", null, "Dose: 1 tab", null, true);
        RxPdf.Medicine b = RxPdf.medicine("Amoxicillin 500 mg capsule", null, "Dose: 1 cap", null, true);
        RxPdf.Sheet routed = new RxPdf.Sheet(s.clinicName(), s.clinicPhone(), s.doctorName(), s.registrationNo(), s.council(), s.signature(), s.patientName(), s.ageSex(), s.issuedOn(),
                s.validUntil(), s.allergies(), List.of(a.in(true), b.in(false)), s.signedAt(), s.qrText(), s.reference());
        String text = new String(RxPdf.render(routed, false), StandardCharsets.ISO_8859_1);
        assertThat(text).contains("(Dispensed here)").contains("(Buy outside)");
        assertThat(text.indexOf("(Dispensed here)")).isLessThan(text.indexOf("Paracetamol")).isLessThan(text.indexOf("(Buy outside)"));
        assertThat(text.indexOf("(Buy outside)")).isLessThan(text.indexOf("Amoxicillin"));

        byte[] plain = RxPdf.render(s, false);
        assertThat(new String(plain, StandardCharsets.ISO_8859_1)).doesNotContain("Dispensed here").doesNotContain("Buy outside");

        // template lint: nothing promotional or pharmacy-suggesting on a routed sheet
        assertThat(text.toLowerCase()).doesNotContain("discount").doesNotContain("% off").doesNotContain("offer").doesNotContain("coupon")
                .doesNotContain("advert").doesNotContain("recommended pharmacy").doesNotContain("nearest pharmacy").doesNotContain("order online");
    }
}
