package com.nabd.hms.platform.billing;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** PLG-LIVE: master.platform_checkouts and master.platform_payment_events (platform-owned, no tenant RLS: every query names the tenant). */
@Repository
class PlatformCheckoutRepository {

    record Checkout(UUID id, UUID tenantId, UUID planId, String status, String providerRef) {
    }

    record PlanInfo(String code, String currency, boolean active) {
    }

    private final JdbcTemplate jdbc;

    PlatformCheckoutRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<PlanInfo> plan(UUID planId) {
        return jdbc.query("SELECT code, currency, active FROM master.plans WHERE id = ?",
                (rs, i) -> new PlanInfo(rs.getString("code"), rs.getString("currency"), rs.getBoolean("active")), planId).stream().findFirst();
    }

    String tenantCurrency(UUID tenantId) {
        return jdbc.queryForObject("SELECT r.currency FROM tenants t JOIN regions r ON r.code = t.region_code WHERE t.id = ?", String.class, tenantId);
    }

    java.time.ZoneId tenantZone(UUID tenantId) {
        String z = jdbc.queryForObject("SELECT timezone FROM tenants WHERE id = ?", String.class, tenantId);
        return z == null || z.isBlank() ? java.time.ZoneId.of("UTC") : java.time.ZoneId.of(z);
    }

    /** false when this step-up confirmation already opened a checkout. */
    boolean insert(UUID id, UUID tenantId, UUID planId, String provider, UUID staffId, UUID stepUpId) {
        try {
            return jdbc.update("INSERT INTO master.platform_checkouts (id, tenant_id, plan_id, provider, provider_ref, requested_by, step_up_id) VALUES (?,?,?,?,?,?,?)",
                    id, tenantId, planId, provider, "pending:" + id, staffId, stepUpId) == 1;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    void bind(UUID id, String providerRef) {
        jdbc.update("UPDATE master.platform_checkouts SET provider_ref = ?, updated_at = now() WHERE id = ?", providerRef, id);
    }

    void fail(UUID id) {
        jdbc.update("UPDATE master.platform_checkouts SET status = 'failed', updated_at = now() WHERE id = ? AND status = 'created'", id);
    }

    Optional<Checkout> byRef(String providerRef) {
        return jdbc.query("SELECT id, tenant_id, plan_id, status, provider_ref FROM master.platform_checkouts WHERE provider_ref = ?", this::map, providerRef).stream().findFirst();
    }

    Optional<Checkout> mine(UUID tenantId, UUID id) {
        return jdbc.query("SELECT id, tenant_id, plan_id, status, provider_ref FROM master.platform_checkouts WHERE id = ? AND tenant_id = ?", this::map, id, tenantId).stream().findFirst();
    }

    private Checkout map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Checkout(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getObject("plan_id", UUID.class), rs.getString("status"), rs.getString("provider_ref"));
    }

    /** true the first time this event id is seen. */
    boolean firstDelivery(String eventId, String provider, UUID tenantId, String type) {
        return jdbc.update("INSERT INTO master.platform_payment_events (event_id, provider, tenant_id, event_type) VALUES (?,?,?,?) ON CONFLICT (event_id) DO NOTHING",
                eventId, provider, tenantId, type) == 1;
    }

    /** true when this call moved the checkout from created to activated (a repeat or a later renewal charge returns false). */
    boolean activate(UUID id) {
        return jdbc.update("UPDATE master.platform_checkouts SET status = 'activated', updated_at = now() WHERE id = ? AND status = 'created'", id) == 1;
    }
}
