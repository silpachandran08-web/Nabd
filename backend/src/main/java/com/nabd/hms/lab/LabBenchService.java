package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabBenchDtos.Manifest;
import com.nabd.hms.lab.LabBenchDtos.ManifestRequest;
import com.nabd.hms.lab.LabBenchDtos.ReceiptRequest;
import com.nabd.hms.lab.LabBenchDtos.ReceiptResponse;
import com.nabd.hms.lab.LabBenchDtos.RecollectionTask;
import com.nabd.hms.lab.LabBenchDtos.RecollectionTasks;
import com.nabd.hms.lab.LabBenchDtos.RejectRequest;
import com.nabd.hms.lab.LabBenchDtos.RejectResponse;
import com.nabd.hms.lab.LabBenchDtos.SampleEvent;
import com.nabd.hms.lab.LabBenchDtos.Timeline;
import com.nabd.hms.lab.LabCollectionRepository.SampleRow;
import com.nabd.hms.patient.api.PatientSummaries;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-046: chain of custody at the bench. Receive (typed or scanned, batch, optionally against a transfer manifest), reject with a
 * reason that reopens the tests for collection and tells the patient, and the per-sample timeline. Every status change is one
 * append-only lab_sample_events row. Audit and event payloads carry ids, counts and the reason code only.
 */
@Service
public class LabBenchService {

    private final LabBenchRepository repo;
    private final LabCollectionRepository samples;
    private final LabOrderRepository orders;
    private final TenantContext tenantContext;
    private final EventPublisher events;
    private final ClinicClock clock;
    private final PatientSummaries patients;
    private final NotificationPort notifications;
    private final AuditService audit;
    private final ActorDirectory actors;

    LabBenchService(LabBenchRepository repo, LabCollectionRepository samples, LabOrderRepository orders, TenantContext tenantContext,
                    EventPublisher events, ClinicClock clock, PatientSummaries patients, NotificationPort notifications, AuditService audit,
                    ActorDirectory actors) {
        this.repo = repo;
        this.samples = samples;
        this.orders = orders;
        this.tenantContext = tenantContext;
        this.events = events;
        this.clock = clock;
        this.patients = patients;
        this.notifications = notifications;
        this.audit = audit;
        this.actors = actors;
    }

    /** Accessions are upper case; a typed or scanned value is trimmed and de-duplicated, order kept. */
    private static List<String> normalise(List<String> raw) {
        Set<String> out = new LinkedHashSet<>();
        raw.forEach(a -> out.add(a.trim().toUpperCase(Locale.ROOT)));
        out.remove("");
        if (out.isEmpty()) throw validation("Give at least one accession.");
        return new ArrayList<>(out);
    }

    private static ApiException validation(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private static ApiException conflict(String slug, String title, String detail) {
        return new ApiException(HttpStatus.CONFLICT, slug, title, detail);
    }

    private void audit(UUID tenantId, UUID staffId, String ip, String action, String type, UUID id, Map<String, Object> details) {
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, action, type, id, null, details);
    }

