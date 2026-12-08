package com.nabd.hms.exchange;

import com.nabd.hms.exchange.api.ConsultFhir.Consult;
import com.nabd.hms.exchange.api.ConsultFhir.Encounter;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;
import com.nabd.hms.exchange.api.ConsultFhir.Practitioner;
import com.nabd.hms.exchange.api.ConsultFhir.Prescription;
import com.nabd.hms.exchange.api.ConsultFhir.RxLine;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-028: the ABDM PrescriptionRecord bundle (FhirMapper.prescriptionRecord) from the IDC-055 golden consults with the note removed: a prescription
 * signed with no signed note still maps. Golden files (src/test/resources/exchange/fhir/golden-prescription) are what scripts/ci/fhir_validate.sh hands
 * to the HL7 validator; rewrite them after an intended change with -Dfhir.golden.write=true. checkPrescriptionRecord is NOT the HL7 validator.
 */
class Cln028PrescriptionRecordTest {

    static final Path DIR = Path.of("src/test/resources/exchange/fhir/golden-prescription");
    /** Golden consults with a valid 14-digit ABHA number on file (n % 4 is 1 or 2, not the Aadhaar-shaped case 10) and a prescriber identifier. */
    static final int[] CASES = {1, 2, 5, 6, 9, 13, 14, 17, 21, 22};
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] PDF = "%PDF-1.4 test prescription".getBytes(StandardCharsets.UTF_8);

    static Consult rxOnly(int n) {
        Consult c = FhirFixtures.golden(n);
        Encounter e = c.encounter();
        return new Consult(c.facility(), c.patient(), new Encounter(e.id(), e.status(), e.start(), null), null, c.prescription(), c.practitioners());
    }

    private static ObjectNode build(int n) {
        return FhirMapper.prescriptionRecord(rxOnly(n), PDF);
    }

    private static List<JsonNode> of(JsonNode bundle, String type) {
        return bundle.get("entry").valueStream().map(e -> e.get("resource")).filter(r -> type.equals(r.get("resourceType").asString())).toList();
    }

    @Test
    void goldenBundlesMatchTheirFilesAndPassTheProfileChecks() throws IOException {
        boolean write = Boolean.getBoolean("fhir.golden.write");
        Set<String> expected = new TreeSet<>();
        for (int n : CASES) {
            String file = String.format("prescription-record-%02d.json", n);
            expected.add(file);
            String rendered = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(build(n)).replace("\r\n", "\n") + "\n";
            if (write) {
                Files.createDirectories(DIR);
                Files.writeString(DIR.resolve(file), rendered);
            }
            assertThat(DIR.resolve(file)).as("golden file %s (rewrite with -Dfhir.golden.write=true)", file).exists();
            assertThat(rendered).as(file).isEqualTo(Files.readString(DIR.resolve(file), StandardCharsets.UTF_8).replace("\r\n", "\n"));
            JsonNode b = JSON.readTree(rendered);
            assertThat(FhirMapper.checkPrescriptionRecord(b)).as(file).isEmpty();
            assertThat(b.get("type").asString()).isEqualTo("document");
            assertThat(b.get("meta").get("profile").get(0).asString()).endsWith("/DocumentBundle");
            JsonNode comp = b.get("entry").get(0).get("resource");
            assertThat(comp.get("meta").get("profile").get(0).asString()).endsWith("/PrescriptionRecord");
            assertThat(comp.get("type").get("coding").get(0).get("code").asString()).isEqualTo("440545006");
            assertThat(comp.get("section").get(0).get("entry")).hasSize(of(b, "MedicationRequest").size() + 1); // the Rx lines and the signed PDF
            assertThat(of(b, "Composition")).hasSize(1);
            assertThat(of(b, "Practitioner")).isNotEmpty();
        }
        try (Stream<Path> files = Files.list(DIR)) {
            assertThat(files.map(p -> p.getFileName().toString()).filter(x -> x.endsWith(".json")).toList()).as("no stale golden file")
                    .containsExactlyInAnyOrderElementsOf(expected);
        }
    }

    @Test
    void theSignedPdfTravelsAsADocumentReferenceAndTheBundleIsDeterministic() {
        JsonNode b = build(1);
        JsonNode doc = of(b, "DocumentReference").get(0);
        JsonNode att = doc.get("content").get(0).get("attachment");
        assertThat(att.get("contentType").asString()).isEqualTo("application/pdf");
        assertThat(Base64.getDecoder().decode(att.get("data").asString())).isEqualTo(PDF);
        assertThat(build(1).toString()).as("same input, same bundle (the hash the link announces)").isEqualTo(b.toString());
    }

    // AC3: a line that carries no code (the drug master has no SNOMED code) is text only, and the bundle still checks out
    @Test
    void anUncodedDrugIsTextOnlyAndTheBundleStillChecksOut() {
        for (int n : CASES) {
            for (JsonNode m : of(build(n), "MedicationRequest")) {
                assertThat(m.get("medicationCodeableConcept").has("coding")).isFalse();
                assertThat(m.get("medicationCodeableConcept").get("text").asString()).startsWith("Test drug");
            }
            assertThat(FhirMapper.checkPrescriptionRecord(build(n))).isEmpty();
        }
    }

    // AC4: no HPR id: the council registration number identifies the practitioner (no HPR identifier is invented)
    @Test
    void aPrescriberWithoutAnHprIdIsIdentifiedByTheRegistrationNumber() {
        Consult c = rxOnly(1);
        Prescription rx = c.prescription();
        Practitioner p = new Practitioner(rx.prescriberId(), "Dr Test Registration", null, "TEST/REG/1");
        JsonNode b = FhirMapper.prescriptionRecord(new Consult(c.facility(), c.patient(), c.encounter(), null, rx, List.of(p)), PDF);
        JsonNode ids = of(b, "Practitioner").get(0).get("identifier");
        assertThat(ids).hasSize(1);
        assertThat(ids.get(0).get("value").asString()).isEqualTo("TEST/REG/1");
        assertThat(ids.get(0).has("system")).isFalse();
        assertThat(FhirMapper.checkPrescriptionRecord(b)).isEmpty();
    }

    @Test
    void aBundleWithNoAbhaOrNoPractitionerIdentifierIsRefused() {
        Consult c = rxOnly(1);
        Patient noAbha = new Patient(c.patient().id(), c.patient().mrn(), c.patient().name(), c.patient().gender(), c.patient().dob(), null, null);
        assertThat(FhirMapper.checkPrescriptionRecord(FhirMapper.prescriptionRecord(
                new Consult(c.facility(), noAbha, c.encounter(), null, c.prescription(), c.practitioners()), PDF))).contains("patient-abha");
        Practitioner bare = new Practitioner(c.prescription().prescriberId(), "Dr Test Bare", null, null);
        assertThat(FhirMapper.checkPrescriptionRecord(FhirMapper.prescriptionRecord(
                new Consult(c.facility(), c.patient(), c.encounter(), null, c.prescription(), List.of(bare)), PDF))).contains("practitioner-identifier");
        Practitioner other = new Practitioner(UUID.randomUUID(), "Dr Test Other", null, "TEST/REG/9");
        assertThat(FhirMapper.checkPrescriptionRecord(FhirMapper.prescriptionRecord(
                new Consult(c.facility(), c.patient(), c.encounter(), null, c.prescription(), List.of(other)), PDF))).contains("dangling-reference");
    }

    @Test
    void anAadhaarShapedNumberInALineKeepsThePdfOutAndIsMaskedInTheText() {
        Consult c = rxOnly(1);
        Prescription rx = c.prescription();
        RxLine l = rx.lines().get(0);
        RxLine bad = new RxLine(l.id(), l.drugName(), l.brandName(), l.dosage(), l.sigPattern(), l.frequency(), l.duration(), l.route(),
                "Test note " + FhirFixtures.AADHAAR_SHAPED, l.quantity(), l.quantityUnit());
        Prescription withBad = new Prescription(rx.prescriberId(), rx.signedAt(), List.of(bad), rx.sensitivity());
        ObjectNode b = FhirMapper.prescriptionRecord(new Consult(c.facility(), c.patient(), c.encounter(), null, withBad, c.practitioners()), PDF);
        assertThat(of(b, "DocumentReference")).isEmpty();
        assertThat(b.toString()).doesNotContain(FhirFixtures.AADHAAR_SHAPED).contains("XXXXXXXX1111");
        assertThat(FhirMapper.checkPrescriptionRecord(b)).isEmpty();
    }

    @Test
    void aPrescriptionWithNoLineIsNotMapped() {
        Consult c = rxOnly(1);
        Prescription rx = c.prescription();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> FhirMapper.prescriptionRecord(
                new Consult(c.facility(), c.patient(), c.encounter(), null, new Prescription(rx.prescriberId(), rx.signedAt(), List.of(), List.of()), c.practitioners()), PDF));
    }
}
