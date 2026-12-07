package com.nabd.hms.exchange;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.exchange.api.ClinicalFhir;
import com.nabd.hms.exchange.api.ClinicalFhir.HiType;
import com.nabd.hms.exchange.api.ConsentBundles;
import com.nabd.hms.exchange.api.ConsultFhir.Consult;
import com.nabd.hms.exchange.api.ConsultFhir.Encounter;
import com.nabd.hms.exchange.api.ConsultFhir.Facility;
import com.nabd.hms.exchange.api.ConsultFhir.Note;
import com.nabd.hms.exchange.api.ConsultFhir.Practitioner;
import com.nabd.hms.exchange.api.ConsultFhir.Prescription;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import com.nabd.hms.exchange.reader.ClinicalRecordReader;
import com.nabd.hms.exchange.reader.ClinicalRecordReader.Snapshot;
import com.nabd.hms.exchange.reader.ClinicalRecordReader.Tied;
import com.nabd.hms.exchange.reader.ExchangeReaderDb;
import com.nabd.hms.identity.api.PersonPatients;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * IDC-044: see {@link ConsentBundles}. Order of events: (1) PEP 2, the artefact's standing re-read from the consent plane; (2) the patient the Person is
 * at the providing facility (identity plane); (3) ONE read-only transaction on the reader connection bound to the providing facility; (4) the rows
 * the artefact names, in its window, in the care contexts, whose labels it names, mapped by the IDC-055/056 mappers; (5) a Provenance naming the
 * custodian and the consent, and the access id on Bundle.meta. Deliberately not @Transactional: it touches no tenant-plane table, and the consent
 * and reader pools each run their own transaction.
 */
@Service
class ConsentBundleService implements ConsentBundles {

    /** The IDC-028 sensitivity labels: a category token that is one of these names that label. */
    static final Set<String> SENSITIVE = Set.of("mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence");
    /** The clinical category tokens this adapter reads; any other token reads nothing (it is neither an error nor a widening). */
    static final Set<String> SUPPORTED = Set.of("notes", "prescriptions", "labs", "vitals", "allergies", "conditions", "documents");
    static final String ACCESS_TAG_SYSTEM = "urn:nabd:exchange:access-id";
    static final String CONSENT_SYSTEM = "urn:nabd:consent";
    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    /** What each category may put in the bundle on top of the Patient, the Organization and the Provenance every bundle has. */
    private static final Map<String, Set<String>> TYPES = Map.of(
            "notes", Set.of("Composition", "Encounter", "Practitioner"),
            "prescriptions", Set.of("MedicationRequest"),
            "labs", Set.of("Observation", "DiagnosticReport"),
            "vitals", Set.of("Observation"),
            "allergies", Set.of("AllergyIntolerance"),
            "conditions", Set.of("Condition"),
            "documents", Set.of("DocumentReference"));

    private final ConsentArtefacts artefacts;
    private final PersonPatients personPatients;
    private final ObjectProvider<ExchangeReaderDb> readerDb;
    private final ClinicalRecordReader reader;
    private final ClinicClock clock;

    ConsentBundleService(ConsentArtefacts artefacts, PersonPatients personPatients, ObjectProvider<ExchangeReaderDb> readerDb, ClinicalRecordReader reader,
                         ClinicClock clock) {
        this.artefacts = artefacts;
        this.personPatients = personPatients;
        this.readerDb = readerDb;
        this.reader = reader;
        this.clock = clock;
    }

