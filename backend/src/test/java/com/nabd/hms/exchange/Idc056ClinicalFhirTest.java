package com.nabd.hms.exchange;

import com.nabd.hms.exchange.api.ClinicalFhir.Allergy;
import com.nabd.hms.exchange.api.ClinicalFhir.Condition;
import com.nabd.hms.exchange.api.ClinicalFhir.Document;
import com.nabd.hms.exchange.api.ClinicalFhir.HiType;
import com.nabd.hms.exchange.api.ClinicalFhir.Immunisation;
import com.nabd.hms.exchange.api.ClinicalFhir.LabReport;
import com.nabd.hms.exchange.api.ClinicalFhir.LabResult;
import com.nabd.hms.exchange.api.ClinicalFhir.Records;
import com.nabd.hms.exchange.api.ClinicalFhir.Vitals;
import com.nabd.hms.exchange.api.ConsultFhir;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * IDC-056: Observation, DiagnosticReport, AllergyIntolerance, Condition, Immunization and DocumentReference through the one
 * FhirMapper, per ABDM hiType, with IDC-028 labels as meta.security. TEST DATA: everything below is synthetic. Golden files:
 * src/test/resources/exchange/fhir/golden-clinical (rewrite with -Dfhir.golden.write=true, this class alone).
 */
class Idc056ClinicalFhirTest {

    private static final Path DIR = Path.of("src/test/resources/exchange/fhir/golden-clinical");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant T = Instant.parse("2026-03-01T05:00:00Z");
    private static final List<String> LABELS = List.of("mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence");
    private static final Map<String, String> CODE = Map.of("mental_health", "PSY", "hiv_sti", "HIV", "reproductive", "SEX",
            "substance_use", "ETH", "genetic", "GDIS", "sexual_violence", "SDV");

    /** @param label the label put on every labelable row (null: none) */
    private static Records records(String label) {
        List<String> l = label == null ? List.of() : List.of(label);
        ConsultFhir.Consult c = FhirFixtures.golden(1);
        LabResult released = new LabResult(FhirFixtures.id("lab", 1), "Test panel A", new BigDecimal("7.2"), null, "mmol/L", "H", "Test comment", "released", T, l);
        LabResult text = new LabResult(FhirFixtures.id("lab", 2), "Test panel B", null, "Test reactive", null, "C", null, "amended", T, List.of());
        LabResult unreleased = new LabResult(FhirFixtures.id("lab", 3), "Test panel C", new BigDecimal("1"), null, null, "N", null, "validated", T, List.of());
        return new Records(c.facility(), c.patient(),
                List.of(new Vitals(FhirFixtures.id("vit", 1), T, new BigDecimal("170.0"), new BigDecimal("65.5"), 120, 80, 72, new BigDecimal("36.8"), 98),
                        new Vitals(FhirFixtures.id("vit", 2), T, null, null, 130, null, null, null, null)),
                List.of(released, text, unreleased),
                List.of(new LabReport(FhirFixtures.id("rep", 1), "Test lab report", "released", T, List.of(released.id(), text.id()), List.of()),
                        new LabReport(FhirFixtures.id("rep", 2), "Test superseded", "superseded", T, List.of(), List.of())),
                List.of(new Allergy(FhirFixtures.id("al", 1), "Test substance", "severe", "Test rash", true, T, l),
                        new Allergy(FhirFixtures.id("al", 2), "Test old substance", "mild", null, false, T, List.of())),
                List.of(new Condition(FhirFixtures.id("co", 1), "Test condition", "active", T, l),
                        new Condition(FhirFixtures.id("co", 2), "Test resolved condition", "resolved", T, List.of())),
                List.of(new Immunisation(FhirFixtures.id("im", 1), "Test vaccine", "0.5 ml", "IM", "left arm", "LOT-TEST-1", LocalDate.of(2027, 1, 31), T)),
                List.of(new Document(FhirFixtures.id("doc", 1), "visit_summary", "issued", T, "Test summary 999900001111 line", l),
                        new Document(FhirFixtures.id("doc", 2), "discharge_summary", "issued", T, "Test discharge text", l),
                        new Document(FhirFixtures.id("doc", 3), "referral", "draft", T, "Test draft must not leave", List.of())));
    }

