package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantSettingsPort;
import com.nabd.hms.iam.api.ActorDirectory;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * ACC-051: the owner's switch for the Nabd aggregator listing (off by default). A change is audited and mirrored to the Edge by
 * organization.listing.changed.v1; the Edge delists at once and the public search never caches longer than a minute, so delisting
 * is effective well inside {@link #PROPAGATION}. Setting the state it already has changes nothing (idempotent: no event, no new time).
 */
@Service
class AggregatorListingService {

    /** The promised bound for listing and delisting to show in the public search. */
    static final Duration PROPAGATION = Duration.ofMinutes(5);

    @Schema(name = "AggregatorListingRequest")
    record Request(@NotNull Boolean listed) {
    }

    @Schema(name = "AggregatorListing")
    record Listing(boolean listed, Instant changedAt, Instant effectiveBy) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final TenantSettingsPort tenants;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;

    AggregatorListingService(JdbcTemplate jdbc, TenantContext tenantContext, TenantSettingsPort tenants, EventPublisher events, AuditService audit, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.tenants = tenants;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional(readOnly = true)
    Listing get() {
        return read(tenantContext.current());
    }

    @Transactional
    Listing put(UUID staffId, boolean listed) {
        UUID tid = tenantContext.current();
        ActorDirectory.Actor actor = actors.findActor(tid, staffId).filter(a -> "Owner".equals(a.role()))
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "NOT_OWNER", "Owner only", "Only the clinic owner decides whether the clinic is listed."));
        Listing before = read(tid);
        if (before.listed() == listed) {
            return before;
        }
        tenants.setAggregatorListed(tid, listed);
        audit.record(tid, "staff", staffId, actor.name(), actor.role(), null, "aggregator.listing.changed", "clinic", tid, Map.of("listed", before.listed()), Map.of("listed", listed));
        events.publish(tid, DomainEventType.LISTING_CHANGED, tid, Map.of("listed", listed));
        return read(tid);
    }

    private Listing read(UUID tid) {
        return jdbc.queryForObject("SELECT aggregator_listed, aggregator_listed_changed_at FROM tenants WHERE id = ?", (rs, i) -> {
            Instant at = rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant();
            return new Listing(rs.getBoolean(1), at, at == null ? null : at.plus(PROPAGATION));
        }, tid);
    }
}