    @Override
    public ObjectNode buildBundle(Scope scope, UUID accessId) {
        if (scope == null || scope.artefactId() == null || accessId == null) throw bad("invalid-bundle-request", "An artefact and an access id are required.");
        if (scope.from() != null && scope.to() != null && !scope.from().isBefore(scope.to())) throw bad("invalid-bundle-request", "from must be before to.");
        Instant now = clock.now();
        ConsentArtefacts.Standing a = artefacts.standing(scope.artefactId()); // 404 unless the caller's facility is a party
        // PEP 2: whatever the caller checked, the artefact decides again, here, from the consent plane
        if (!"ACTIVE".equals(a.status()) || !now.isBefore(a.validUntil()) || (a.maxAccessCount() != null && a.accessCount() >= a.maxAccessCount())) {
            throw new ApiException(HttpStatus.GONE, "artefact-not-active", "Sharing has ended", "This consent is no longer active.");
        }
        Set<String> categories = new LinkedHashSet<>(a.categories());
        Set<String> clinical = new LinkedHashSet<>(categories);
        clinical.retainAll(SUPPORTED);
        Set<String> allowedLabels = new LinkedHashSet<>(categories);
        allowedLabels.retainAll(SENSITIVE);
        UUID patientId = personPatients.patientAt(a.region(), a.personId(), a.providingTenantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no-records", "No records", "The person has no records at the providing facility."));
        ExchangeReaderDb db = readerDb.getIfAvailable();
        if (db == null) throw ExchangeReaderDb.unavailable();

        Snapshot s = db.inTenant(a.providingTenantId(), j -> reader.read(j, a.providingTenantId(), patientId, clinical, scope.from(), scope.to()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no-records", "No records", "The person has no records at the providing facility."));

        Facility facility = new Facility(a.providingTenantId(), s.facilityName(), null);
        Set<UUID> contexts = scope.careContexts() == null || scope.careContexts().isEmpty() ? null : Set.copyOf(scope.careContexts());
        Map<String, ObjectNode> resources = new LinkedHashMap<>(); // type/id: the Patient and the Organization appear once
        Set<String> clinicalKeys = new LinkedHashSet<>();
        add(resources, null, FhirMapper.clinical(HiType.WELLNESS_RECORD, records(facility, s, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of())).get(0));
        resources.put("Organization/" + facility.id(), organization(facility));

        // notes and prescriptions: one consult per visit, each side only when its category is named (a note's Medications section is a prescription disclosure)
        Map<UUID, Tied<ClinicalRecordReader.NoteRow>> notes = new LinkedHashMap<>();
        Map<UUID, Tied<ClinicalRecordReader.RxRow>> rxs = new LinkedHashMap<>();
        s.notes().stream().filter(n -> inContext(s, n, contexts) && labelsOk(n.value().sensitivity(), allowedLabels)).forEach(n -> notes.put(n.queueEntryId(), n));
        s.prescriptions().stream().filter(r -> inContext(s, r, contexts) && labelsOk(r.value().sensitivity(), allowedLabels)).forEach(r -> rxs.put(r.queueEntryId(), r));
        Set<UUID> visits = new LinkedHashSet<>(notes.keySet());
        visits.addAll(rxs.keySet());
        for (UUID q : visits) {
            ClinicalRecordReader.Visit v = s.visits().get(q);
            if (v == null) continue; // a note with no visit in this tenant is not a record of an encounter: leave it out
            Tied<ClinicalRecordReader.NoteRow> n = notes.get(q);
            Tied<ClinicalRecordReader.RxRow> r = rxs.get(q);
            Set<UUID> staff = new LinkedHashSet<>();
            staff.add(v.doctorId());
            if (n != null) {
                staff.add(n.value().authorId());
                n.value().amendments().forEach(am -> staff.add(am.authorId()));
            }
            if (r != null) staff.add(r.value().prescriberId());
            Consult c = new Consult(facility, s.patient(),
                    new Encounter(v.encounterId(), v.status(), v.startedAt(), v.doctorId()),
                    n == null ? null : new Note(n.value().id(), n.value().authorId(), n.value().signedAt(), n.value().subjective(), n.value().objective(),
                            n.value().assessment(), n.value().plan(), n.value().diagnosis(), n.value().amendments(), n.value().sensitivity()),
                    r == null ? null : new Prescription(r.value().prescriberId(), r.value().signedAt(), r.value().lines(), r.value().sensitivity()),
                    staff.stream().filter(id -> id != null && s.staffNames().containsKey(id)).map(id -> new Practitioner(id, s.staffNames().get(id), null, null)).toList());
            FhirMapper.map(c).forEach(x -> add(resources, clinicalKeys, x));
        }

        // labs: a report lists only the results that are themselves in scope; a report flagged sensitive with no label to check is withheld (fail closed)
        List<ClinicalFhir.LabResult> results = new ArrayList<>();
        Map<UUID, Set<String>> orderLabels = new LinkedHashMap<>();
        Map<UUID, List<UUID>> orderResults = new LinkedHashMap<>();
        s.labResults().stream().filter(l -> inContext(s, l, contexts) && labelsOk(l.value().result().sensitivity(), allowedLabels)).forEach(l -> {
            results.add(l.value().result());
            orderLabels.computeIfAbsent(l.value().orderId(), k -> new LinkedHashSet<>()).addAll(l.value().result().sensitivity());
            orderResults.computeIfAbsent(l.value().orderId(), k -> new ArrayList<>()).add(l.value().result().id());
        });
        List<ClinicalFhir.LabReport> reports = new ArrayList<>();
        s.labReports().stream().filter(r -> inContext(s, r, contexts)).forEach(r -> {
            Set<String> labels = orderLabels.getOrDefault(r.value().orderId(), Set.of());
            if (r.value().sensitive() && labels.isEmpty()) return;
            reports.add(new ClinicalFhir.LabReport(r.value().id(), "Laboratory report v" + r.value().version(), r.value().version() > 1 ? "amended" : "released", r.value().releasedAt(),
                    orderResults.getOrDefault(r.value().orderId(), List.of()), List.copyOf(labels)));
        });
        List<ClinicalFhir.Vitals> vitals = s.vitals().stream().filter(x -> inContext(s, x, contexts)).map(Tied::value).toList();
        // allergies and conditions belong to no encounter: a care-context restriction leaves them out
        List<ClinicalFhir.Allergy> allergies = contexts != null ? List.<ClinicalFhir.Allergy>of() : s.allergies().stream().filter(x -> labelsOk(x.sensitivity(), allowedLabels)).toList();
        List<ClinicalFhir.Condition> conditions = contexts != null ? List.<ClinicalFhir.Condition>of() : s.conditions().stream().filter(x -> labelsOk(x.sensitivity(), allowedLabels)).toList();
        List<ClinicalFhir.Document> docs = s.documents().stream().filter(d -> inContext(s, d, contexts) && labelsOk(d.value().sensitivity(), allowedLabels)).map(Tied::value).toList();
        ClinicalFhir.Records rec = records(facility, s, vitals, results, reports, allergies, conditions, List.of(), docs);
        for (HiType t : List.of(HiType.DIAGNOSTIC_REPORT, HiType.WELLNESS_RECORD, HiType.OP_CONSULTATION, HiType.DISCHARGE_SUMMARY, HiType.HEALTH_DOCUMENT_RECORD)) {
            FhirMapper.clinical(t, rec).forEach(x -> add(resources, clinicalKeys, x));
        }

        // the last gate: a type no named category may carry never leaves, whatever a mapper produced
        Set<String> typeAllowed = new LinkedHashSet<>(Set.of("Patient", "Organization"));
        clinical.forEach(c -> typeAllowed.addAll(TYPES.get(c)));
        resources.values().removeIf(r -> !typeAllowed.contains(r.get("resourceType").asString()));
        clinicalKeys.removeIf(k -> !resources.containsKey(k));
        return bundle(a, facility, accessId, now, resources, clinicalKeys);
    }

    private static ClinicalFhir.Records records(Facility f, Snapshot s, List<ClinicalFhir.Vitals> vitals, List<ClinicalFhir.LabResult> results,
                                                List<ClinicalFhir.LabReport> reports, List<ClinicalFhir.Allergy> allergies, List<ClinicalFhir.Condition> conditions,
                                                List<ClinicalFhir.Immunisation> immunisations, List<ClinicalFhir.Document> documents) {
        return new ClinicalFhir.Records(f, s.patient(), vitals, results, reports, allergies, conditions, immunisations, documents);
    }

    private static void add(Map<String, ObjectNode> resources, Set<String> clinicalKeys, ObjectNode r) {
        String key = r.get("resourceType").asString() + "/" + r.get("id").asString();
        if (resources.putIfAbsent(key, r) == null && clinicalKeys != null && !"Patient".equals(r.get("resourceType").asString())
                && !"Organization".equals(r.get("resourceType").asString())) {
            clinicalKeys.add(key);
        }
    }

    /** A care-context restriction keeps a row only when its visit (or lab order encounter) is one of the named encounters. */
    private static boolean inContext(Snapshot s, Tied<?> row, Set<UUID> contexts) {
        if (contexts == null) return true;
        ClinicalRecordReader.Visit v = row.queueEntryId() == null ? null : s.visits().get(row.queueEntryId());
        return (v != null && contexts.contains(v.encounterId())) || (row.encounterId() != null && contexts.contains(row.encounterId()));
    }

    /** A row is disclosed only when every label it carries is named by the artefact. */
    static boolean labelsOk(List<String> labels, Set<String> allowed) {
        return labels == null || allowed.containsAll(labels);
    }

    private static ObjectNode organization(Facility f) {
        ObjectNode o = F.objectNode().put("resourceType", "Organization").put("id", f.id().toString());
        o.put("name", f.name());
        return o;
    }

    private static ObjectNode bundle(ConsentArtefacts.Standing a, Facility facility, UUID accessId, Instant now, Map<String, ObjectNode> resources, Set<String> clinicalKeys) {
        ObjectNode b = F.objectNode().put("resourceType", "Bundle").put("id", accessId.toString()).put("type", "collection");
        ObjectNode meta = b.putObject("meta");
        ArrayNode tags = meta.putArray("tag");
        tags.addObject().put("system", ACCESS_TAG_SYSTEM).put("code", accessId.toString());
        tags.addObject().put("system", CONSENT_SYSTEM).put("code", a.publicRef());
        b.put("timestamp", now.toString());
        ObjectNode prov = F.objectNode().put("resourceType", "Provenance").put("id", accessId.toString());
        ArrayNode target = prov.putArray("target");
        (clinicalKeys.isEmpty() ? resources.keySet().stream().filter(k -> k.startsWith("Patient/")).toList() : List.copyOf(clinicalKeys))
                .forEach(k -> target.addObject().put("reference", k));
        prov.put("recorded", now.toString());
        prov.putArray("policy").add("urn:nabd:consent:" + a.publicRef());
        ObjectNode agent = prov.putArray("agent").addObject();
        agent.putObject("type").putArray("coding").addObject().put("system", "http://terminology.hl7.org/CodeSystem/v3-ParticipationType")
                .put("code", "CST").put("display", "custodian");
        agent.putObject("who").put("reference", "Organization/" + facility.id()).put("display", facility.name());
        ObjectNode entity = prov.putArray("entity").addObject().put("role", "source");
        entity.putObject("what").put("display", "Consent " + a.publicRef()).putObject("identifier").put("system", CONSENT_SYSTEM).put("value", a.publicRef());
        ArrayNode entries = b.putArray("entry");
        resources.values().forEach(r -> entries.addObject().set("resource", r));
        entries.addObject().set("resource", prov);
        return b;
    }

    private static ApiException bad(String code, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, "Invalid request", detail);
    }
}