    private static String render(HiType t, String label) {
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(FhirFixtures.bundle(FhirMapper.clinical(t, records(label)))).replace("\r\n", "\n") + "\n";
    }

    private static List<String> types(List<ObjectNode> rs) {
        return rs.stream().map(r -> r.get("resourceType").asString()).distinct().toList();
    }

    @Test
    void eachHiTypeReturnsExactlyItsResourceSet() {
        Map<HiType, List<String>> expected = Map.of(
                HiType.OP_CONSULTATION, List.of("Patient", "AllergyIntolerance", "Condition"),
                HiType.PRESCRIPTION, List.of("Patient"),
                HiType.DIAGNOSTIC_REPORT, List.of("Patient", "Observation", "DiagnosticReport"),
                HiType.DISCHARGE_SUMMARY, List.of("Patient", "DocumentReference"),
                HiType.IMMUNIZATION_RECORD, List.of("Patient", "Immunization"),
                HiType.HEALTH_DOCUMENT_RECORD, List.of("Patient", "DocumentReference"),
                HiType.WELLNESS_RECORD, List.of("Patient", "Observation"));
        expected.forEach((t, want) -> {
            List<ObjectNode> out = FhirMapper.clinical(t, records("hiv_sti"));
            assertThat(types(out)).as(t.abdm).containsExactlyElementsOf(want);
            assertThat(want.subList(1, want.size())).as(t.abdm).isSubsetOf(t.resourceTypes());
        });
        assertThat(HiType.of("DischargeSummary")).isEqualTo(HiType.DISCHARGE_SUMMARY);
        assertThatThrownBy(() -> HiType.of("Invoice")).isInstanceOf(IllegalArgumentException.class);
        // 2 of 3 labs (the validated one is withheld), 1 released report, and the draft and superseded rows are absent
        assertThat(FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, records(null))).hasSize(1 + 2 + 1);
        assertThat(FhirMapper.clinical(HiType.DISCHARGE_SUMMARY, records(null))).hasSize(2);
        assertThat(FhirMapper.clinical(HiType.HEALTH_DOCUMENT_RECORD, records(null))).hasSize(2);
        // vitals row 1: height, weight, pulse, temp, spo2, BP panel = 6; row 2: BP panel only
        assertThat(FhirMapper.clinical(HiType.WELLNESS_RECORD, records(null))).hasSize(1 + 6 + 1);
    }

    @ParameterizedTest
    @CsvSource({"mental_health,PSY", "hiv_sti,HIV", "reproductive,SEX", "substance_use,ETH", "genetic,GDIS", "sexual_violence,SDV"})
    void everySensitiveLabelIsCarriedOnEveryLabelledResource(String label, String code) {
        int seen = 0;
        for (HiType t : HiType.values()) {
            for (ObjectNode r : FhirMapper.clinical(t, records(label))) {
                String type = r.get("resourceType").asString();
                boolean labelled = r.get("id").asString().equals(FhirFixtures.id("lab", 1).toString())
                        || r.get("id").asString().equals(FhirFixtures.id("al", 1).toString())
                        || r.get("id").asString().equals(FhirFixtures.id("co", 1).toString())
                        || r.get("id").asString().equals(FhirFixtures.id("doc", 1).toString())
                        || r.get("id").asString().equals(FhirFixtures.id("doc", 2).toString())
                        || r.get("id").asString().equals(FhirFixtures.id("rep", 1).toString()); // the report lists the labelled value
                JsonNode sec = r.get("meta").get("security");
                if (labelled) {
                    seen++;
                    assertThat(sec).as(type + " " + label).hasSize(1);
                    assertThat(sec.get(0).get("system").asString()).isEqualTo("http://terminology.hl7.org/CodeSystem/v3-ActCode");
                    assertThat(sec.get(0).get("code").asString()).isEqualTo(code);
                } else {
                    assertThat(sec).as(type + " carries no label of its own: " + r.get("id")).isNull(); // nothing leaks sideways
                }
            }
        }
        assertThat(seen).isEqualTo(6); // op: allergy+condition; diagnostic: lab+report; discharge: doc 2; health document: doc 1
    }

    @Test
    void aLabelOnOneCategoryNeverReachesAnotherHiTypesResourcesOrText() {
        Records r = records("hiv_sti");
        for (HiType t : List.of(HiType.IMMUNIZATION_RECORD, HiType.WELLNESS_RECORD)) {
            String json = FhirMapper.clinical(t, r).toString();
            assertThat(json).as(t.abdm).doesNotContain("\"security\"").doesNotContain("HIV").doesNotContain("Test substance")
                    .doesNotContain("Test condition").doesNotContain("Test panel");
        }
        String docs = FhirMapper.clinical(HiType.HEALTH_DOCUMENT_RECORD, r).toString();
        assertThat(docs).doesNotContain("Test discharge text").doesNotContain(Base64.getEncoder().encodeToString("Test discharge text".getBytes(StandardCharsets.UTF_8)));
        String diag = FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, r).toString();
        assertThat(diag).doesNotContain("Test vaccine").doesNotContain("Test summary");
        // a report over a clean result stays clean
        Records clean = records(null);
        assertThat(FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, clean).toString()).doesNotContain("\"security\"");
    }

    @Test
    void anUnknownLabelFailsInsteadOfBeingDropped() {
        Records r = records("not_a_label");
        assertThatThrownBy(() -> FhirMapper.clinical(HiType.OP_CONSULTATION, r)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void valuesAndCodesComeFromTheSourceRowOnly() {
        List<ObjectNode> out = FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, records(null));
        JsonNode lab = FhirFixtures.ofType(out, "Observation").get(0);
        assertThat(lab.get("valueQuantity").get("value").decimalValue()).isEqualByComparingTo("7.2");
        assertThat(lab.get("interpretation").get(0).get("coding").get(0).get("code").asString()).isEqualTo("H");
        assertThat(lab.get("code").has("coding")).isFalse();
        JsonNode amended = FhirFixtures.ofType(out, "Observation").get(1);
        assertThat(amended.get("status").asString()).isEqualTo("amended");
        assertThat(amended.get("interpretation").get(0).get("coding").get(0).get("code").asString()).isEqualTo("AA");
        JsonNode rep = FhirFixtures.one(out, "DiagnosticReport");
        assertThat(rep.get("result")).hasSize(2);

        JsonNode bp = FhirFixtures.ofType(FhirMapper.clinical(HiType.WELLNESS_RECORD, records(null)), "Observation").stream()
                .filter(o -> "85354-9".equals(o.get("code").get("coding").get(0).get("code").asString())).findFirst().orElseThrow();
        assertThat(bp.get("component").get(0).get("code").get("coding").get(0).get("code").asString()).isEqualTo("8480-6");
    }

    @Test
    void documentTextIsMaskedForAadhaarBeforeItIsEncoded() {
        JsonNode d = FhirFixtures.ofType(FhirMapper.clinical(HiType.HEALTH_DOCUMENT_RECORD, records(null)), "DocumentReference").get(0);
        String text = new String(Base64.getDecoder().decode(d.get("content").get(0).get("attachment").get("data").asString()), StandardCharsets.UTF_8);
        assertThat(text).contains("XXXXXXXX1111").doesNotContain("999900001111");
    }

    @Test
    void everyResourceIsDeterministicAndItsReferencesResolve() {
        for (HiType t : HiType.values()) {
            List<ObjectNode> a = FhirMapper.clinical(t, records("genetic"));
            assertThat(a.toString()).isEqualTo(FhirMapper.clinical(t, records("genetic")).toString());
            Set<String> ids = new TreeSet<>();
            a.forEach(r -> ids.add(r.get("resourceType").asString() + "/" + r.get("id").asString()));
            assertThat(ids).hasSameSizeAs(a);
            a.forEach(r -> r.findValues("reference").forEach(ref -> assertThat(ids).contains(ref.asString())));
        }
    }

    @Test
    void goldenFilesPerHiTypeAndPerLabelledVariant() throws IOException {
        boolean write = Boolean.getBoolean("fhir.golden.write");
        Set<String> want = new TreeSet<>();
        for (HiType t : HiType.values()) {
            for (String variant : new String[]{"plain", "hiv"}) {
                String name = t.abdm + "-" + variant + ".json";
                want.add(name);
                String body = render(t, "hiv".equals(variant) ? "hiv_sti" : null);
                if (write) {
                    Files.createDirectories(DIR);
                    Files.writeString(DIR.resolve(name), body);
                }
                assertThat(DIR.resolve(name)).as(name + " (rewrite with -Dfhir.golden.write=true)").exists();
                assertThat(body).as(name).isEqualTo(Files.readString(DIR.resolve(name)).replace("\r\n", "\n"));
            }
        }
        try (var files = Files.list(DIR)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).as("no stale golden file").containsExactlyInAnyOrderElementsOf(want);
        }
    }

    /**
     * NOT the HL7 validator. Reads the NRCeS IG (ndhm.in 6.5.0) from the local FHIR package cache when present and checks, per profile
     * used: the profile exists, and every top-level element the profile makes mandatory is either written or in the documented gap
     * list below (data Nabd does not hold). Skipped when the package is not cached.
     */
    @Test
    void mandatoryTopLevelElementsOfTheNrcesProfilesAreWrittenOrADocumentedGap() throws IOException {
        Path pkg = Path.of(System.getProperty("user.home"), ".fhir/packages/ndhm.in#6.5.0/package");
        assumeTrue(Files.isDirectory(pkg), "NRCeS package not cached: profile check skipped");
        Map<String, Set<String>> gaps = Map.of(
                "DiagnosticReportLab", Set.of("resultsInterpreter", "conclusion", "presentedForm"),
                "Immunization", Set.of("performer", "protocolApplied"),
                "AllergyIntolerance", Set.of(),
                "DocumentReference", Set.of(),
                "Condition", Set.of(),
                "Observation", Set.of(),
                "ObservationVitalSigns", Set.of(),
                "ObservationBodyMeasurement", Set.of());
        Set<String> checked = new TreeSet<>();
        for (HiType t : HiType.values()) {
            for (ObjectNode r : FhirMapper.clinical(t, records("hiv_sti"))) {
                String profile = r.get("meta").get("profile").get(0).asString();
                String name = profile.substring(profile.lastIndexOf('/') + 1);
                if ("Patient".equals(name)) continue;
                assertThat(pkg.resolve("StructureDefinition-" + name + ".json")).as("profile " + name + " exists in the IG").exists();
                checked.add(name);
                JsonNode def = JSON.readTree(Files.readString(pkg.resolve("StructureDefinition-" + name + ".json")));
                String base = def.get("type").asString();
                List<String> missing = new ArrayList<>();
                for (JsonNode e : def.get("snapshot").get("element")) {
                    String p = e.get("path").asString();
                    if (e.get("min").asInt() < 1 || p.split("\\.").length != 2 || !p.startsWith(base + ".")) continue;
                    String field = p.substring(base.length() + 1);
                    if (field.endsWith("[x]")) {
                        String prefix = field.substring(0, field.length() - 3);
                        if (r.propertyNames().stream().noneMatch(k -> k.startsWith(prefix))) missing.add(field);
                    } else if (!r.has(field)) missing.add(field);
                }
                assertThat(missing).as(name + " mandatory elements not written").isSubsetOf(gaps.get(name));
            }
        }
        assertThat(checked).containsExactlyInAnyOrder("DiagnosticReportLab", "Immunization", "AllergyIntolerance", "DocumentReference", "Condition",
                "Observation", "ObservationVitalSigns", "ObservationBodyMeasurement");
    }
}
