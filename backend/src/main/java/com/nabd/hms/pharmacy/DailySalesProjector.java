package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

/**
 * PHL-025: pharmacy.stock.batch_changed.v1 -> pharmacy_item_daily_sales, the rollup the reorder suggestions read. PHL-030: the same
 * event also refreshes pharmacy_daily_rollups (sales, cost, returns, write-offs) for the owner reports. Each event
 * recomputes the item's clinic today and yesterday from the movement log (the payload has no time; a late event lands after
 * the day turned), so a replay or duplicate writes the same rows. Same dual shape as RxSignedWorklistConsumer.
 */
@Component
class DailySalesProjector implements OutboxEventHandler, EventConsumer {

    private final PurchaseRepository repo;
    private final PharmacyReportRepository reports;
    private final ClinicClock clock;
    private final TenantScope tenantScope;
    private final ObjectMapper json;

    DailySalesProjector(PurchaseRepository repo, PharmacyReportRepository reports, ClinicClock clock, TenantScope tenantScope, ObjectMapper json) {
        this.repo = repo;
        this.reports = reports;
        this.clock = clock;
        this.tenantScope = tenantScope;
        this.json = json;
    }

    @Override
    public String eventType() {
        return DomainEventType.PHARMACY_STOCK_BATCH_CHANGED.type();
    }

    @Override
    public void handle(OutboxEvent event) throws Exception {
        JsonNode d = json.readTree(event.payloadJson());
        tenantScope.run(event.tenantId(), () -> apply(event.tenantId(), d));
    }

    @Override
    public String group() {
        return "pharmacy-daily-sales";
    }

    @Override
    public Set<String> types() {
        return Set.of(eventType());
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.DB_LEDGER;
    }

    @Override
    public void handle(Event event) {
        apply(event.tenantId(), event.data());
    }

    // shortcut: no backfill, so velocity counts only days since deploy (low for the first 30 days); upgrade with a one-off 30-day recompute job if pharmacists need it sooner.
    @Transactional(propagation = Propagation.MANDATORY)
    void apply(UUID tenantId, JsonNode d) {
        UUID itemId = UUID.fromString(d.path("itemId").asString());
        LocalDate today = clock.clinicDate(tenantId);
        for (LocalDate day : new LocalDate[]{today.minusDays(1), today}) {
            repo.recomputeDailySales(tenantId, itemId, day, clock.dayStart(tenantId, day), clock.dayStart(tenantId, day.plusDays(1)));
            reports.recompute(tenantId, itemId, day, clock.dayStart(tenantId, day), clock.dayStart(tenantId, day.plusDays(1))); // PHL-030 owner reports
        }
    }
}
