package com.nabd.hms.common;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * OPS-067: nightly verify of every tenant's audit chain (audit_chain_verify_failures_total, paged by
 * infra/observability/audit-chain.rules.yml) and the monthly signed checkpoint of each chain head (audit_chain_seals).
 * Tenant ids are never metric labels or log values beyond the id itself; a broken chain logs the tenant id and row id only.
 */
@Component
public class AuditChainSealer {

    private static final Logger log = LoggerFactory.getLogger(AuditChainSealer.class);

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final Counter failures;
    private final Counter runs;
    private final Counter truncations;
    private final Counter platformFailures;
    private final EventPublisher events;
    private final String sealKey;
    private final java.time.Clock clock;
    /** Audit seals are operator-plane, not clinic-dated: months are UTC by design. */
    private static final java.time.ZoneId AUDIT_ZONE = java.time.ZoneId.of("UTC");

    AuditChainSealer(JdbcTemplate jdbc, TenantScope tenantScope, MeterRegistry meters,
                     @Value("${app.audit.seal-key:}") String sealKey, java.time.Clock clock, EventPublisher events) {
        this.clock = clock;
        this.events = events;
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.failures = Counter.builder("audit.chain.verify.failures").description("tenants whose chain failed verification").register(meters);
        this.truncations = Counter.builder("audit.chain.truncations").description("chains whose tip is behind a signed checkpoint or seal (deleted trailing rows)").register(meters);
        this.platformFailures = Counter.builder("audit.chain.platform.verify.failures").description("nightly verify runs where the platform chain failed").register(meters);
        this.runs = Counter.builder("audit.chain.verify.runs").description("completed nightly verify runs").register(meters);
        this.sealKey = sealKey;
    }

    @Scheduled(cron = "${app.audit.verify-cron:0 30 1 * * *}", zone = "${app.audit.verify-zone:Asia/Kolkata}")
    @SchedulerLock(name = "audit-chain-verify", lockAtMostFor = "PT2H")
    public void scheduledVerify() {
        verifyAll();
    }

    @Scheduled(cron = "${app.audit.seal-cron:0 0 3 1 * *}", zone = "${app.audit.verify-zone:Asia/Kolkata}")
    @SchedulerLock(name = "audit-chain-seal", lockAtMostFor = "PT2H")
    public void scheduledSeal() {
        sealMonth(LocalDate.now(clock.withZone(AUDIT_ZONE)).withDayOfMonth(1).minusMonths(1));
    }

    private static final UUID PLATFORM_SCOPE = new UUID(0L, 0L); // the platform chain's key in audit_chain_heads/checkpoints (V1380)

    /** What one chain check found. {@code firstBadId} is a mismatching row; {@code truncated} means the tip is older than a signed record. */
    public record ChainCheck(Long firstBadId, boolean truncated, boolean incremental, Long tipId, Long checkpointId) {
        public boolean intact() {
            return firstBadId == null && !truncated;
        }
    }

    /**
     * PLT-038: per tenant, then the platform chain, walks only the rows after the newest signed checkpoint (a full walk when
     * there is none), and compares the chain tip with the newest checkpoint and monthly seal so deleted TRAILING rows are caught
     * (the walk alone cannot see rows that are no longer there). Records a new checkpoint when the head moved. A failure is never
     * checkpointed, so it re-fires every night until fixed.
     * @return number of chains (tenants plus the platform chain) that are broken.
     */
    public int verifyAll() {
        int broken = 0;
        for (UUID tenantId : tenants()) {
            ChainCheck c = tenantScope.run(tenantId, () -> verifyChain(tenantId, true));
            if (!c.intact()) {
                broken++;
                failures.increment();
                if (c.truncated()) truncations.increment();
                log.error("SECURITY audit chain broken: tenant {} first bad row {} truncated {}", tenantId, c.firstBadId(), c.truncated());
                events.publish(tenantId, DomainEventType.AUDIT_CHAIN_VERIFY_FAILED, tenantId,
                        java.util.Map.of("firstBadId", c.firstBadId() == null ? 0L : c.firstBadId(), "incremental", c.incremental()));
            }
        }
        ChainCheck p = tenantScope.run(PLATFORM_SCOPE, () -> verifyChain(null, true));
        if (!p.intact()) {
            broken++;
            failures.increment();
            platformFailures.increment();
            if (p.truncated()) truncations.increment();
            log.error("SECURITY platform audit chain broken: first bad row {} truncated {}", p.firstBadId(), p.truncated());
        }
        runs.increment();
        return broken;
    }

    /** Read-only check of the platform chain for GET /v1/platform/audit-chain/status. */
    public ChainCheck platformStatus() {
        return tenantScope.run(PLATFORM_SCOPE, () -> verifyChain(null, false));
    }