    @Transactional
    public ReceiptResponse receive(UUID staffId, String ip, ReceiptRequest req) {
        UUID tenantId = tenantContext.current();
        List<String> accessions = normalise(req.accessions());
        LabBenchRepository.Manifest manifest = req.manifestId() == null ? null
                : repo.manifest(tenantId, req.manifestId()).orElseThrow(() -> ApiException.notFound("Manifest not found."));
        Map<String, SampleRow> found = new HashMap<>();
        repo.lockByAccessions(tenantId, accessions).forEach(s -> found.put(s.accession(), s));

        List<String> received = new ArrayList<>(), unknown = new ArrayList<>(), notReceivable = new ArrayList<>();
        var now = clock.now();
        for (String acc : accessions) {
            SampleRow s = found.get(acc);
            if (s == null) {
                unknown.add(acc);
            } else if ("collected".equals(s.status()) || "in_transit".equals(s.status())) {
                repo.markReceived(tenantId, s.id(), staffId, now);
                repo.addEvent(tenantId, s.id(), s.status(), "received", staffId, manifest == null ? null : "manifest " + manifest.id());
                received.add(acc);
            } else if ("rejected".equals(s.status()) || "disposed".equals(s.status())) {
                notReceivable.add(acc);
            } else {
                received.add(acc); // already at the bench or past it: a repeated scan changes nothing
            }
        }

        List<String> missing = List.of();
        if (manifest != null) {
            missing = repo.manifestLines(tenantId, manifest.id()).stream()
                    .filter(l -> "collected".equals(l[1]) || "in_transit".equals(l[1])).map(l -> l[0]).toList();
            if (missing.isEmpty()) repo.markManifestReceived(tenantId, manifest.id());
        }
        audit(tenantId, staffId, ip, "lab.sample.receive", "lab_sample", null, Map.of("received", received.size(), "unknown", unknown.size(),
                "notReceivable", notReceivable.size(), "missing", missing.size()));
        return new ReceiptResponse(received, unknown, notReceivable, missing);
    }

    /** Collected samples leave a collection centre under one manifest and become in_transit. 400 unknown accession, 409 not just collected. */
    @Transactional
    public Manifest createManifest(UUID staffId, String ip, ManifestRequest req) {
        UUID tenantId = tenantContext.current();
        List<String> accessions = normalise(req.accessions());
        List<SampleRow> rows = repo.lockByAccessions(tenantId, accessions);
        if (rows.size() != accessions.size()) {
            Set<String> have = new LinkedHashSet<>();
            rows.forEach(r -> have.add(r.accession()));
            throw validation("Unknown accession: " + accessions.stream().filter(a -> !have.contains(a)).findFirst().orElse(""));
        }
        for (SampleRow r : rows) {
            if (!"collected".equals(r.status())) {
                throw conflict("sample-not-collected", "Sample not just collected", "Sample " + r.accession() + " is " + r.status() + " and cannot go on a manifest.");
            }
        }
        UUID id = repo.insertManifest(tenantId, req.fromLocation().trim(), req.toLocation() == null || req.toLocation().isBlank() ? null : req.toLocation().trim(), staffId);
        for (SampleRow r : rows) {
            repo.addManifestLine(tenantId, id, r.id());
            repo.markStatus(tenantId, r.id(), "in_transit");
            repo.addEvent(tenantId, r.id(), "collected", "in_transit", staffId, "manifest " + id);
        }
        audit(tenantId, staffId, ip, "lab.manifest.create", "lab_transfer_manifest", id, Map.of("sampleCount", rows.size()));
        LabBenchRepository.Manifest m = repo.manifest(tenantId, id).orElseThrow();
        return new Manifest(m.id(), m.fromLocation(), m.toLocation(), m.sentAt(), m.receivedAt(), accessions);
    }

    /** 404 sample, 409 already-processed (processed, stored, disposed, or results entered). A repeated reject returns the same task. */
    @Transactional
    public RejectResponse reject(UUID sampleId, UUID staffId, String ip, RejectRequest req) {
        UUID tenantId = tenantContext.current();
        String note = req.note() == null || req.note().isBlank() ? null : req.note().trim();
        if ("other".equals(req.reason()) && note == null) throw validation("A note is required when the reason is 'other'.");
        SampleRow s = repo.lockById(tenantId, sampleId).orElseThrow(() -> ApiException.notFound("Sample not found."));
        if ("rejected".equals(s.status())) {
            return new RejectResponse(repo.insertTask(tenantId, s.id(), s.orderId(), req.reason(), note, staffId), "none");
        }
        if (!Set.of("collected", "in_transit", "received").contains(s.status()) || repo.hasResults(tenantId, s.id())) {
            throw conflict("already-processed", "Sample already processed", "A processed sample cannot be rejected.");
        }
        repo.markRejected(tenantId, s.id(), req.reason());
        repo.addEvent(tenantId, s.id(), s.status(), "rejected", staffId, req.reason() + (note == null ? "" : ": " + note));
        repo.reopenItems(tenantId, s.id());
        repo.settleOrder(tenantId, s.orderId());
        UUID task = repo.insertTask(tenantId, s.id(), s.orderId(), req.reason(), note, staffId);

        String notice = patientNotice(s);
        audit(tenantId, staffId, ip, "lab.sample.reject", "lab_sample", s.id(), Map.of("reason", req.reason()));
        events.publish(tenantId, DomainEventType.LAB_SAMPLE_REJECTED, s.id(), Map.of("sampleId", s.id().toString(), "orderId", s.orderId().toString(), "reason", req.reason()));
        return new RejectResponse(task, notice);
    }

