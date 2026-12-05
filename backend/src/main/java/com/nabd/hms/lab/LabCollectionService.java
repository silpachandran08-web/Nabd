package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.lab.LabCollectionDtos.CollectionPlan;
import com.nabd.hms.lab.LabCollectionDtos.CollectionRequest;
import com.nabd.hms.lab.LabCollectionDtos.PlannedContainer;
import com.nabd.hms.lab.LabCollectionDtos.PlannedItem;
import com.nabd.hms.patient.api.PatientSummaries;
import com.nabd.hms.lab.LabCollectionDtos.CollectionResponse;
import com.nabd.hms.lab.LabCollectionDtos.ContainerRequest;
import com.nabd.hms.lab.LabCollectionDtos.Sample;
import com.nabd.hms.lab.LabCollectionRepository.SampleRow;
import com.nabd.hms.lab.LabOrderRepository.ItemRow;
import com.nabd.hms.lab.LabOrderRepository.OrderRow;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-045: sample collection. Groups containers by sample type, generates accession numbers unique per tenant per day,
 * checks fasting hours against test requirements, and publishes the lab.sample.collected.v1 event.
 * shortcut: container draw order is seeded per tenant from migration (NEEDS LAB REVIEW by clinic staff, not shown here).
 */
@Service
public class LabCollectionService {

    private final LabCollectionRepository samples;
    private final LabOrderRepository orders;
    private final LabRepository catalogue;
    private final TenantContext tenantContext;
    private final EventPublisher events;
    private final JdbcTemplate jdbc;
    private final ClinicClock clock;
    private final PatientSummaries patients;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final LabBenchRepository bench;

    /** Catalogue container code -> the name its draw position is stored under in lab_container_order. NEEDS LAB REVIEW (decision 197). */
    private static final Map<String, String> DRAW_NAME = Map.of("citrate_blue", "Citrate", "sst_gold", "Serum Separator (SST)",
            "heparin_green", "Heparin", "edta_lavender", "EDTA", "fluoride_grey", "Glucose", "plain_red", "Plain");

    LabCollectionService(LabCollectionRepository samples, LabOrderRepository orders, LabRepository catalogue,
                         TenantContext tenantContext, EventPublisher events, JdbcTemplate jdbc, ClinicClock clock, PatientSummaries patients,
                         AuditService audit, ActorDirectory actors, LabBenchRepository bench) {
        this.samples = samples;
        this.orders = orders;
        this.catalogue = catalogue;
        this.tenantContext = tenantContext;
        this.events = events;
        this.jdbc = jdbc;
        this.clock = clock;
        this.patients = patients;
        this.audit = audit;
        this.actors = actors;
        this.bench = bench;
    }

