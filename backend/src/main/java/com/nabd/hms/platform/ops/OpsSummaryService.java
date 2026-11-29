package com.nabd.hms.platform.ops;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * PLT-063: this cell's regional aggregate for the Control Plane's fleet view. Counts and a status word only: no tenant, staff or
 * patient identifier, and no per-clinic breakdown, so there is nothing patient-level to leak.
 */
@Service
@Transactional(readOnly = true)
public class OpsSummaryService {

    @io.swagger.v3.oas.annotations.media.Schema(name = "OpsAuditChain")
    public record AuditChain(long verifyRuns, long verifyFailures) {
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "OpsQueueLag")
    public record QueueLag(long pending, long dead, long oldestPendingSeconds) {
    }

    /** tenants: clinics not offboarded. facilities: clinics that are live (a tenant is one clinic site in Core). */
    @io.swagger.v3.oas.annotations.media.Schema(name = "OpsSummary")
    public record Summary(long tenants, long facilities, String sloStatus, AuditChain auditChain, QueueLag queueLag) {
    }

    private final OpsSummaryRepository repo;
    private final MeterRegistry meters;

    OpsSummaryService(OpsSummaryRepository repo, MeterRegistry meters) {
        this.repo = repo;
        this.meters = meters;
    }

    public Summary summary() {
        var clinics = repo.clinics();
        var queue = repo.queue();
        var audit = new AuditChain(count("audit.chain.verify.runs"), count("audit.chain.verify.failures"));
        // shortcut: DEGRADED means a failed audit-chain verify or a dead-lettered event; real SLO burn rates come with the SLO tooling
        String slo = audit.verifyFailures() == 0 && queue.dead() == 0 ? "OK" : "DEGRADED";
        return new Summary(clinics.tenants(), clinics.live(), slo, audit, new QueueLag(queue.pending(), queue.dead(), queue.oldestPendingSeconds()));
    }

    private long count(String name) {
        Counter c = meters.find(name).counter();
        return c == null ? 0 : (long) c.count();
    }
}
