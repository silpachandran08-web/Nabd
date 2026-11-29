package com.nabd.hms.pharmacy;

import com.nabd.hms.common.Cursor;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.pharmacy.dto.OpenBalanceDtos;
import com.nabd.hms.pharmacy.dto.WorklistDtos;
import com.nabd.hms.shared.notify.NotificationOutcome;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** PHL-015: the balances a patient still has to collect, and the "ready for pickup" message for them. */
@Service
public class OpenBalanceService {

    private static final String SUBJECT = "rx_balance";

    private final PharmacyWorklistRepository repo;
    private final PharmacyWorklistService worklist;
    private final NotificationPort notifications;
    private final EventPublisher events;
    private final TenantContext tenant;
    private final com.nabd.hms.common.ClinicClock clock;

    OpenBalanceService(PharmacyWorklistRepository repo, PharmacyWorklistService worklist, NotificationPort notifications, EventPublisher events,
                       TenantContext tenant, com.nabd.hms.common.ClinicClock clock) {
        this.repo = repo;
        this.worklist = worklist;
        this.notifications = notifications;
        this.events = events;
        this.tenant = tenant;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public OpenBalanceDtos.Page list(UUID itemId, String cursor, int limit) {
        UUID t = tenant.current();
        List<PharmacyWorklistRepository.BalanceRow> rows = repo.balances(t, itemId, cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor), limit + 1);
        String next = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            PharmacyWorklistRepository.BalanceRow last = rows.get(limit - 1);
            next = new Cursor(last.signedAt(), last.id()).encode();
        }
        List<PharmacyWorklistRepository.EntryRow> entries = new ArrayList<>();
        for (PharmacyWorklistRepository.BalanceRow r : rows) repo.find(t, r.id()).ifPresent(entries::add);
        Map<UUID, WorklistDtos.Entry> byId = worklist.view(t, entries).stream().collect(Collectors.toMap(WorklistDtos.Entry::id, Function.identity()));
        List<OpenBalanceDtos.Item> items = rows.stream().filter(r -> byId.containsKey(r.id())).map(r -> new OpenBalanceDtos.Item(byId.get(r.id()),
                r.lastFillAt(), nextFrom(r), r.notifiedAt())).toList();
        return new OpenBalanceDtos.Page(items, next);
    }

    /**
     * One "ready for pickup" per entry per fill: asked again before another fill it is skipped. The text is the utility template
     * rx_balance_ready (no drug names); a patient who opted out is skipped by the notification port.
     */
    @Transactional
    public OpenBalanceDtos.NotifyResult notify(List<UUID> entryIds) {
        UUID t = tenant.current();
        int accepted = 0, skipped = 0;
        for (UUID id : entryIds.stream().distinct().toList()) {
            PharmacyWorklistRepository.BalanceRow b = repo.lockBalance(t, id).orElse(null);
            boolean told = b != null && b.notifiedAt() != null && (b.lastFillAt() == null || !b.notifiedAt().isBefore(b.lastFillAt()));
            if (b == null || told || !notifications.sendable(NotificationPurpose.RX_BALANCE_READY, null)) {
                skipped++;
                continue;
            }
            NotificationOutcome out = notifications.request(new NotificationRequest(NotificationPurpose.RX_BALANCE_READY, SUBJECT, id, b.patientId(), null, null,
                    List.of(repo.patientFirstName(t, b.patientId())), null, null, null, "rx-balance:" + id + ":" + b.lastFillAt()));
            if (out.duplicate() || !"requested".equalsIgnoreCase(out.status())) { // BLOCKED: no consent / opted out
                skipped++;
                continue;
            }
            repo.markNotified(t, id, clock.now());
            events.publish(t, DomainEventType.PHARMACY_RX_READY_FOR_PICKUP, id, Map.of("tenantId", t, "worklistEntryId", id, "patientRef", b.patientId()));
            accepted++;
        }
        return new OpenBalanceDtos.NotifyResult(accepted, skipped);
    }

    private static Instant nextFrom(PharmacyWorklistRepository.BalanceRow r) {
        return r.lastFillAt() == null || r.intervalDays() == null ? null : r.lastFillAt().plus(Duration.ofDays(r.intervalDays()));
    }
}