    @Transactional
    public CollectionResponse collect(UUID orderId, UUID staffId, String ip, CollectionRequest req) {
        UUID tenantId = tenantContext.current();

        // Fetch and validate the order.
        Optional<OrderRow> orderOpt = orders.find(tenantId, orderId, true); // row lock: a parallel collect waits, then sees 'collected' and gets 409
        if (orderOpt.isEmpty()) throw ApiException.notFound("Order not found.");
        OrderRow order = orderOpt.get();

        requireCollectable(order);

        // Fetch order items to build a map of test requirements.
        List<ItemRow> items = orders.items(tenantId, List.of(orderId));
        if (items.isEmpty()) throw ApiException.notFound("Order has no items.");
        Map<UUID, ItemRow> itemsById = new HashMap<>();
        items.forEach(i -> itemsById.put(i.id(), i));

        // Fetch tests to get their container and fasting requirements.
        Set<UUID> testIds = new HashSet<>();
        items.forEach(i -> testIds.add(i.testId()));
        List<LabRepository.TestRow> tests = catalogue.testsByIds(tenantId, testIds);
        if (tests.size() != testIds.size()) throw ApiException.notFound("One or more tests not found.");
        Map<UUID, LabRepository.TestRow> testsById = new HashMap<>();
        tests.forEach(t -> testsById.put(t.id(), t));

        // Build a map of test id -> fasting requirement from the order.
        Map<UUID, Integer> testFastingRequirements = new HashMap<>();
        if (order.fastingHours() != null) {
            items.forEach(i -> testFastingRequirements.put(i.testId(), order.fastingHours()));
        }

        // Validate containers: each must map to at least one item in the order.
        Map<String, List<UUID>> containerToItems = new LinkedHashMap<>();
        Set<UUID> submitted = new HashSet<>();
        for (ContainerRequest cr : req.containers()) {
            List<UUID> itemsForContainer = new ArrayList<>();
            for (UUID itemId : cr.testItemIds()) {
                if (!itemsById.containsKey(itemId)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                            "Order item " + itemId + " not found in this order.");
                }
                if (!"ordered".equals(itemsById.get(itemId).status())) {
                    throw new ApiException(HttpStatus.CONFLICT, "already-collected", "Already collected", "A test in this request is already collected.");
                }
                if (!submitted.add(itemId)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                            "Order item " + itemId + " is listed more than once.");
                }
                itemsForContainer.add(itemId);
            }
            if (containerToItems.putIfAbsent(cr.container(), itemsForContainer) != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                        "Container " + cr.container() + " is listed more than once.");
            }
        }

        // Check fasting: actual below the requirement (0 hours, or not stated, counts as below) marks the sample non-fasting.
        int actualFasting = req.fastingHours() != null ? req.fastingHours() : 0;
        boolean nonFasting = testFastingRequirements.values().stream().anyMatch(required -> actualFasting < required);

        // Generate accession numbers and insert samples.
        List<Sample> created = new ArrayList<>();
        for (String container : containerToItems.keySet()) {
            String accession = nextAccession(tenantId);
            UUID sampleId = samples.insertSample(tenantId, orderId, accession, container,
                    null, // sample_type: set from container name or test, not enforced here
                    staffId, req.collectedAt(), req.fastingHours(), nonFasting);

            // Link the sample to its order items.
            for (UUID itemId : containerToItems.get(container)) {
                samples.linkSampleItem(tenantId, sampleId, itemId);
            }

            bench.addEvent(tenantId, sampleId, null, "collected", staffId, null); // PHL-046: the first row of the sample's timeline
            created.add(new Sample(sampleId, accession, container));
        }

        // The order is now collected: the worklist moves it, a second collection gets 409 and the order can no longer be cancelled.
        jdbc.update("UPDATE lab_orders SET status = 'collected' WHERE tenant_id = ? AND id = ? AND status = 'ordered'", tenantId, orderId);
        // Only the items a sample covers; the rest stay 'ordered'.
        for (UUID itemId : submitted) {
            jdbc.update("UPDATE lab_order_items SET status = 'collected' WHERE tenant_id = ? AND id = ? AND status = 'ordered'", tenantId, itemId);
        }

        // PHL-046: a recollection after a rejection closes the desk's task and puts the order back where its items say
        if (bench.closeTasksCovered(tenantId, orderId, new ArrayList<>(submitted)) > 0) bench.settleOrder(tenantId, orderId);

        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, "lab.sample.collect", "lab_order", orderId, null,
                Map.of("sampleCount", created.size(), "itemCount", submitted.size())); // ids and counts only, no PHI

        // Publish event.
        List<UUID> sampleIds = created.stream().map(Sample::sampleId).toList();
        events.publish(tenantId, DomainEventType.LAB_SAMPLE_COLLECTED, orderId, Map.of(
                "sampleIds", sampleIds.stream().map(UUID::toString).toList()
        ));

        return new CollectionResponse(created);
    }

    private static void requireCollectable(OrderRow order) {
        if ("cancelled".equals(order.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-cancelled", "Order cancelled",
                    "Cannot collect samples from a cancelled order.");
        }
        if ("collected".equals(order.status()) || "in_progress".equals(order.status())
                || "partially_resulted".equals(order.status()) || "resulted".equals(order.status())
                || "validated".equals(order.status()) || "released".equals(order.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "already-collected", "Already collected",
                    "Samples for this order have already been collected.");
        }
    }

    /**
     * The collection screen's proposal: the order's tests grouped by catalogue container, containers in order of draw, plus who to
     * identify. Containers with no draw order configured go last. 404 order, 409 cancelled or already collected.
     */
    @Transactional(readOnly = true)
    public CollectionPlan plan(UUID orderId) {
        UUID tenantId = tenantContext.current();
        OrderRow order = orders.find(tenantId, orderId, false).orElseThrow(() -> ApiException.notFound("Order not found."));
        requireCollectable(order);
        PatientSummaries.Summary patient = patients.find(order.patientId()).orElseThrow(() -> ApiException.notFound("Patient not found."));
        List<ItemRow> items = orders.items(tenantId, List.of(orderId)).stream().filter(i -> "ordered".equals(i.status())).toList(); // PHL-046: after a rejection only the tests still to collect
        Map<UUID, LabRepository.TestRow> tests = new HashMap<>();
        catalogue.testsByIds(tenantId, items.stream().map(ItemRow::testId).collect(java.util.stream.Collectors.toSet()))
                .forEach(t -> tests.put(t.id(), t));
        Map<String, Integer> draw = new HashMap<>();
        jdbc.query("SELECT container_name, draw_sequence FROM lab_container_order WHERE tenant_id = ?",
                rs -> { draw.put(rs.getString(1), rs.getInt(2)); }, tenantId);
        Map<String, List<PlannedItem>> byContainer = new LinkedHashMap<>();
        Map<String, String> sampleTypes = new HashMap<>();
        for (ItemRow i : items) {
            LabRepository.TestRow t = tests.get(i.testId());
            if (t == null) continue;
            byContainer.computeIfAbsent(t.container(), k -> new ArrayList<>()).add(new PlannedItem(i.id(), t.code(), t.name()));
            sampleTypes.putIfAbsent(t.container(), t.sampleType());
        }
        List<PlannedContainer> containers = byContainer.entrySet().stream()
                .map(e -> new PlannedContainer(e.getKey(), sampleTypes.get(e.getKey()), draw.get(DRAW_NAME.get(e.getKey())), e.getValue()))
                .sorted(java.util.Comparator.comparing(PlannedContainer::drawSequence, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                        .thenComparing(PlannedContainer::container))
                .toList();
        return new CollectionPlan(orderId, order.patientId(), patient.name(), patient.mrn(), order.fastingHours(), containers);
    }

    /**
     * Generate the next accession number for this tenant on the current day. Format: tenant-day-sequence (e.g., ABC-20261124-001).
     * This is unique per (tenant, day) and concurrent-safe through database sequence: ON CONFLICT increments atomically.
     */
    private String nextAccession(UUID tenantId) {
        LocalDate today = clock.today(tenantId);
        String dateStr = today.toString().replace("-", "");
        // Atomically increment the sequence for this (tenant, date) pair. The ON CONFLICT DO UPDATE ensures
        // atomicity under concurrent inserts from different transactions.
        Integer seqNum = jdbc.queryForObject(
                "INSERT INTO lab_accession_sequences (tenant_id, sequence_date, next_number) VALUES (?, ?, 1) "
                        + "ON CONFLICT (tenant_id, sequence_date) DO UPDATE SET next_number = lab_accession_sequences.next_number + 1 "
                        + "RETURNING next_number",
                Integer.class, tenantId, today);
        return String.format("%s-%s-%03d", tenantId.toString().substring(0, 3).toUpperCase(Locale.ROOT),
                dateStr, seqNum);
    }

    /**
     * Fetch a sample label as PDF. The spec allows both ZPL (printer command) and HTML rendering; we render HTML via SimplePdf.
     */
    @Transactional(readOnly = true)
    public byte[] sampleLabel(String accession) {
        UUID tenantId = tenantContext.current();
        Optional<SampleRow> sampleOpt = samples.findByAccession(tenantId, accession);
        if (sampleOpt.isEmpty()) throw ApiException.notFound("Sample not found.");
        SampleRow sample = sampleOpt.get();

        // Label lines: patient initials (never the full name), accession, container, collected date. Age/sex: not on the label yet
        // (PatientSummaries carries only name and MRN; decision 197).
        String initials = orders.find(tenantId, sample.orderId(), false)
                .flatMap(o -> patients.find(o.patientId())).map(p -> initials(p.name())).orElse("");
        List<String> lines = List.of(
                "PATIENT: " + initials,
                "ACCESSION: " + sample.accession(),
                "CONTAINER: " + sample.container(),
                "COLLECTED: " + sample.collectedAt(),
                sample.nonFasting() ? "NON-FASTING" : ""
        );

        return LabPdf.render(LabPdf.A4, lines, sample.accession());
    }

    /** First letter of each name part, so the tube carries no full name. */
    static String initials(String name) {
        StringBuilder sb = new StringBuilder();
        for (String part : name == null ? new String[0] : name.trim().split("\\s+")) {
            if (!part.isEmpty()) sb.appendCodePoint(part.codePointAt(0));
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }
}
