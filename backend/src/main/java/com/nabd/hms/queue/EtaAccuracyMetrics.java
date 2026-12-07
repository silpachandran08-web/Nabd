package com.nabd.hms.queue;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * ACC-019: nabd_eta_mae_seconds, nabd_eta_p80_coverage (rolling window of recent calls) and nabd_eta_visits_today, aggregated over
 * all tenants with NO tenant label (Decision L, 2026-12-07: a per-tenant series in the scrape is a tenant identifier in the metrics
 * plane, and Ops025 forbids it). MAE and coverage are weighted by each tenant's visits today. Per-clinic accuracy stays in
 * eta_accuracy_daily and GET /v1/reports/eta-accuracy. The drift alert (infra/observability/eta-accuracy.rules.yml) fires on
 * aggregate coverage below 70% once nabd_eta_visits_today >= 30.
 * shortcut: one transaction per tenant every refresh, fine for hundreds of tenants; move to a single cross-tenant aggregate function beyond that.
 */
@Component
public class EtaAccuracyMetrics {

    private static final Logger log = LoggerFactory.getLogger(EtaAccuracyMetrics.class);
    /** Fewer calls than this in the window say nothing about drift: coverage is reported as 1. */
    static final int MIN_WINDOW_CALLS = 5;

    record Row(UUID tenantId, EtaAccuracyRepository.Live live) {
    }

    private final JdbcTemplate jdbc;
    private final TenantScope tenantScope;
    private final EtaAccuracyRepository repo;
    private final ClinicClock clock;
    private final Duration window;
    private final MultiGauge mae;
    private final MultiGauge coverage;
    private final MultiGauge visits;

    EtaAccuracyMetrics(JdbcTemplate jdbc, TenantScope tenantScope, EtaAccuracyRepository repo, ClinicClock clock, MeterRegistry registry,
                       @Value("${app.eta-accuracy.window-minutes:180}") int windowMinutes) {
        this.jdbc = jdbc;
        this.tenantScope = tenantScope;
        this.repo = repo;
        this.clock = clock;
        this.window = Duration.ofMinutes(windowMinutes);
        this.mae = MultiGauge.builder("nabd.eta.mae.seconds").description("mean absolute ETA error today (seconds), across tenants, weighted by visits").register(registry);
        this.coverage = MultiGauge.builder("nabd.eta.p80.coverage").description("share of recent calls at or before the promised p80 time").register(registry);
        this.visits = MultiGauge.builder("nabd.eta.visits.today").description("visits called today that had an ETA (confidence gate)").register(registry);
    }

    // OPS-013: no @SchedulerLock on purpose: per-replica gauges, every scraped pod must refresh its own
    @Scheduled(fixedDelayString = "${app.eta-accuracy.metrics-interval-ms:300000}", initialDelayString = "${app.eta-accuracy.metrics-interval-ms:300000}")
    public void refresh() {
        try {
            publish(collect());
        } catch (RuntimeException e) {
            log.warn("eta accuracy metrics refresh failed; gauges keep their last values", e);
        }
    }

    List<Row> collect() {
        Instant from = clock.now().minus(window);
        List<Row> rows = new ArrayList<>();
        for (UUID tenantId : jdbc.queryForList("SELECT id FROM tenants", UUID.class)) {
            var live = tenantScope.run(tenantId, () -> repo.live(tenantId, clock.clinicDate(tenantId), from));
            if (live.visitsToday() > 0) {
                rows.add(new Row(tenantId, live));
            }
        }
        return rows;
    }

    void publish(List<Row> rows) {
        int total = rows.stream().mapToInt(r -> r.live().visitsToday()).sum();
        double maeW = total == 0 ? 0 : rows.stream().mapToDouble(r -> r.live().dayMaeSeconds() * r.live().visitsToday()).sum() / total;
        double covW = total == 0 ? 1 : rows.stream().mapToDouble(r -> windowCoverage(r.live()) * r.live().visitsToday()).sum() / total;
        mae.register(List.of(MultiGauge.Row.of(Tags.empty(), maeW)), true);
        coverage.register(List.of(MultiGauge.Row.of(Tags.empty(), covW)), true);
        visits.register(List.of(MultiGauge.Row.of(Tags.empty(), total)), true);
    }

    private static double windowCoverage(EtaAccuracyRepository.Live l) {
        return l.windowN() < MIN_WINDOW_CALLS ? 1.0 : l.windowP80();
    }
}
