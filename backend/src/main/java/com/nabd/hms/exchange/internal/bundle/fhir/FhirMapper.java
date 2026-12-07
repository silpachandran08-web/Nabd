package com.nabd.hms.exchange.internal.bundle.fhir;

import com.nabd.hms.exchange.api.ClinicalFhir;
import com.nabd.hms.exchange.api.ClinicalFhir.HiType;
import com.nabd.hms.exchange.api.ConsultFhir.Amendment;
import com.nabd.hms.exchange.api.ConsultFhir.Consult;
import com.nabd.hms.exchange.api.ConsultFhir.Encounter;
import com.nabd.hms.exchange.api.ConsultFhir.Facility;
import com.nabd.hms.exchange.api.ConsultFhir.Note;
import com.nabd.hms.exchange.api.ConsultFhir.Patient;
import com.nabd.hms.exchange.api.ConsultFhir.Practitioner;
import com.nabd.hms.exchange.api.ConsultFhir.Prescription;
import com.nabd.hms.exchange.api.ConsultFhir.RxLine;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * IDC-055: signed consult -> FHIR R4 resources as plain JSON, shaped for the NRCeS / ABDM profiles (IG ndhm.in 6.5.0).
 * Pure functions: no database, no clock, no randomness. Identifier systems, identifier type codes and the Composition
 * type / Medications section codes are the ones the IG publishes; nothing clinical is coded here, source free text stays text.
 */
public final class FhirMapper {

