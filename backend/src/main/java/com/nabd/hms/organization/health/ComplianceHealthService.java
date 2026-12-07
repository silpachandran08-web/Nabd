package com.nabd.hms.organization.health;

import com.nabd.hms.common.TenantScope;
import com.nabd.hms.organization.api.ComplianceLightProvider;
import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import io.swagger.v3.oas.annotations.media.Schema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * ADM-033: the owner's traffic-light card. Nine providers (one per source module) run in parallel, each in its own tenant scope with a 500 ms budget; a provider
 * that throws or is late shows 'unknown' (grey) and the other lights still render. A card without an unknown light is cached for 5 minutes per clinic (a card
 * with one is not, so a recovered source shows at the next load). Only the cached summary is kept: no patient data.
 */
@Service
public class ComplianceHealthService {

    private static final Logger log = LoggerFactory.getLogger(ComplianceHealthService.class);
    static final List<String> ORDER = List.of("licences", "tax_registration", "dpa", "data_residency", "retention", "consent_coverage", "patient_requests", "message_templates", "breach_drill");
    static final Duration CACHE = Duration.ofMinutes(5);

    @Schema(name = "Adm033ComplianceHealth")
    public record Card(List<Light> lights) {
    }

    private record Cached(Instant until, Card card) {
    }

    private final List<ComplianceLightProvider> providers;
    private final TenantScope scope;
    private final Clock clock;
    private final long timeoutMs;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<UUID, Cached> cache = new ConcurrentHashMap<>();

    ComplianceHealthService(List<ComplianceLightProvider> providers, TenantScope scope, Clock clock, @Value("${app.compliance-health.timeout-ms:500}") long timeoutMs) {
        this.providers = providers.stream().sorted(Comparator.comparingInt(p -> ORDER.indexOf(p.code()))).toList();
        this.scope = scope;
        this.clock = clock;
        this.timeoutMs = timeoutMs;
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        pool.shutdownNow();
    }

    public Card card(UUID tenantId) {
        Cached hit = cache.get(tenantId);
        Instant now = clock.instant();
        if (hit != null && now.isBefore(hit.until())) {
            return hit.card();
        }
        List<CompletableFuture<Light>> running = providers.stream().map(p -> CompletableFuture.supplyAsync(() -> scope.run(tenantId, (java.util.function.Supplier<Light>) p::light), pool)).toList();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        List<Light> lights = new ArrayList<>();
        boolean unknown = false;
        for (int i = 0; i < providers.size(); i++) {
            ComplianceLightProvider p = providers.get(i);
            Light l;
            try {
                l = running.get(i).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                l = null;
            } catch (Exception e) { // a source down or late: its light is unknown, the rest render
                running.get(i).cancel(true);
                log.warn("compliance light {} of clinic {} unavailable ({})", p.code(), tenantId, e.getClass().getSimpleName()); // log-phi-ok: exception class name
                l = null;
            }
            if (l == null) {
                unknown = true;
                l = new Light(p.code(), "unknown", "Could not be checked right now. Try again in a moment.", p.fixUrl());
            }
            lights.add(l);
        }
        Card card = new Card(List.copyOf(lights));
        if (!unknown) {
            cache.put(tenantId, new Cached(now.plus(CACHE), card));
        }
        return card;
    }

    /** For tests and for a change the owner just made. */
    public void evict(UUID tenantId) {
        cache.remove(tenantId);
    }
}
