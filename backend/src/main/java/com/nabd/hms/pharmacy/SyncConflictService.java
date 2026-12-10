package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.pharmacy.dto.OfflineBillDtos;
import com.nabd.hms.pharmacy.dto.SyncConflictDtos;
import com.nabd.hms.pharmacy.dto.SyncConflictDtos.Conflict;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-037: a synced offline bill that disagrees with the server is not fixed behind anyone's back. Detection runs in the bill's own
 * transaction (so a rolled-back bill leaves no conflict) and only writes sync_conflicts rows, an audit row and an event: the paid invoice
 * is never touched. A pharmacist then resolves each conflict with a resolution and a note.
 */
@Service
@Transactional
public class SyncConflictService {

    /** shortcut: the 24-hour attestation window of an Rx-only sale without a link is fixed, make it a clinic setting if a clinic's policy differs */
    static final Duration ATTEST_WITHIN = Duration.ofHours(24);
    static final int MAX_PAGE = 100;

    private final SyncConflictRepository repo;
    private final TenantContext tenant;
    private final ClinicClock clock;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;

    SyncConflictService(SyncConflictRepository repo, TenantContext tenant, ClinicClock clock, AuditService audit, EventPublisher events, ActorDirectory actors) {
        this.repo = repo;
        this.tenant = tenant;
        this.clock = clock;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
    }

    static String suggestedAction(String type) {
        return switch (type) {
            case "oversold" -> "count_shelf";
            case "price_changed" -> "review_price_list";
            case "expired_batch" -> "quarantine_batch";
            case "rx_unlinked" -> "attest_prescription";
            default -> "review_prescription";
        };
    }

    /** Compares the synced bill with what the server did and raises one conflict per type found; returns the new conflict ids. */
    @Transactional(propagation = Propagation.MANDATORY)
    List<UUID> detect(UUID staffId, String ip, UUID invoiceId, OfflineBillDtos.Bill bill, List<OfflineGateRelax.Finding> gate) {
        UUID t = tenant.current();
        Instant now = clock.now();
        List<SyncConflictRepository.InvoiceLine> invoice = repo.invoiceLines(t, invoiceId);
        List<UUID> raised = new ArrayList<>();

        Map<String, Integer> shorts = repo.shortfalls(t, invoiceId);
        if (!shorts.isEmpty()) {
            List<Map<String, Object>> lines = new ArrayList<>();
            int total = 0;
            for (var e : shorts.entrySet()) {
                int billed = invoice.stream().filter(l -> l.chargeCode().equals(e.getKey())).mapToInt(SyncConflictRepository.InvoiceLine::quantity).sum();
                lines.add(Map.of("chargeCode", e.getKey(), "billedQty", billed, "shortQty", e.getValue()));
                total += e.getValue();
            }
            raise(t, staffId, ip, invoiceId, bill, "oversold", "medium", Map.of("totalShort", total, "lines", lines), null, raised);
        }

        List<Map<String, Object>> priced = new ArrayList<>();
        for (OfflineBillDtos.Line l : bill.lines()) {
            if (l.unitPrice() == null) continue;
            invoice.stream().filter(i -> i.chargeCode().equals(l.chargeCode())).findFirst().ifPresent(i -> {
                if (i.unitPrice().compareTo(l.unitPrice()) != 0) {
                    BigDecimal diff = i.unitPrice().subtract(l.unitPrice());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("chargeCode", l.chargeCode());
                    m.put("deviceUnitPrice", l.unitPrice());
                    m.put("serverUnitPrice", i.unitPrice());
                    m.put("difference", diff);
                    priced.add(m);
                }
            });
        }
        if (!priced.isEmpty()) raise(t, staffId, ip, invoiceId, bill, "price_changed", "low", Map.of("lines", priced), null, raised);

        List<Map<String, Object>> expired = new ArrayList<>();
        var saleDay = clock.clinicDate(t, bill.createdAt());
        for (OfflineBillDtos.Line l : bill.lines()) {
            if (l.batchId() == null) continue;
            repo.expiredBatch(t, l.batchId(), l.chargeCode(), saleDay).ifPresent(b -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chargeCode", l.chargeCode());
                m.put("batchNo", b.batchNo());
                m.put("expiryDate", b.expiryDate().toString());
                expired.add(m);
            });
        }
        if (!expired.isEmpty()) raise(t, staffId, ip, invoiceId, bill, "expired_batch", "high", Map.of("lines", expired), null, raised);

