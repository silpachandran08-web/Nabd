package com.nabd.hms.common;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * OPS-067.2: the optional asynchronous audit sealer (V4982). Only runs when app.audit.async-sealer.enabled=true; the database side
 * is switched on separately with nabd.audit_async = 'on' (see docs/runbooks/audit-chain-seals.md), and the two must be turned on in
 * that order (sealer first), or parked rows wait. Moves parked rows into the chain in arrival order, a batch per second; the gauges
 * audit_pending_rows and audit_pending_oldest_seconds feed the NabdAuditSealerBacklog alert (5 s p99 target, alert at 60 s).
 */
@Component
@ConditionalOnProperty("app.audit.async-sealer.enabled")
public class AuditAsyncSealer {

    private static final Logger log = LoggerFactory.getLogger(AuditAsyncSealer.class);
    static final int BATCH = 500; // each batch runs inside the nabd_app role's 5 s statement_timeout

    private final JdbcTemplate jdbc;
    private final Counter sealed;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong oldestSeconds = new AtomicLong();

    AuditAsyncSealer(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        // The sealer functions are SECURITY DEFINER and only work if their owner bypasses RLS (V210 adoption is a silent no-op on hosts
        // without nabd_definer): otherwise parked rows fail the audit_log tenant check and audit_pending_status() reports 0, so no alert fires.
        Integer unsafe = jdbc.queryForObject("SELECT count(*) FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner "
                + "WHERE p.proname IN ('audit_seal_pending', 'audit_pending_status') AND NOT (r.rolbypassrls OR r.rolsuper)", Integer.class);
        if (unsafe != null && unsafe > 0) {
            throw new IllegalStateException("app.audit.async-sealer.enabled needs audit_seal_pending/audit_pending_status owned by a BYPASSRLS role (nabd_definer); refusing to start");
        }
        this.sealed = Counter.builder("audit.pending.sealed").description("audit rows chained by the async sealer").register(meters);
        Gauge.builder("audit.pending.rows", pending, AtomicLong::get).description("audit rows waiting to be chained").strongReference(true).register(meters);
        Gauge.builder("audit.pending.oldest.seconds", oldestSeconds, AtomicLong::get).baseUnit("seconds")
                .description("age of the oldest audit row waiting to be chained").strongReference(true).register(meters);
    }

    @Scheduled(fixedDelayString = "${app.audit.async-sealer.poll-interval-ms:1000}")
    @SchedulerLock(name = "audit-async-sealer", lockAtMostFor = "PT2M")
    public void poll() {
        try {
            sealPending();
        } catch (RuntimeException e) {
            log.warn("audit async sealer failed: {} sqlState={}", e.getClass().getSimpleName(), sqlState(e)); // never e.getMessage(): the server DETAIL carries the row (PHI) // rows stay parked and the next poll retries; the gauges page via the alert // log-phi-ok: exception class name
        }
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException se) return se.getSQLState();
        }
        return "n/a";
    }

    /** Seals until nothing is parked (or a batch comes back short), then refreshes the gauges. @return rows sealed. */
    public int sealPending() {
        int total = 0, n;
        do {
            n = jdbc.queryForObject("SELECT audit_seal_pending(?)", Integer.class, BATCH);
            total += n;
        } while (n == BATCH);
        sealed.increment(total);
        jdbc.query("SELECT pending, oldest_seconds FROM audit_pending_status()", rs -> {
            pending.set(rs.getLong(1));
            oldestSeconds.set(Math.round(rs.getDouble(2)));
        });
        return total;
    }
}
