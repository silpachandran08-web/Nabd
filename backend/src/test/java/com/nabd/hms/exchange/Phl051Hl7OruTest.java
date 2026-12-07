package com.nabd.hms.exchange;

import com.nabd.hms.exchange.api.ClinicalFhir.HiType;
import com.nabd.hms.exchange.api.ClinicalFhir.LabReport;
import com.nabd.hms.exchange.api.ClinicalFhir.LabResult;
import com.nabd.hms.exchange.api.ClinicalFhir.Records;
import com.nabd.hms.exchange.api.ConsultFhir.Facility;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import com.nabd.hms.exchange.internal.hie.Hl7Oru;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-051: HL7 v2 ORU^R01 golden messages (new and corrected), the ACK reader, and the LOINC / amended mapping of the FHIR lab resources. TEST DATA: synthetic. */
class Phl051Hl7OruTest {

    private static final UUID REPORT = UUID.fromString("00000000-0000-7000-8000-0000000000a1");
    private static final UUID R1 = UUID.fromString("00000000-0000-7000-8000-0000000000b1");
    private static final UUID R2 = UUID.fromString("00000000-0000-7000-8000-0000000000b2");
    private static final Instant SENT = Instant.parse("2026-03-01T05:01:02Z");
    private static final Instant AT = Instant.parse("2026-03-01T04:30:00Z");
    private static final Patient PATIENT = new Patient(UUID.fromString("00000000-0000-7000-8000-0000000000c1"), "MRN-0001", "Test Person Alpha", "female",
            LocalDate.of(1980, 2, 3), null, null);

    private static List<LabResult> results() {
        return List.of(
                new LabResult(R1, "Test Cholesterol", new BigDecimal("5.20"), null, "mmol/L", "H", null, "released", AT, List.of(), "2093-3"),
                new LabResult(R2, "Test Comment | ^ & ~ \\", null, "reactive", null, "C", "line one\nline two", "released", AT, List.of()));
    }

    private static Hl7Oru.Input input(boolean amended) {
        return new Hl7Oru.Input("FAC-9", "NABIDH", "CTRL-1", SENT, PATIENT, REPORT, "Laboratory report v" + (amended ? 2 : 1), AT, amended, results());
    }

    @Test
    void goldenNewReportIsFinal() {
        String expected = String.join("\r",
                "MSH|^~\\&|NABD|FAC-9|NABIDH|NABIDH|20260301050102||ORU^R01^ORU_R01|CTRL-1|P|2.5.1",
                "PID|1||MRN-0001^^^NABD^MR||Alpha^Test Person||19800203|F",
                "ORC|RE|00000000-0000-7000-8000-0000000000a1|00000000-0000-7000-8000-0000000000a1||CM",
                "OBR|1|00000000-0000-7000-8000-0000000000a1|00000000-0000-7000-8000-0000000000a1|LAB^Laboratory report v1^L|||20260301043000|||||||||||||||20260301043000|||F",
                "OBX|1|NM|2093-3^Test Cholesterol^LN||5.2|mmol/L||H|||F|||20260301043000",
                "OBX|2|ST|00000000-0000-7000-8000-0000000000b2^Test Comment \\F\\ \\S\\ \\T\\ \\R\\ \\E\\^L||reactive|||AA|||F|||20260301043000",
                "NTE|1|L|line one\\.br\\line two", "");
        assertThat(Hl7Oru.build(input(false))).isEqualTo(expected);
    }

    @Test
    void goldenAmendedReportIsCorrected() {
        String m = Hl7Oru.build(input(true));
        assertThat(m).contains("|LAB^Laboratory report v2^L|").endsWith("\r");
        assertThat(m.lines().filter(l -> l.startsWith("OBR")).findFirst().orElseThrow()).endsWith("|C");
        assertThat(m.lines().filter(l -> l.startsWith("OBX"))).allMatch(l -> l.contains("|C|||2026"));
        assertThat(m).contains("ORC|RE|00000000-0000-7000-8000-0000000000a1"); // same placer/filler number: the receiver replaces the earlier result
    }

    @Test
    void ackIsReadByCodeAndControlId() {
        assertThat(Hl7Oru.parseAck("MSH|^~\\&|X|Y|NABD|F|2026||ACK|A1|P|2.5.1\rMSA|AA|CTRL-1\r", "CTRL-1").accepted()).isTrue();
        assertThat(Hl7Oru.parseAck("MSA|CA|CTRL-1", "CTRL-1").accepted()).isTrue();
        assertThat(Hl7Oru.parseAck("MSA|AE|CTRL-1", "CTRL-1")).isEqualTo(new Hl7Oru.Ack(false, "ack-ae"));
        assertThat(Hl7Oru.parseAck("MSA|AA|OTHER", "CTRL-1").accepted()).as("an ACK for another message").isFalse();
        assertThat(Hl7Oru.parseAck("garbage", "CTRL-1").accepted()).isFalse();
        assertThat(Hl7Oru.parseAck(null, "CTRL-1").accepted()).isFalse();
    }

    @Test
    void fhirLabResourcesCarryLoincAndTheAmendedStatus() {
        Records rec = new Records(new Facility(UUID.randomUUID(), "Test Clinic", null), PATIENT, List.of(), results(),
                List.of(new LabReport(REPORT, "Laboratory report v2", "amended", AT, List.of(R1, R2), List.of())), List.of(), List.of(), List.of(), List.of());
        List<ObjectNode> out = FhirMapper.clinical(HiType.DIAGNOSTIC_REPORT, rec);
        ObjectNode obs = out.stream().filter(r -> "Observation".equals(r.get("resourceType").asString()) && R1.toString().equals(r.get("id").asString())).findFirst().orElseThrow();
        assertThat(obs.get("code").get("coding").get(0).get("system").asString()).isEqualTo("http://loinc.org");
        assertThat(obs.get("code").get("coding").get(0).get("code").asString()).isEqualTo("2093-3");
        ObjectNode other = out.stream().filter(r -> "Observation".equals(r.get("resourceType").asString()) && R2.toString().equals(r.get("id").asString())).findFirst().orElseThrow();
        assertThat(other.get("code").has("coding")).as("no LOINC on the test: text only").isFalse();
        ObjectNode dr = out.stream().filter(r -> "DiagnosticReport".equals(r.get("resourceType").asString())).findFirst().orElseThrow();
        assertThat(dr.get("status").asString()).isEqualTo("amended");
        assertThat(dr.get("result")).hasSize(2);
    }
}