    /** Runs inside a tenantScope for {@code chain} (PLATFORM_SCOPE when null = the platform chain). */
    private ChainCheck verifyChain(UUID chain, boolean persist) {
        UUID scope = chain == null ? PLATFORM_SCOPE : chain;
        List<Object[]> cp = jdbc.query("SELECT last_id, last_hash, signature FROM audit_chain_checkpoints WHERE tenant_id = ? "
                + "ORDER BY last_id DESC LIMIT 1", (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3)}, scope);
        boolean incremental = !cp.isEmpty();
        Long cpId = incremental ? (Long) cp.get(0)[0] : null;
        Long at;
        if (incremental && !sealKey.isBlank() && !sign(scope, cpId, (String) cp.get(0)[1]).equals(cp.get(0)[2])) {
            at = cpId; // the stored checkpoint itself was altered
        } else if (chain == null) {
            at = jdbc.queryForObject("SELECT verify_platform_audit_chain(?, ?)", Long.class, cpId, incremental ? cp.get(0)[1] : null);
        } else if (incremental) {
            at = jdbc.queryForObject("SELECT verify_audit_chain_from(?, ?, ?)", Long.class, chain, cpId, cp.get(0)[1]);
        } else {
            at = jdbc.queryForObject("SELECT verify_audit_chain(?)", Long.class, chain);
        }
        // Tip read after the walk: concurrent appends only move it forward, never behind a signed record.
        List<Object[]> tip = chain == null
                ? jdbc.query("SELECT last_id, last_hash FROM platform_audit_chain_tip()", (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)})
                : jdbc.query("SELECT id, row_hash FROM audit_log WHERE tenant_id = ? ORDER BY id DESC LIMIT 1",
                        (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)}, chain);
        Long tipId = tip.isEmpty() ? null : (Long) tip.get(0)[0];
        String tipHash = tip.isEmpty() ? null : (String) tip.get(0)[1];
        boolean truncated = at == null && incremental && tipBehind(tipId, tipHash, cpId, (String) cp.get(0)[1]);
        if (at == null && !truncated && chain != null) {
            List<Object[]> seal = jdbc.query("SELECT last_id, last_hash FROM audit_chain_seals WHERE tenant_id = ? ORDER BY month DESC LIMIT 1",
                    (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)}, chain);
            truncated = !seal.isEmpty() && tipBehind(tipId, tipHash, (Long) seal.get(0)[0], (String) seal.get(0)[1]);
        }
        ChainCheck result = new ChainCheck(at, truncated, incremental, tipId, cpId);
        if (persist && result.intact() && !sealKey.isBlank() && tipId != null && (!incremental || tipId > cpId)) {
            jdbc.update("INSERT INTO audit_chain_checkpoints (tenant_id, last_id, last_hash, signature) VALUES (?,?,?,?) "
                    + "ON CONFLICT DO NOTHING", scope, tipId, tipHash, sign(scope, tipId, tipHash));
        }
        return result;
    }

    /** True when the chain tip is older than, or a different row than, a signed (id, hash): rows after it were deleted. */
    private static boolean tipBehind(Long tipId, String tipHash, long signedId, String signedHash) {
        return tipId == null || tipId < signedId || (tipId == signedId && !tipHash.equals(signedHash));
    }

    String sign(UUID tenantId, long lastId, String lastHash) {
        return sign(tenantId, LocalDate.EPOCH, lastId, lastHash); // epoch month: a checkpoint signature never validates as a seal
    }

    /** Signs the last chained row up to the end of {@code month} (UTC) per tenant; idempotent. @return seals written. */
    public int sealMonth(LocalDate month) {
        if (sealKey.isBlank()) {
            throw new IllegalStateException("app.audit.seal-key is not configured: cannot sign audit chain seals");
        }
        LocalDate first = month.withDayOfMonth(1);
        int written = 0;
        for (UUID tenantId : tenants()) {
            written += tenantScope.run(tenantId, () -> {
                List<Object[]> head = jdbc.query("""
                        SELECT id, row_hash FROM audit_log WHERE tenant_id = ?
                          AND created_at < ?
                        ORDER BY id DESC LIMIT 1""", (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)}, tenantId,
                        java.sql.Timestamp.from(first.plusMonths(1).atStartOfDay(AUDIT_ZONE).toInstant()));
                if (head.isEmpty()) {
                    return 0;
                }
                long lastId = (Long) head.get(0)[0];
                String lastHash = (String) head.get(0)[1];
                return jdbc.update("""
                        INSERT INTO audit_chain_seals (tenant_id, month, last_id, last_hash, signature) VALUES (?,?,?,?,?)
                        ON CONFLICT (tenant_id, month) DO NOTHING""", tenantId, first, lastId, lastHash, sign(tenantId, first, lastId, lastHash));
            });
        }
        return written;
    }

    String sign(UUID tenantId, LocalDate month, long lastId, String lastHash) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sealKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((tenantId + "|" + month + "|" + lastId + "|" + lastHash).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<UUID> tenants() {
        return jdbc.queryForList("SELECT id FROM tenants", UUID.class);
    }
}