        for (String type : List.of("rx_unlinked", "rx_already_dispensed", OfflineGateRelax.UNVERIFIED_LICENCE)) {
            List<Map<String, Object>> lines = gate.stream().filter(f -> f.type().equals(type)).map(f -> Map.<String, Object>of("chargeCode", f.chargeCode(), "gate", f.reason())).distinct().toList();
            if (!lines.isEmpty()) raise(t, staffId, ip, invoiceId, bill, type, "high", Map.of("lines", lines), "rx_unlinked".equals(type) ? now.plus(ATTEST_WITHIN) : null, raised);
        }
        return raised;
    }

    private void raise(UUID t, UUID staffId, String ip, UUID invoiceId, OfflineBillDtos.Bill bill, String type, String severity, Map<String, Object> details,
                       Instant dueAt, List<UUID> raised) {
        UUID id = repo.insert(t, invoiceId, bill.clientId(), type, severity, details, dueAt).orElse(null);
        if (id == null) return;
        raised.add(id);
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound("The seller was not found."));
        audit.record(t, "staff", staffId, a.name(), a.role(), ip, "pharmacy.sync_conflict_raised", "sync_conflict", id, null,
                Map.of("type", type, "severity", severity, "invoiceId", invoiceId));
        events.publish(t, DomainEventType.PHARMACY_SYNC_CONFLICT_RAISED, id, Map.of("conflictId", id, "type", type, "severity", severity));
    }

    @Transactional(readOnly = true)
    public SyncConflictDtos.Page list(String status, String cursor, int limit) {
        if (status != null && !List.of("open", "resolved", "all").contains(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "status must be open, resolved or all.");
        }
        Long before = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                before = Long.parseLong(cursor);
            } catch (NumberFormatException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "The cursor is not valid.");
            }
        }
        int n = Math.max(1, Math.min(limit, MAX_PAGE));
        UUID t = tenant.current();
        List<SyncConflictRepository.Row> rows = repo.page(t, status == null ? "open" : "all".equals(status) ? null : status, before, n + 1, clock.now());
        boolean more = rows.size() > n;
        List<SyncConflictRepository.Row> shown = more ? rows.subList(0, n) : rows;
        return new SyncConflictDtos.Page(shown.stream().map(SyncConflictRepository.Row::conflict).toList(),
                more ? Long.toString(shown.get(shown.size() - 1).seq()) : null, repo.openCount(t));
    }

    /** Idempotent: resolving a resolved conflict with the same resolution returns it unchanged; a different resolution is 409 already-resolved. */
    @Transactional
    public Conflict resolve(UUID staffId, String ip, UUID id, SyncConflictDtos.ResolveRequest req) {
        UUID t = tenant.current();
        Conflict c = repo.lock(t, id, clock.now()).orElseThrow(() -> ApiException.notFound("The requested conflict was not found."));
        if ("resolved".equals(c.status())) {
            if (req.resolution().equals(c.resolution())) return c;
            throw new ApiException(HttpStatus.CONFLICT, "already-resolved", "Already resolved", "This conflict was already resolved.");
        }
        Instant at = clock.now();
        repo.resolve(t, id, staffId, at, req.resolution(), req.note().trim());
        ActorDirectory.Actor a = actors.findActor(t, staffId).orElseThrow(() -> ApiException.notFound("The resolver was not found."));
        audit.record(t, "staff", staffId, a.name(), a.role(), ip, "pharmacy.sync_conflict_resolved", "sync_conflict", id, null,
                Map.of("type", c.type(), "resolution", req.resolution(), "invoiceId", c.invoiceId())); // the note is free text: it stays in sync_conflicts, not in the audit row
        return repo.lock(t, id, at).orElseThrow();
    }
}
