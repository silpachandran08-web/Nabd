package com.nabd.hms.lab;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.lab.LabCollectionRepository.SampleRow;
import com.nabd.hms.lab.LabResultDtos.Entry;
import com.nabd.hms.lab.LabResultDtos.ResultsRequest;
import com.nabd.hms.lab.LabSendOutDtos.Created;
import com.nabd.hms.lab.LabSendOutDtos.Partner;
import com.nabd.hms.lab.LabSendOutDtos.PartnerRequest;
import com.nabd.hms.lab.LabSendOutDtos.SendOut;
import com.nabd.hms.lab.LabSendOutDtos.SendOutRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-055: tests the lab does not run go to a partner lab under a manifest. Creating the manifest dispatches it (its samples become
 * in_transit, one chain-of-custody event each); partner results come back as an uploaded PDF and/or entered values (PHL-047 path), so
 * the one report prints "Performed at <partner>". A send-out is overdue once dispatch + the partner's TAT has passed without results.
 * Audit and event payloads carry ids and counts only. The Nabd-to-Nabd electronic mirror through the exchange is not built here.
 */
@Service
public class LabSendOutService {

    private final LabSendOutRepository repo;
    private final LabBenchRepository bench;
    private final LabResultService results;
    private final TenantContext tenantContext;
    private final EventPublisher events;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;

    LabSendOutService(LabSendOutRepository repo, LabBenchRepository bench, LabResultService results, TenantContext tenantContext, EventPublisher events,
                      ClinicClock clock, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.bench = bench;
        this.results = results;
        this.tenantContext = tenantContext;
        this.events = events;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
    }

    private static ApiException validation(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private void audit(UUID tenantId, UUID staffId, String ip, String action, String type, UUID id, Map<String, Object> details) {
        String[] a = actors.findActor(tenantId, staffId).map(x -> new String[]{x.name(), x.role()}).orElse(new String[]{"Unknown", "Unknown"});
        audit.record(tenantId, "staff", staffId, a[0], a[1], ip, action, type, id, null, details);
    }

    @Transactional
    public Partner createPartner(UUID staffId, String ip, PartnerRequest req) {
        UUID tenantId = tenantContext.current();
        try {
            Partner p = repo.insertPartner(tenantId, req);
            audit(tenantId, staffId, ip, "lab.partner.create", "lab_partner_lab", p.id(), Map.of("tatMinutes", p.tatMinutes()));
            return p;
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "partner-exists", "Partner exists", "A partner lab with this name already exists.");
        }
    }

    @Transactional(readOnly = true)
    public List<Partner> partners() {
        return repo.partners(tenantContext.current());
    }