    /** The 'please revisit' utility message: first name only. A clinic without an approved template still rejects the sample; the answer says why nothing was sent. */
    @Transactional
    String patientNotice(SampleRow s) {
        UUID tenantId = tenantContext.current();
        var order = orders.find(tenantId, s.orderId(), false);
        var patient = order.flatMap(o -> patients.find(o.patientId()));
        if (patient.isEmpty()) return "none";
        if (!notifications.sendable(NotificationPurpose.LAB_RECOLLECT, null)) return "template_missing";
        return notifications.request(new NotificationRequest(NotificationPurpose.LAB_RECOLLECT, "lab_sample", s.id(), patient.get().id(), null, null,
                List.of(patient.get().name().trim().split("\\s+")[0]), null, null, null, "lab-recollect:" + s.id())).status();
    }

    @Transactional(readOnly = true)
    public RecollectionTasks tasks(String status) {
        UUID tenantId = tenantContext.current();
        if (!"open".equals(status) && !"done".equals(status)) throw validation("status is open or done.");
        return new RecollectionTasks(repo.tasks(tenantId, status).stream().map(t -> new RecollectionTask(t.id(), t.orderId(), t.sampleId(), t.accession(),
                t.reason(), t.note(), t.status(), t.createdAt())).toList());
    }

    /** The manifests still waiting to be received, for the bench's picker. */
    @Transactional(readOnly = true)
    public LabBenchDtos.Manifests openManifests() {
        UUID tenantId = tenantContext.current();
        return new LabBenchDtos.Manifests(repo.openManifests(tenantId).stream().map(m -> new Manifest(m.id(), m.fromLocation(), m.toLocation(), m.sentAt(), null,
                repo.manifestLines(tenantId, m.id()).stream().map(l -> l[0]).toList())).toList());
    }

    /** ref: the sample id or its accession. */
    @Transactional(readOnly = true)
    public Timeline timeline(String ref) {
        UUID tenantId = tenantContext.current();
        UUID id = null;
        try {
            id = UUID.fromString(ref.trim());
        } catch (IllegalArgumentException ignored) {
            // an accession
        }
        SampleRow s = (id != null ? samples.findById(tenantId, id) : samples.findByAccession(tenantId, ref.trim().toUpperCase(Locale.ROOT)))
                .orElseThrow(() -> ApiException.notFound("Sample not found."));
        UUID sampleId = s.id();
        var rows = repo.events(tenantId, sampleId);
        Map<UUID, ActorDirectory.Actor> names = actors.findActors(tenantId, rows.stream().map(LabBenchRepository.Event::actorId).filter(java.util.Objects::nonNull).distinct().toList());
        return new Timeline(s.id(), s.accession(), s.status(), rows.stream().map(e -> new SampleEvent(e.fromStatus(), e.toStatus(), e.actorId(),
                e.actorId() == null || names.get(e.actorId()) == null ? null : names.get(e.actorId()).name(), e.at(), e.note())).toList());
    }
}
