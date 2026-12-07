package com.nabd.hms.billing;

import com.nabd.hms.billing.dto.Fin022Settlements;
import com.nabd.hms.billing.gateway.GatewayAccountService;
import com.nabd.hms.billing.gateway.PaymentGateway;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.shared.persistence.PrimaryOnly;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FIN-022: the daily settlement report. {@link #sync} fetches a settlement day from the clinic's gateway (outside any DB transaction),
 * stores each payout once and matches every line to a Nabd payment by gateway reference: matched, mismatch (same reference, different amount)
 * or unknown (a credit Nabd has no record of). A captured payment that no settlement names after {@value #GRACE_DAYS} days shows up as
 * unsettled. Nothing here changes an invoice or a payment: exceptions are listed for a person to act on.
 * Not transactional at class level: reads open their own read-only transaction, the writes run in {@link TenantScope}.
 */
@PrimaryOnly // money figures are never read from the replica
@Service
public class SettlementService {

    public static final int GRACE_DAYS = 3;
    private static final int PAGE_DEFAULT_DAYS = 31;

    private final SettlementRepository repo;
    private final GatewayAccountService gateways;
    private final TenantScope scope;
    private final ClinicClock clock;
    private final AuditService audit;

    SettlementService(SettlementRepository repo, GatewayAccountService gateways, TenantScope scope, ClinicClock clock, AuditService audit) {
        this.repo = repo;
        this.gateways = gateways;
        this.scope = scope;
        this.clock = clock;
        this.audit = audit;
    }

    /** Fetches {@code day}'s payouts (no DB transaction open) and stores and matches them. Safe to repeat: a stored settlement id is not stored twice. Returns the payouts seen. */
    public int sync(UUID tenantId, LocalDate day) {
        List<PaymentGateway.SettlementReport> reports = gateways.settlementReports(tenantId, day);
        for (PaymentGateway.SettlementReport r : reports) {
            scope.run(tenantId, () -> persist(tenantId, r));
        }
        return reports.size();
    }

    @Transactional // joins the TenantScope transaction the caller opened
    void persist(UUID tenantId, PaymentGateway.SettlementReport r) {
        var created = repo.insertSettlement(tenantId, r);
        UUID id = created.orElseGet(() -> repo.settlementId(tenantId, r.provider(), r.settlementId()));
        r.lines().forEach(l -> repo.insertLine(tenantId, id, l));
        int matched = 0, open = 0;
        for (SettlementRepository.OpenLine l : repo.openLines(tenantId, id)) {
            var found = "refund".equals(l.kind()) ? repo.findRefund(tenantId, r.provider(), l.gatewayRef())
                    : "payment".equals(l.kind()) ? repo.findPayment(tenantId, r.provider(), l.gatewayRef()) : java.util.Optional.<SettlementRepository.Found>empty();
            String status = found.isEmpty() ? "unknown" : found.get().amountMinor() == l.amountMinor() && r.currency().trim().equalsIgnoreCase(String.valueOf(found.get().currency()).trim()) ? "matched" : "mismatch";
            repo.setMatch(tenantId, l.id(), status, found.map(SettlementRepository.Found::paymentId).orElse(null), found.map(SettlementRepository.Found::amountMinor).orElse(null));
            if ("matched".equals(status)) matched++;
            else open++;
        }
        if (created.isPresent()) {
            audit.record(tenantId, "system", null, "System", "System", null, "billing.settlement_reconciled", "gateway_settlement", id, null,
                    Map.of("provider", r.provider(), "lines", r.lines().size(), "matched", matched, "exceptions", open));
        }
    }

    @Transactional(readOnly = true)
    public Fin022Settlements.Page list(UUID tenantId, LocalDate from, LocalDate to, String status, String cursor, int limit) {
        LocalDate end = to != null ? to : clock.clinicDate(tenantId);
        LocalDate begin = from != null ? from : end.minusDays(PAGE_DEFAULT_DAYS);
        if (begin.isAfter(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-range", "Invalid range", "from must be on or before to.");
        }
        LocalDate beforeDay = null;
        UUID beforeId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] p = cursor.split("_", 2);
                beforeDay = LocalDate.parse(p[0]);
                beforeId = UUID.fromString(p[1]);
            } catch (RuntimeException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-cursor", "Invalid cursor", "The cursor isn't one this endpoint returned.");
            }
        }
        limit = Math.max(1, Math.min(limit, 100));
        List<Fin022Settlements.Item> rows = repo.list(tenantId, begin, end, status, beforeDay, beforeId, limit + 1);
        List<Fin022Settlements.Item> page = rows.size() > limit ? rows.subList(0, limit) : rows;
        String next = rows.size() > limit ? page.get(limit - 1).date() + "_" + page.get(limit - 1).settlementId() : null;
        return new Fin022Settlements.Page(List.copyOf(page), next);
    }

    @Transactional(readOnly = true)
    public Fin022Settlements.Lines lines(UUID tenantId, UUID settlementId, String status) {
        if (!repo.exists(tenantId, settlementId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found.");
        }
        return new Fin022Settlements.Lines(repo.lines(tenantId, settlementId, status));
    }

    /** Gateway payments the desk recorded at least {@value #GRACE_DAYS} clinic days ago that no settlement lists. */
    @Transactional(readOnly = true)
    public Fin022Settlements.UnsettledList unsettled(UUID tenantId, int limit) {
        LocalDate today = clock.clinicDate(tenantId);
        var cutoff = cutoff(tenantId, today);
        return new Fin022Settlements.UnsettledList(today, GRACE_DAYS, repo.unsettledCount(tenantId, cutoff), repo.unsettled(tenantId, cutoff, Math.max(1, Math.min(limit, 200))));
    }

    /** Day close section for {@code day}; the caller holds the tenant transaction. */
    @Transactional(readOnly = true)
    Fin022Settlements.DayCloseGateway dayClose(UUID tenantId, LocalDate day) {
        return repo.dayClose(tenantId, clock.dayStart(tenantId, day), clock.dayStart(tenantId, day.plusDays(1)), day, cutoff(tenantId, day));
    }

    /** A payment is "after 3 days" when its clinic date is at least GRACE_DAYS before {@code asOf}. */
    private java.time.Instant cutoff(UUID tenantId, LocalDate asOf) {
        return clock.dayStart(tenantId, asOf.minusDays(GRACE_DAYS - 1));
    }
}