    /** 404 partner or sample, 409 a sample not just collected or a test already sent out. */
    @Transactional
    public Created dispatch(UUID staffId, String ip, SendOutRequest req) {
        UUID tenantId = tenantContext.current();
        Partner partner = repo.partner(tenantId, req.partnerLabId()).orElseThrow(() -> ApiException.notFound("Partner lab not found."));
        List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(req.sampleIds()));
        Map<UUID, SampleRow> samples = new LinkedHashMap<>();
        for (UUID id : ids) { // locked one by one in the caller's order; a parallel dispatch of the same sample waits and then sees in_transit
            SampleRow s = bench.lockById(tenantId, id).orElseThrow(() -> ApiException.notFound("Sample not found."));
            if (!"collected".equals(s.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "sample-not-collected", "Sample not just collected", "Sample " + s.accession() + " is " + s.status() + " and cannot be sent out.");
            }
            samples.put(id, s);
        }
        Instant now = clock.now();
        UUID sendOutId = repo.insertSendOut(tenantId, partner.id(), staffId, now, now.plus(partner.tatMinutes(), ChronoUnit.MINUTES));
        int lines = 0;
        for (Object[] row : repo.itemsOfSamples(tenantId, ids)) {
            BigDecimal cost = partner.costList().get((String) row[2]);
            try {
                repo.insertLine(tenantId, sendOutId, (UUID) row[0], (UUID) row[1], cost);
            } catch (DuplicateKeyException e) {
                throw new ApiException(HttpStatus.CONFLICT, "already-sent-out", "Already sent out", "A test of these samples is already on a send-out.");
            }
            lines++;
        }
        if (lines == 0) throw validation("The samples hold no tests to send.");
        for (SampleRow s : samples.values()) {
            bench.markStatus(tenantId, s.id(), "in_transit");
            bench.addEvent(tenantId, s.id(), "collected", "in_transit", staffId, "send-out " + sendOutId);
        }
        audit(tenantId, staffId, ip, "lab.send_out.dispatch", "lab_send_out", sendOutId, Map.of("partnerLabId", partner.id().toString(), "sampleCount", samples.size(), "lineCount", lines));
        events.publish(tenantId, DomainEventType.LAB_SEND_OUT_DISPATCHED, sendOutId, Map.of("manifestId", sendOutId.toString(), "partnerLabId", partner.id().toString()));
        return new Created(sendOutId);
    }

    @Transactional(readOnly = true)
    public List<SendOut> list(boolean openOnly, boolean overdueOnly) {
        UUID tenantId = tenantContext.current();
        Instant now = clock.now();
        return repo.heads(tenantId, openOnly || overdueOnly).stream().map(h -> view(tenantId, h, now)).filter(s -> !overdueOnly || s.overdue()).toList();
    }

    /** The manifest with its lines, for the printout. 404. */
    @Transactional(readOnly = true)
    public SendOut get(UUID id) {
        UUID tenantId = tenantContext.current();
        return view(tenantId, repo.head(tenantId, id).orElseThrow(() -> ApiException.notFound("Send-out not found.")), clock.now());
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    SendOut view(UUID tenantId, LabSendOutRepository.Head h, Instant now) {
        boolean overdue = !"completed".equals(h.status()) && now.isAfter(h.dueAt());
        return new SendOut(h.id(), h.partnerLabId(), h.partnerName(), h.status(), h.dispatchedAt(), h.dueAt(), overdue, h.completedAt(), repo.lines(tenantId, h.id()));
    }

    /** Partner results: marks the covered tests resulted, saves typed values through the normal result entry. 404, 400 a test not on this send-out. */
    @Transactional
    public SendOut attachResults(UUID id, UUID staffId, String ip, LabSendOutDtos.ResultsRequest req) {
        UUID tenantId = tenantContext.current();
        LabSendOutRepository.Head head = repo.lockHead(tenantId, id).orElseThrow(() -> ApiException.notFound("Send-out not found."));
        List<Entry> entries = req.results() == null ? List.of() : req.results();
        Set<UUID> covered = new LinkedHashSet<>(req.orderItemIds() == null ? List.of() : req.orderItemIds());
        entries.forEach(e -> covered.add(e.orderItemId()));
        if (covered.isEmpty()) throw validation("Give the tests the results are for.");
        if (req.documentId() == null && entries.isEmpty()) throw validation("Give a result document or the result values.");
        Map<UUID, LabSendOutDtos.Line> lines = new HashMap<>();
        repo.lines(tenantId, id).forEach(l -> lines.put(l.orderItemId(), l));
        for (UUID item : covered) {
            if (!lines.containsKey(item)) throw validation("Order item " + item + " is not on this send-out.");
        }
        Map<UUID, List<Entry>> bySample = new LinkedHashMap<>();
        for (Entry e : entries) bySample.computeIfAbsent(lines.get(e.orderItemId()).sampleId(), k -> new ArrayList<>()).add(e);
        bySample.forEach((sample, list) -> results.save(staffId, ip, sample, new ResultsRequest(list)));
        Instant now = clock.now();
        for (UUID item : covered) repo.markResulted(tenantId, id, item, req.documentId(), now);
        boolean all = repo.unresulted(tenantId, id) == 0;
        repo.setStatus(tenantId, id, all ? "completed" : "partial", all ? now : null);
        audit(tenantId, staffId, ip, "lab.send_out.results", "lab_send_out", id,
                Map.of("lineCount", covered.size(), "withDocument", req.documentId() != null, "typedCount", entries.size()));
        return view(tenantId, repo.head(tenantId, id).orElseThrow(), now);
    }
}