    static final String PROFILE = "https://nrces.in/ndhm/fhir/r4/StructureDefinition/";
    static final String ID_TYPE_V2 = "http://terminology.hl7.org/CodeSystem/v2-0203";
    static final String ID_TYPE_NDHM = "https://nrces.in/ndhm/fhir/r4/CodeSystem/ndhm-identifier-type-code";
    public static final String ABHA_NUMBER_SYSTEM = "https://healthid.ndhm.gov.in";
    public static final String HPR_SYSTEM = "https://doctor.ndhm.gov.in";
    public static final String HFR_SYSTEM = "https://facility.ndhm.gov.in";
    static final String SNOMED = "http://snomed.info/sct";
    static final String ACT_CODE = "http://terminology.hl7.org/CodeSystem/v3-ActCode";
    private static final Map<String, String[]> SECURITY = Map.of(
            "mental_health", new String[]{"PSY", "psychiatry disorder information sensitivity"},
            "hiv_sti", new String[]{"HIV", "HIV/AIDS information sensitivity"},
            "reproductive", new String[]{"SEX", "sexuality and reproductive health information sensitivity"},
            "substance_use", new String[]{"ETH", "substance abuse information sensitivity"},
            "genetic", new String[]{"GDIS", "genetic disease information sensitivity"},
            "sexual_violence", new String[]{"SDV", "sexual assault, abuse, or domestic violence information sensitivity"});

    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    /** 12 digits, bare or grouped 4-4-4: the shape of an Aadhaar number. */
    private static final Pattern AADHAAR = Pattern.compile("(?<!\\d)\\d{4}[ -]?\\d{4}[ -]?\\d{4}(?!\\d)");
    private static final Pattern ABHA_ADDRESS = Pattern.compile("[a-z0-9][a-z0-9._-]*@[a-z0-9][a-z0-9.-]*");
    private static final Pattern XML_ILLEGAL = Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]");
    /** Subtrees the Aadhaar mask leaves alone: ids, references and codes written by this class, and identifiers (checked when built). */
    private static final Set<String> STRUCTURAL = Set.of("resourceType", "id", "meta", "identifier", "coding", "reference", "system", "data");

    private FhirMapper() {
    }

    public static List<ObjectNode> map(Consult c) {
        List<ObjectNode> out = new ArrayList<>();
        List<RxLine> lines = c.prescription() == null ? List.of() : c.prescription().lines();
        if (c.note() != null) out.add(composition(c, lines)); // IDC-044: a prescription-only disclosure has no note and so no Composition
        out.add(patient(c.facility(), c.patient()));
        out.add(encounter(c));
        out.add(organization(c.facility()));
        c.practitioners().forEach(p -> out.add(practitioner(p)));
        lines.forEach(l -> out.add(medicationRequest(c, c.prescription(), l)));
        out.forEach(FhirMapper::maskAadhaar);
        return out;
    }

    /**
     * IDC-056: the Patient plus the resources of one ABDM hiType, from the rows given. Only the rows that belong to the hiType are
     * read, so a label on (say) an allergy can never reach an Immunization. OPConsultation adds the allergies and conditions to the
     * consult mapper's output; Prescription has no rows here (its MedicationRequests come from {@link #map(Consult)}).
     */
    public static List<ObjectNode> clinical(HiType hiType, ClinicalFhir.Records r) {
        List<ObjectNode> out = new ArrayList<>();
        out.add(patient(r.facility(), r.patient()));
        UUID pid = r.patient().id();
        switch (hiType) {
            case OP_CONSULTATION -> {
                each(r.allergies(), a -> out.add(allergy(pid, a)));
                each(r.conditions(), c -> out.add(condition(pid, c)));
            }
            case PRESCRIPTION -> {
            }
            case DIAGNOSTIC_REPORT -> {
                List<ClinicalFhir.LabResult> released = new ArrayList<>();
                each(r.labResults(), l -> {
                    if ("released".equals(l.status()) || "amended".equals(l.status())) released.add(l); // never an unreleased value
                });
                released.forEach(l -> out.add(labObservation(pid, l)));
                each(r.labReports(), rep -> {
                    if ("released".equals(rep.status()) || "amended".equals(rep.status())) out.add(diagnosticReport(pid, rep, released));
                });
            }
            case DISCHARGE_SUMMARY -> each(r.documents(), d -> {
                if (DISCHARGE.equals(d.docType()) && "issued".equals(d.status())) out.add(documentReference(pid, d));
            });
            case HEALTH_DOCUMENT_RECORD -> each(r.documents(), d -> {
                if (!DISCHARGE.equals(d.docType()) && "issued".equals(d.status())) out.add(documentReference(pid, d));
            });
            case IMMUNIZATION_RECORD -> each(r.immunisations(), i -> out.add(immunization(pid, i)));
            case WELLNESS_RECORD -> each(r.vitals(), v -> vitalObservations(pid, v).forEach(out::add));
        }
        out.forEach(FhirMapper::maskAadhaar);
        return out;
    }

    /** CLN-028: the SNOMED CT concept the IG gives the PrescriptionRecord Composition (type and its one section). */
    private static final String RX_RECORD_CODE = "440545006";
    private static final String RX_RECORD_DISPLAY = "Prescription record";

    /**
     * CLN-028: one signed prescription as an ABDM PrescriptionRecord document Bundle: Composition first, then Patient, Encounter, Organization,
     * the Practitioner(s), one MedicationRequest per line and, when {@code pdf} is given, the signed PDF as a DocumentReference. Pure (the same input
     * gives the same bundle). Medicines stay text (the drug master carries no SNOMED code, see {@link #medicationRequest}). The PDF is left out when
     * a line's free text holds an Aadhaar-shaped number, because a PDF cannot be masked the way the FHIR text is.
     *
     * @throws IllegalArgumentException when the consult has no prescription line (nothing to record)
     */
    public static ObjectNode prescriptionRecord(Consult c, byte[] pdf) {
        Prescription rx = c.prescription();
        if (rx == null || rx.lines() == null || rx.lines().isEmpty()) throw new IllegalArgumentException("no prescription lines");
        boolean aadhaarInLines = rx.lines().stream().anyMatch(l -> hasAadhaar(l.drugName(), l.brandName(), l.dosage(), l.sigPattern(), l.frequency(),
                l.duration(), l.route(), l.instructions(), l.quantityUnit()));
        UUID compId = UUID.nameUUIDFromBytes(("prescription-record:" + rx.lines().get(0).id()).getBytes(StandardCharsets.UTF_8));
        List<ObjectNode> out = new ArrayList<>();
        ObjectNode comp = resource("Composition", compId, "PrescriptionRecord");
        security(comp, rx.sensitivity());
        comp.put("status", "final");
        comp.set("type", concept(RX_RECORD_CODE, RX_RECORD_DISPLAY));
        comp.set("subject", ref("Patient", c.patient().id()));
        comp.set("encounter", ref("Encounter", c.encounter().id()));
        if (rx.signedAt() != null) comp.put("date", instant(rx.signedAt()));
        if (rx.prescriberId() != null) comp.putArray("author").add(ref("Practitioner", rx.prescriberId()));
        comp.put("title", RX_RECORD_DISPLAY);
        comp.set("custodian", ref("Organization", c.facility().id()));
        ObjectNode section = comp.putArray("section").addObject().put("title", RX_RECORD_DISPLAY);
        section.set("code", concept(RX_RECORD_CODE, RX_RECORD_DISPLAY));
        ArrayNode entries = section.putArray("entry");
        rx.lines().forEach(l -> entries.add(ref("MedicationRequest", l.id())));
        out.add(comp);
        out.add(patient(c.facility(), c.patient()));
        out.add(encounter(c));
        out.add(organization(c.facility()));
        c.practitioners().forEach(p -> out.add(practitioner(p)));
        rx.lines().forEach(l -> out.add(medicationRequest(c, rx, l)));
        if (pdf != null && !aadhaarInLines) {
            UUID docId = UUID.nameUUIDFromBytes(("prescription-pdf:" + rx.lines().get(0).id()).getBytes(StandardCharsets.UTF_8));
            ObjectNode d = resource("DocumentReference", docId, "DocumentReference");
            security(d, rx.sensitivity());
            d.put("status", "current");
            d.putObject("type").put("text", "Prescription");
            d.set("subject", ref("Patient", c.patient().id()));
            if (rx.signedAt() != null) d.put("date", instant(rx.signedAt()));
            ObjectNode a = d.putArray("content").addObject().putObject("attachment");
            a.put("contentType", "application/pdf").put("data", Base64.getEncoder().encodeToString(pdf)).put("title", "Prescription");
            entries.add(ref("DocumentReference", docId));
            out.add(d);
        }
        out.forEach(FhirMapper::maskAadhaar);
        ObjectNode b = F.objectNode().put("resourceType", "Bundle").put("id", compId.toString());
        b.putObject("meta").putArray("profile").add(PROFILE + "DocumentBundle");
        b.putObject("identifier").put("system", "urn:nabd:prescription-record").put("value", compId.toString());
        b.put("type", "document");
        if (rx.signedAt() != null) b.put("timestamp", instant(rx.signedAt()));
        ArrayNode all = b.putArray("entry");
        out.forEach(r -> all.addObject().put("fullUrl", "urn:uuid:" + r.get("id").asString()).set("resource", r));
        return b;
    }

    /**
     * CLN-028: the points of the PrescriptionRecord profile this code can check without the HL7 validator (that runs in CI,
     * scripts/ci/fhir_validate.sh): document shape, Composition first with the record type, an ABHA on the Patient, a registry or
     * registration identifier on every Practitioner, a medicine on every MedicationRequest, and every reference resolving inside the bundle.
     * Short codes only, never a value: an empty list means the bundle may leave.
     */
    public static List<String> checkPrescriptionRecord(JsonNode bundle) {
        List<String> problems = new ArrayList<>();
        JsonNode entries = bundle.path("entry");
        if (!"document".equals(bundle.path("type").asString()) || !entries.isArray() || entries.isEmpty()) return List.of("not-a-document");
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode e : entries) ids.add(e.path("resource").path("resourceType").asString() + "/" + e.path("resource").path("id").asString());
        JsonNode first = entries.get(0).path("resource");
        if (!"Composition".equals(first.path("resourceType").asString())
                || !RX_RECORD_CODE.equals(first.path("type").path("coding").path(0).path("code").asString())) problems.add("composition-first");
        int meds = 0;
        boolean abha = false;
        for (JsonNode e : entries) {
            JsonNode r = e.path("resource");
            switch (r.path("resourceType").asString()) {
                case "Patient" -> {
                    for (JsonNode i : r.path("identifier")) {
                        if (ABHA_NUMBER_SYSTEM.equals(i.path("system").asString())) abha = true;
                    }
                }
                case "Practitioner" -> {
                    if (!r.path("identifier").isArray() || r.path("identifier").isEmpty()) problems.add("practitioner-identifier");
                }
                case "MedicationRequest" -> {
                    meds++;
                    if (text(r.path("medicationCodeableConcept").path("text").asString()) == null
                            && r.path("medicationCodeableConcept").path("coding").isEmpty()) problems.add("medication-text");
                }
                default -> {
                }
            }
        }
        if (!abha) problems.add("patient-abha");
        if (meds == 0) problems.add("no-medication");
        if (!ids.contains("Organization/" + first.path("custodian").path("reference").asString().replaceFirst("^Organization/", ""))) problems.add("organization");
        for (JsonNode e : entries) {
            for (JsonNode ref : e.path("resource").findValues("reference")) {
                if (!ids.contains(ref.asString())) {
                    problems.add("dangling-reference");
                    return problems;
                }
            }
        }
        return problems;
    }

    private static boolean hasAadhaar(String... values) {
        for (String v : values) {
            if (v != null && AADHAAR.matcher(v).find()) return true;
        }
        return false;
    }

    private static final String DISCHARGE = "discharge_summary";
    private static final String LOINC = "http://loinc.org";
    private static final String UCUM = "http://unitsofmeasure.org";
    private static final String OBS_CATEGORY = "http://terminology.hl7.org/CodeSystem/observation-category";
    private static final String OBS_INTERPRETATION = "http://terminology.hl7.org/CodeSystem/v3-ObservationInterpretation";

    private static <T> void each(List<T> rows, java.util.function.Consumer<T> f) {
        if (rows != null) rows.forEach(f);
    }

    private static ObjectNode withSubject(ObjectNode r, UUID patientId, String field) {
        r.set(field, ref("Patient", patientId));
        return r;
    }

    private static ObjectNode coded(String system, String code, String display) {
        ObjectNode c = F.objectNode();
        c.putArray("coding").addObject().put("system", system).put("code", code).put("display", display);
        return c;
    }

    /** One Observation per measured vital (blood pressure is one panel with two components); LOINC codes are the IG's ndhm-vital-signs / ndhm-body-measurement value sets. */
    private static List<ObjectNode> vitalObservations(UUID pid, ClinicalFhir.Vitals v) {
        List<ObjectNode> out = new ArrayList<>();
        quantity(out, pid, v, "ObservationBodyMeasurement", "8302-2", "Body height", v.heightCm(), "cm", "cm");
        quantity(out, pid, v, "ObservationBodyMeasurement", "29463-7", "Body weight", v.weightKg(), "kg", "kg");
        quantity(out, pid, v, "ObservationVitalSigns", "8867-4", "Heart rate", v.pulseBpm() == null ? null : BigDecimal.valueOf(v.pulseBpm()), "/min", "/min");
        quantity(out, pid, v, "ObservationVitalSigns", "61008-9", "Body surface temperature", v.tempCelsius(), "Cel", "Cel");
        quantity(out, pid, v, "ObservationVitalSigns", "2708-6", "Oxygen saturation in Arterial blood", v.spo2Percent() == null ? null : BigDecimal.valueOf(v.spo2Percent()), "%", "%");
        if (v.bpSystolic() != null || v.bpDiastolic() != null) {
            ObjectNode r = vital(pid, v, "ObservationVitalSigns", "85354-9", "Blood pressure panel with all children optional");
            ArrayNode comps = r.putArray("component");
            bpComponent(comps, "8480-6", "Systolic blood pressure", v.bpSystolic());
            bpComponent(comps, "8462-4", "Diastolic blood pressure", v.bpDiastolic());
            out.add(r);
        }
        return out;
    }

    private static void quantity(List<ObjectNode> out, UUID pid, ClinicalFhir.Vitals v, String profile, String code, String display, BigDecimal value, String unit, String ucum) {
        if (value == null) return;
        out.add(vital(pid, v, profile, code, display).set("valueQuantity", F.objectNode().put("value", value).put("unit", unit).put("system", UCUM).put("code", ucum)));
    }

    private static void bpComponent(ArrayNode comps, String code, String display, Integer mmHg) {
        if (mmHg == null) return;
        ObjectNode c = comps.addObject();
        c.set("code", coded(LOINC, code, display));
        c.set("valueQuantity", F.objectNode().put("value", mmHg).put("unit", "mm[Hg]").put("system", UCUM).put("code", "mm[Hg]"));
    }

    /** Id is derived from the vitals row and the code: the same row always maps to the same Observation ids. */
    private static ObjectNode vital(UUID pid, ClinicalFhir.Vitals v, String profile, String code, String display) {
        ObjectNode r = resource("Observation", UUID.nameUUIDFromBytes((v.id() + ":" + code).getBytes(StandardCharsets.UTF_8)), profile);
        r.put("status", "final");
        r.putArray("category").add(coded(OBS_CATEGORY, "vital-signs", "Vital Signs"));
        r.set("code", coded(LOINC, code, display));
        withSubject(r, pid, "subject");
        if (v.recordedAt() != null) r.put("effectiveDateTime", instant(v.recordedAt()));
        return r;
    }

    private static ObjectNode labObservation(UUID pid, ClinicalFhir.LabResult l) {
        ObjectNode r = resource("Observation", l.id(), "Observation");
        security(r, l.sensitivity());
        r.put("status", "amended".equals(l.status()) ? "amended" : "final");
        r.putArray("category").add(coded(OBS_CATEGORY, "laboratory", "Laboratory"));
        ObjectNode code = r.putObject("code"); // PHL-051: LOINC from the lab test master (PHL-041) when it has one, else text only
        if (l.loinc() != null && !l.loinc().isBlank()) {
            code.putArray("coding").addObject().put("system", LOINC).put("code", l.loinc().strip());
        }
        code.put("text", text(l.testName()) == null ? "Laboratory test" : text(l.testName()));
        withSubject(r, pid, "subject");
        if (l.effectiveAt() != null) r.put("effectiveDateTime", instant(l.effectiveAt()));
        if (l.valueNumeric() != null) {
            ObjectNode q = r.putObject("valueQuantity").put("value", l.valueNumeric());
            if (text(l.unit()) != null) q.put("unit", text(l.unit()));
        } else if (text(l.valueText()) != null) {
            r.put("valueString", text(l.valueText()));
        }
        String flag = l.flag() == null ? null : "C".equals(l.flag()) ? "AA" : l.flag(); // lab flag C (critical) is v3 AA, critical abnormal
        if (flag != null && Set.of("N", "H", "L", "HH", "LL", "A", "AA").contains(flag)) {
            r.putArray("interpretation").add(coded(OBS_INTERPRETATION, flag, switch (flag) {
                case "N" -> "Normal";
                case "H" -> "High";
                case "L" -> "Low";
                case "HH" -> "Critical high";
                case "LL" -> "Critical low";
                case "AA" -> "Critical abnormal";
                default -> "Abnormal";
            }));
        }
        if (text(l.comment()) != null) r.putArray("note").addObject().put("text", text(l.comment()));
        return r;
    }

    /** Carries the union of its listed results' labels (and its own): a report must never be less protected than a value inside it. */
    private static ObjectNode diagnosticReport(UUID pid, ClinicalFhir.LabReport rep, List<ClinicalFhir.LabResult> mapped) {
        ObjectNode r = resource("DiagnosticReport", rep.id(), "DiagnosticReportLab");
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        if (rep.sensitivity() != null) labels.addAll(rep.sensitivity());
        ArrayNode results = F.arrayNode();
        for (ClinicalFhir.LabResult l : mapped) {
            if (rep.resultIds() != null && rep.resultIds().contains(l.id())) {
                results.add(ref("Observation", l.id()));
                if (l.sensitivity() != null) labels.addAll(l.sensitivity());
            }
        }
        security(r, List.copyOf(labels));
        r.put("status", "amended".equals(rep.status()) ? "amended" : "final");
        r.putArray("category").add(coded("http://terminology.hl7.org/CodeSystem/v2-0074", "LAB", "Laboratory"));
        r.putObject("code").put("text", text(rep.title()) == null ? "Laboratory report" : text(rep.title()));
        withSubject(r, pid, "subject");
        if (rep.issuedAt() != null) r.put("issued", instant(rep.issuedAt()));
        if (!results.isEmpty()) r.set("result", results);
        return r;
    }

    private static ObjectNode allergy(UUID pid, ClinicalFhir.Allergy a) {
        ObjectNode r = resource("AllergyIntolerance", a.id(), "AllergyIntolerance");
        security(r, a.sensitivity());
        r.set("clinicalStatus", coded("http://terminology.hl7.org/CodeSystem/allergyintolerance-clinical", a.active() ? "active" : "inactive", a.active() ? "Active" : "Inactive"));
        r.putObject("code").put("text", text(a.substance()) == null ? "Unspecified substance" : text(a.substance()));
        withSubject(r, pid, "patient");
        if (a.recordedAt() != null) r.put("recordedDate", instant(a.recordedAt()));
        if (text(a.reaction()) != null || text(a.severity()) != null) {
            ObjectNode rx = r.putArray("reaction").addObject();
            if (text(a.reaction()) != null) rx.putArray("manifestation").addObject().put("text", text(a.reaction()));
            if (a.severity() != null && Set.of("mild", "moderate", "severe").contains(a.severity())) rx.put("severity", a.severity());
        }
        return r;
    }

    private static ObjectNode condition(UUID pid, ClinicalFhir.Condition c) {
        ObjectNode r = resource("Condition", c.id(), "Condition");
        security(r, c.sensitivity());
        String status = "resolved".equals(c.status()) ? "resolved" : "active";
        r.set("clinicalStatus", coded("http://terminology.hl7.org/CodeSystem/condition-clinical", status, "resolved".equals(status) ? "Resolved" : "Active"));
        r.putObject("code").put("text", text(c.condition()) == null ? "Unspecified condition" : text(c.condition())); // free text: no ICD-10 or SNOMED code is derived
        withSubject(r, pid, "subject");
        if (c.recordedAt() != null) r.put("recordedDate", instant(c.recordedAt()));
        return r;
    }

    private static ObjectNode immunization(UUID pid, ClinicalFhir.Immunisation i) {
        ObjectNode r = resource("Immunization", i.id(), "Immunization");
        r.put("status", "completed");
        r.putObject("vaccineCode").put("text", text(i.vaccineName()) == null ? "Unspecified vaccine" : text(i.vaccineName())); // the vaccine master carries no SNOMED code
        withSubject(r, pid, "patient");
        if (i.administeredAt() != null) r.put("occurrenceDateTime", instant(i.administeredAt()));
        if (i.expiryDate() != null) r.put("expirationDate", i.expiryDate().toString());
        if (text(i.lotNumber()) != null) r.put("lotNumber", text(i.lotNumber()));
        if (text(i.site()) != null) r.putObject("site").put("text", text(i.site()));
        if (text(i.route()) != null) r.putObject("route").put("text", text(i.route()));
        if (text(i.dose()) != null) r.putArray("note").addObject().put("text", "Dose: " + text(i.dose())); // dose is free text ("0.5 ml"), not a quantity
        return r;
    }

    private static ObjectNode documentReference(UUID pid, ClinicalFhir.Document d) {
        ObjectNode r = resource("DocumentReference", d.id(), "DocumentReference");
        security(r, d.sensitivity());
        r.put("status", "current");
        r.putObject("type").put("text", text(d.docType()) == null ? "Clinical document" : text(d.docType()).replace('_', ' '));
        withSubject(r, pid, "subject");
        if (d.issuedAt() != null) r.put("date", instant(d.issuedAt()));
        String body = mask(XML_ILLEGAL.matcher(d.text() == null ? "" : d.text()).replaceAll("")); // masked before encoding: the base64 itself is not scanned
        ObjectNode a = r.putArray("content").addObject().putObject("attachment");
        a.put("contentType", "text/plain; charset=utf-8");
        a.put("data", Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8)));
        a.put("title", text(d.docType()) == null ? "Clinical document" : text(d.docType()).replace('_', ' '));
        return r;
    }

    private static ObjectNode patient(Facility f, Patient p) {
        ObjectNode r = resource("Patient", p.id(), "Patient");
        ArrayNode ids = F.arrayNode();
        // the clinic's own record number: unique inside one clinic only, so the system names the clinic
        add(ids, identifier(ID_TYPE_V2, "MR", "Medical record number", "urn:nabd:tenant:" + f.id() + ":mrn", p.mrn()));
        String abha = p.abhaNumber() == null ? "" : p.abhaNumber().replaceAll("\\D", "");
        if (abha.length() == 14) { // anything else (a 12-digit Aadhaar included) is not an ABHA number and is not written
            add(ids, identifier(ID_TYPE_V2, "MR", "Medical record number", ABHA_NUMBER_SYSTEM,
                    abha.substring(0, 2) + "-" + abha.substring(2, 6) + "-" + abha.substring(6, 10) + "-" + abha.substring(10)));
        }
        String address = text(p.abhaAddress()) == null ? null : text(p.abhaAddress()).toLowerCase(Locale.ROOT);
        if (address != null && ABHA_ADDRESS.matcher(address).matches() && !aadhaarShaped(address.substring(0, address.indexOf('@')))) {
            // the IG publishes the type code (its definition is the ABHA address) but no system URI for it: none is written
            add(ids, identifier(ID_TYPE_NDHM, "ABHA", "Ayushman Bharat Health Account (ABHA) ID", null, address));
        }
        if (!ids.isEmpty()) r.set("identifier", ids);
        name(r, p.name());
        r.put("gender", p.gender() == null ? "unknown" : switch (p.gender().toLowerCase(Locale.ROOT)) {
            case "male", "female", "other" -> p.gender().toLowerCase(Locale.ROOT);
            default -> "unknown";
        });
        if (p.dob() != null) r.put("birthDate", p.dob().toString());
        return r;
    }

    private static ObjectNode practitioner(Practitioner p) {
        ObjectNode r = resource("Practitioner", p.id(), "Practitioner");
        ArrayNode ids = F.arrayNode();
        add(ids, identifier(ID_TYPE_V2, "MD", "Medical License number", HPR_SYSTEM, p.hprId()));
        // the council that issued the number is not recorded, so there is no system to name
        add(ids, identifier(ID_TYPE_V2, "MD", "Medical License number", null, p.registrationNo()));
        if (!ids.isEmpty()) r.set("identifier", ids);
        name(r, p.name());
        return r;
    }

    private static ObjectNode organization(Facility f) {
        ObjectNode r = resource("Organization", f.id(), "Organization");
        ArrayNode ids = F.arrayNode();
        add(ids, identifier(ID_TYPE_V2, "PRN", "Provider number", HFR_SYSTEM, f.hfrId()));
        if (!ids.isEmpty()) r.set("identifier", ids);
        if (text(f.name()) != null) r.put("name", text(f.name()));
        return r;
    }

    private static ObjectNode encounter(Consult c) {
        Encounter e = c.encounter();
        ObjectNode r = resource("Encounter", e.id(), "Encounter");
        r.put("status", "completed".equals(e.status()) ? "finished" : "no_show".equals(e.status()) ? "cancelled" : "in-progress");
        // shortcut: every visit is ambulatory today (queue_entries.class, V43); map the class when another one is first written
        r.set("class", F.objectNode().put("system", "http://terminology.hl7.org/CodeSystem/v3-ActCode").put("code", "AMB").put("display", "ambulatory"));
        r.set("subject", ref("Patient", c.patient().id()));
        if (e.practitionerId() != null) r.putArray("participant").addObject().set("individual", ref("Practitioner", e.practitionerId()));
        if (e.start() != null) r.putObject("period").put("start", instant(e.start()));
        r.set("serviceProvider", ref("Organization", c.facility().id()));
        return r;
    }

    private static ObjectNode medicationRequest(Consult c, Prescription rx, RxLine l) {
        ObjectNode r = resource("MedicationRequest", l.id(), "MedicationRequest");
        r.put("status", "active");
        r.put("intent", "order");
        String brand = text(l.brandName());
        String drug = text(l.drugName());
        // text only: the NRCeS profile accepts SNOMED CT codings alone and the drug master carries none
        String medicine = brand == null || brand.equalsIgnoreCase(drug) ? drug : drug == null ? brand : drug + " (" + brand + ")";
        if (medicine != null) r.putObject("medicationCodeableConcept").put("text", medicine);
        r.set("subject", ref("Patient", c.patient().id()));
        r.set("encounter", ref("Encounter", c.encounter().id()));
        if (rx.signedAt() != null) r.put("authoredOn", instant(rx.signedAt()));
        if (rx.prescriberId() != null) r.set("requester", ref("Practitioner", rx.prescriberId()));
        ObjectNode dosage = F.objectNode();
        String sig = join(", ", l.dosage(), l.sigPattern(), l.frequency(), l.duration());
        if (sig != null) dosage.put("text", sig);
        if (text(l.instructions()) != null) dosage.put("patientInstruction", text(l.instructions()));
        if (text(l.route()) != null) dosage.putObject("route").put("text", text(l.route()));
        if (!dosage.isEmpty()) r.putArray("dosageInstruction").add(dosage);
        security(r, rx.sensitivity());
        if (l.quantity() != null) {
            ObjectNode q = r.putObject("dispenseRequest").putObject("quantity").put("value", l.quantity());
            if (text(l.quantityUnit()) != null) q.put("unit", text(l.quantityUnit()));
        }
        return r;
    }

    private static ObjectNode composition(Consult c, List<RxLine> lines) {
        Note n = c.note();
        List<Amendment> amendments = n.amendments() == null ? List.of() : n.amendments();
        ObjectNode r = resource("Composition", n.id(), "OPConsultRecord");
        security(r, n.sensitivity());
        r.put("status", amendments.isEmpty() ? "final" : "amended");
        r.set("type", concept("371530004", "Clinical consultation report"));
        r.set("subject", ref("Patient", c.patient().id()));
        r.set("encounter", ref("Encounter", c.encounter().id()));
        Instant date = amendments.isEmpty() ? n.signedAt() : amendments.get(amendments.size() - 1).at();
        if (date != null) r.put("date", instant(date));
        if (n.authorId() != null) r.putArray("author").add(ref("Practitioner", n.authorId()));
        r.put("title", "Consultation Report");
        r.set("custodian", ref("Organization", c.facility().id()));
        ArrayNode sections = F.arrayNode();
        if (!lines.isEmpty()) { // the profile's Medications slice; slices come before the free-text sections (slicing is open at end)
            ObjectNode s = sections.addObject().put("title", "Medications");
            s.set("code", concept("721912009", "Medication summary document"));
            ArrayNode entries = s.putArray("entry");
            lines.forEach(l -> entries.add(ref("MedicationRequest", l.id())));
        }
        // SOAP fields and the diagnosis are free text in the record: sections with a title and narrative, no code
        section(sections, "Subjective", n.subjective());
        section(sections, "Objective", n.objective());
        section(sections, "Assessment", n.assessment());
        section(sections, "Plan", n.plan());
        section(sections, "Diagnosis", n.diagnosis());
        for (Amendment a : amendments) { // a signed note is never rewritten: each amendment follows the original, oldest first
            ObjectNode s = section(sections, "Amendment", join("\n", label("Reason", a.reason()), label("Subjective", a.subjective()),
                    label("Objective", a.objective()), label("Assessment", a.assessment()), label("Plan", a.plan()), label("Diagnosis", a.diagnosis())));
            if (s != null && a.authorId() != null) s.putArray("author").add(ref("Practitioner", a.authorId()));
        }
        if (!sections.isEmpty()) r.set("section", sections);
        return r;
    }

    private static ObjectNode section(ArrayNode sections, String title, String body) {
        if (text(body) == null) return null;
        String xhtml = HtmlUtils.htmlEscape(XML_ILLEGAL.matcher(text(body)).replaceAll(""), "UTF-8").replaceAll("\\r\\n?|\\n", "<br/>");
        ObjectNode s = sections.addObject().put("title", title);
        s.putObject("text").put("status", "additional").put("div", "<div xmlns=\"http://www.w3.org/1999/xhtml\">" + xhtml + "</div>");
        return s;
    }

    private static ObjectNode resource(String type, UUID id, String profile) {
        ObjectNode r = F.objectNode().put("resourceType", type).put("id", id.toString());
        r.putObject("meta").putArray("profile").add(PROFILE + profile);
        return r;
    }

    /**
     * IDC-028: each sensitivity label as a meta.security HL7 v3-ActCode (REPRO is not in ActCode: reproductive maps to SEX).
     * A label this class cannot express is an error, never skipped: a sensitive record must not leave without its label.
     */
    static void security(ObjectNode r, List<String> labels) {
        if (labels == null || labels.isEmpty()) return;
        ArrayNode sec = ((ObjectNode) r.get("meta")).putArray("security");
        for (String l : new LinkedHashSet<>(labels)) {
            String[] c = SECURITY.get(l);
            if (c == null) throw new IllegalArgumentException("unknown sensitivity label");
            sec.addObject().put("system", ACT_CODE).put("code", c[0]).put("display", c[1]);
        }
    }

    private static ObjectNode ref(String type, UUID id) {
        return F.objectNode().put("reference", type + "/" + id);
    }

    private static ObjectNode concept(String snomedCode, String display) {
        ObjectNode c = F.objectNode();
        c.putArray("coding").addObject().put("system", SNOMED).put("code", snomedCode).put("display", display);
        return c;
    }

    /** Null (nothing written) for a blank value or one shaped like an Aadhaar number. */
    private static ObjectNode identifier(String typeSystem, String typeCode, String typeDisplay, String system, String value) {
        String v = text(value);
        if (v == null || aadhaarShaped(v)) return null;
        ObjectNode id = F.objectNode();
        id.putObject("type").putArray("coding").addObject().put("system", typeSystem).put("code", typeCode).put("display", typeDisplay);
        if (system != null) id.put("system", system);
        return id.put("value", v);
    }

    /** The whole value is 12 digits once spaces and hyphens are removed (a 14-digit ABHA or HPR id is not). */
    private static boolean aadhaarShaped(String value) {
        return value.replaceAll("[\\s-]", "").matches("\\d{12}");
    }

    private static void add(ArrayNode to, ObjectNode node) {
        if (node != null) to.add(node);
    }

    private static void name(ObjectNode r, String name) {
        if (text(name) != null) r.putArray("name").addObject().put("text", text(name));
    }

    private static String label(String label, String value) {
        return text(value) == null ? null : label + ": " + text(value);
    }

    private static String join(String separator, String... parts) {
        List<String> kept = new ArrayList<>();
        for (String p : parts) {
            if (text(p) != null) kept.add(text(p));
        }
        return kept.isEmpty() ? null : String.join(separator, kept);
    }

    private static String text(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String instant(Instant i) {
        return i.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** Last line of defence: an Aadhaar-shaped number in any text value keeps only its last four digits. */
    private static void maskAadhaar(JsonNode node) {
        if (node instanceof ObjectNode o) {
            for (String key : List.copyOf(o.propertyNames())) {
                JsonNode v = o.get(key);
                if (STRUCTURAL.contains(key)) continue;
                if (v.isString()) o.put(key, mask(v.stringValue()));
                else maskAadhaar(v);
            }
        } else if (node instanceof ArrayNode a) {
            a.forEach(FhirMapper::maskAadhaar);
        }
    }

    private static String mask(String s) {
        return AADHAAR.matcher(s).replaceAll(m -> "XXXXXXXX" + m.group().substring(m.group().length() - 4));
    }
}
