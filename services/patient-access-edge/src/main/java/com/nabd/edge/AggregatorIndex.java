package com.nabd.edge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ACC-049/051: the aggregator index (class F only: clinic name, doctor name, specialty, languages, next slot, wait band) kept in Postgres.
 * Delisting is applied on the event at once (rows of the clinic deleted, listing flagged off); search also filters opted_in at read time.
 * A booking marks the doctor dirty and the sweep rebuilds the next slot after a 30 s debounce, so it moves within 60 s.
 * shortcut: Postgres stands in for OpenSearch and the CDN is bounded by the 60 s Cache-Control, not purged; move to OpenSearch when search volume needs it.
 */
@Component
public class AggregatorIndex {

    private static final Logger log = LoggerFactory.getLogger(AggregatorIndex.class);
    private final CoreClient core;
    private final TenantTx tx;
    private final AvailabilityProjection availability;
    private final ObjectMapper json;
    private final long debounceMs;
    private final ConcurrentHashMap<String, Long> dirty = new ConcurrentHashMap<>();

    AggregatorIndex(CoreClient core, TenantTx tx, AvailabilityProjection availability, ObjectMapper json,
                    @Value("${edge.aggregator.debounce-seconds:30}") long debounceSeconds) {
        this.core = core;
        this.tx = tx;
        this.availability = availability;
        this.json = json;
        this.debounceMs = debounceSeconds * 1000;
    }

    /** organization.listing.changed.v1 and the periodic refresh: rebuild the clinic, or remove it at once when Core says it is not listed. */
    public void refresh(UUID tenantId) {
        CoreClient.AggProfile p = core.aggregatorProfile(tenantId);
        if (!p.listed()) {
            delist(tenantId);
            return;
        }
        ZoneId zone = zone(p.timeZone());
        var docs = p.doctors().stream().map(d -> Map.entry(d, nextSlot(tenantId, d.id(), zone))).toList();
        String profile = json.writeValueAsString(Map.of("clinicName", p.clinicName(), "timeZone", zone.getId(), "bookingSlug", p.bookingSlug() == null ? "" : p.bookingSlug()));
        tx.run(tenantId, (jdbc, st) -> {
            jdbc.update("""
                    insert into aggregator_listings (tenant_id, opted_in, published_at, profile, lat, lng, updated_at)
                    values (?, true, now(), ?::jsonb, ?, ?, now())
                    on conflict (tenant_id) do update set opted_in = true, profile = excluded.profile, lat = excluded.lat, lng = excluded.lng, updated_at = now()
                    """, tenantId, profile, p.lat(), p.lng());
            Set<UUID> keep = new HashSet<>();
            for (var e : docs) {
                var d = e.getKey();
                keep.add(d.id());
                jdbc.update("""
                        insert into aggregator_doctors (tenant_id, doctor_id, display_name, specialty, languages, next_slot, wait_band, updated_at)
                        values (?, ?, ?, ?, ?::text[], ?, ?, now())
                        on conflict (tenant_id, doctor_id) do update set display_name = excluded.display_name, specialty = excluded.specialty,
                          languages = excluded.languages, next_slot = excluded.next_slot, wait_band = excluded.wait_band, updated_at = now()
                        """, tenantId, d.id(), d.name(), d.specialty(), "{" + String.join(",", d.languages().stream().map(l -> "\"" + l.replace("\"", "") + "\"").toList()) + "}",
                        e.getValue() == null ? null : Timestamp.from(e.getValue()), band(d.waitMinutes()));
            }
            jdbc.query("select doctor_id from aggregator_doctors where tenant_id = ?", (rs, i) -> rs.getObject(1, UUID.class), tenantId).stream()
                    .filter(id -> !keep.contains(id)).forEach(id -> jdbc.update("delete from aggregator_doctors where tenant_id = ? and doctor_id = ?", tenantId, id));
            return null;
        });
    }

    /** Immediate: the clinic is out of every search from this statement on. */
    public void delist(UUID tenantId) {
        tx.run(tenantId, (jdbc, st) -> {
            jdbc.update("delete from aggregator_doctors where tenant_id = ?", tenantId);
            jdbc.update("update aggregator_listings set opted_in = false, updated_at = now() where tenant_id = ?", tenantId);
            return null;
        });
    }

    /** scheduling.appointment.* : the doctor's next slot is rebuilt once the debounce has passed. */
    public void markDirty(UUID tenantId, UUID doctorId) {
        dirty.putIfAbsent(tenantId + "|" + doctorId, System.currentTimeMillis() + debounceMs);
    }

    @Scheduled(fixedDelayString = "${edge.aggregator.sweep-ms:10000}")
    void sweep() {
        long now = System.currentTimeMillis();
        dirty.entrySet().removeIf(e -> {
            if (e.getValue() > now) {
                return false;
            }
            String[] k = e.getKey().split("\\|");
            try {
                refreshDoctor(UUID.fromString(k[0]), UUID.fromString(k[1]));
            } catch (RuntimeException ex) {
                log.warn("aggregator next-slot refresh failed");
            }
            return true;
        });
    }

    /** The wait band follows Core's ETA engine, refreshed on a timer (shortcut: no visit.eta.updated consumer). */
    @Scheduled(fixedDelayString = "${edge.aggregator.refresh-ms:60000}", initialDelay = 30_000)
    void refreshListed() {
        for (UUID t : listedTenants()) {
            try {
                refresh(t);
            } catch (RuntimeException e) {
                log.warn("aggregator refresh failed");
            }
        }
    }

    List<UUID> listedTenants() {
        return tx.search(jdbc -> jdbc.query("select tenant_id from aggregator_listings where opted_in", (rs, i) -> rs.getObject(1, UUID.class)));
    }

    private void refreshDoctor(UUID tenantId, UUID doctorId) {
        String tz = tx.run(tenantId, (jdbc, st) -> jdbc.query("select profile->>'timeZone' from aggregator_listings where tenant_id = ? and opted_in",
                (rs, i) -> rs.getString(1), tenantId).stream().findFirst().orElse(null));
        if (tz == null) {
            return;
        }
        Instant next = nextSlot(tenantId, doctorId, zone(tz));
        tx.run(tenantId, (jdbc, st) -> jdbc.update("update aggregator_doctors set next_slot = ?, updated_at = now() where tenant_id = ? and doctor_id = ?",
                next == null ? null : Timestamp.from(next), tenantId, doctorId));
    }

    /** The first bookable slot after now within 14 days, from the same projection the booking flow reads. */
    Instant nextSlot(UUID tenantId, UUID doctorId, ZoneId zone) {
        LocalDate today = LocalDate.now(zone);
        Instant now = Instant.now();
        for (LocalDate day : core.freeDays(tenantId, doctorId, today, today.plusDays(13))) {
            var first = AvailabilityProjection.slotStarts(availability.read(tenantId, doctorId, day)).stream().filter(s -> s.isAfter(now)).min(Instant::compareTo);
            if (first.isPresent()) {
                return first.get();
            }
        }
        return null;
    }

    /** 10-minute band ("20-30"), "60+" from an hour; null when Core has no estimate. */
    static String band(Integer minutes) {
        if (minutes == null || minutes < 0) {
            return null;
        }
        return minutes >= 60 ? "60+" : (minutes / 10 * 10) + "-" + (minutes / 10 * 10 + 10);
    }

    private static ZoneId zone(String tz) {
        try {
            return ZoneId.of(tz);
        } catch (RuntimeException e) {
            return ZoneId.of("UTC");
        }
    }
}
