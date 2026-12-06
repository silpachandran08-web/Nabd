package com.nabd.hms.exchange;

import com.nabd.hms.exchange.api.ClinicalFhir.Allergy;
import com.nabd.hms.exchange.api.ClinicalFhir.Document;
import com.nabd.hms.exchange.api.ClinicalFhir.HiType;
import com.nabd.hms.exchange.api.ClinicalFhir.LabReport;
import com.nabd.hms.exchange.api.ClinicalFhir.LabResult;
import com.nabd.hms.exchange.api.ClinicalFhir.Records;
import com.nabd.hms.exchange.api.ConsultFhir;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** QA S29 t2, IDC-056: edge cases on the pure mapper. Synthetic data only. */
class S29QaIdc056ClinicalFhirTest {

    private static final Instant T = Instant.parse("2026-03-01T05:00:00Z");

    private static Records with(List<LabResult> labs, List<LabReport> reps, List<Allergy> al, List<Document> docs) {
        ConsultFhir.Consult c = FhirFixtures.golden(1);
        return new Records(c.facility(), c.patient(), List.of(), labs, reps, al, List.of(), List.of(), docs);
    }

    private static String docText(String text) {
        Records r = with(List.of(), List.of(), List.of(), List.of(new Document(FhirFixtures.id("doc", 1), "visit_summary", "issued", T, text, List.of())));
        JsonNode d = FhirFixtures.ofType(FhirMapper.clinical(HiType.HEALTH_DOCUMENT_RECORD, r), "DocumentReference").get(0);
        return new String(Base64.getDecoder().decode(d.get("content").get(0).get("attachment").get("data").asString()), StandardCharsets.UTF_8);
    }

    @Test
    void aadhaarMaskBoundaries() {
        assertThat(docText("n 999900001111 e")).doesNotContain("999900001111").contains("XXXXXXXX1111");
        assertThat(docText("n 9999 0000 1111 e")).doesNotContain("9999 0000 1111");
        assertThat(docText("n 9999-0000-1111 e")).doesNotContain("9999-0000-1111");
        // 11 digits is not an Aadhaar: must stay readable (a lab value, a phone fragment)
        assertThat(docText("n 99990000111 e")).contains("99990000111");
        // 13 digits is not an Aadhaar: left alone (observation only)
        assertThat(docText("n 9999000011112 e")).contains("9999000011112");
    }

    @Test
    void aadhaarInLabAndAllergyFreeTextIsMaskedToo() {
        LabResult lab = new LabResult(FhirFixtures.id("lab", 1), "Test panel", null, "ref 999900001111", null, "N", "see 999900001111", "released", T, List.of());
        Allergy al = new Allergy(FhirFixtures.id("al", 1), "Test substance", "mild", "id 999900001111", true, T, List.of());
        Records r = with(List.of(lab), List.of(), List.of(al), List.of());
        assertThat(FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, r).toString()).doesNotContain("999900001111");
        assertThat(FhirMapper.clinical(HiType.OP_CONSULTATION, r).toString()).doesNotContain("999900001111");
    }

    @Test
    void unreleasedStatusesAreNeverExported() {
        List<LabResult> labs = List.of("validated", "entered", "withheld", "draft", "superseded", "cancelled", "").stream()
                .map(s -> new LabResult(FhirFixtures.id("lab", Math.abs(s.hashCode() % 900) + 1), "Test " + s, BigDecimal.ONE, null, "u", "N", null, s, T, List.of())).toList();
        List<ObjectNode> out = FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, with(labs, List.of(), List.of(), List.of()));
        assertThat(out).hasSize(1); // Patient only
        LabResult nullStatus = new LabResult(FhirFixtures.id("lab", 999), "Test null", BigDecimal.ONE, null, "u", "N", null, null, T, List.of());
        assertThat(FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, with(List.of(nullStatus), List.of(), List.of(), List.of()))).hasSize(1);
    }

    @Test
    void aReleasedReportNeverReferencesAnUnreleasedResult() {
        LabResult ok = new LabResult(FhirFixtures.id("lab", 1), "Test ok", BigDecimal.ONE, null, "u", "N", null, "released", T, List.of());
        LabResult held = new LabResult(FhirFixtures.id("lab", 2), "Test held", BigDecimal.TEN, null, "u", "N", null, "validated", T, List.of());
        LabReport rep = new LabReport(FhirFixtures.id("rep", 1), "Test report", "released", T, List.of(ok.id(), held.id()), List.of());
        List<ObjectNode> out = FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, with(List.of(ok, held), List.of(rep), List.of(), List.of()));
        String json = out.toString();
        assertThat(json).doesNotContain(held.id().toString()).doesNotContain("Test held");
        assertThat(FhirFixtures.one(out, "DiagnosticReport").get("result")).hasSize(1);
    }

    @Test
    void withheldReportStatusProducesNoDiagnosticReport() {
        LabResult ok = new LabResult(FhirFixtures.id("lab", 1), "Test ok", BigDecimal.ONE, null, "u", "N", null, "released", T, List.of());
        for (String s : List.of("withheld", "superseded", "draft", "validated")) {
            LabReport rep = new LabReport(FhirFixtures.id("rep", 1), "Test report", s, T, List.of(ok.id()), List.of());
            assertThat(FhirFixtures.ofType(FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, with(List.of(ok), List.of(rep), List.of(), List.of())), "DiagnosticReport")).as(s).isEmpty();
        }
    }

    @Test
    void multipleLabelsAreAllCarriedAndAnEmptyOrUnknownLabelNeverSilentlyDrops() {
        Allergy al = new Allergy(FhirFixtures.id("al", 1), "Test substance", "mild", null, true, T, List.of("hiv_sti", "mental_health"));
        JsonNode a = FhirFixtures.ofType(FhirMapper.clinical(HiType.OP_CONSULTATION, with(List.of(), List.of(), List.of(al), List.of())), "AllergyIntolerance").get(0);
        assertThat(a.get("meta").get("security")).hasSize(2);
        Allergy bad = new Allergy(FhirFixtures.id("al", 2), "Test substance", "mild", null, true, T, List.of("hiv_sti", "bogus"));
        assertThatThrownBy(() -> FhirMapper.clinical(HiType.OP_CONSULTATION, with(List.of(), List.of(), List.of(bad), List.of()))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void draftDocumentsAndNullListsDoNotBreakOrLeak() {
        Document draft = new Document(FhirFixtures.id("doc", 1), "referral", "draft", T, "Test draft", List.of());
        assertThat(FhirMapper.clinical(HiType.HEALTH_DOCUMENT_RECORD, with(List.of(), List.of(), List.of(), List.of(draft)))).hasSize(1);
        Records nulls = new Records(FhirFixtures.golden(1).facility(), FhirFixtures.golden(1).patient(), null, null, null, null, null, null, null);
        for (HiType t : HiType.values()) assertThat(FhirMapper.clinical(t, nulls)).as(t.abdm).hasSize(1);
    }
}
