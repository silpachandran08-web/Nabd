package com.nabd.hms.packages;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** COM-045: package_orders and the sell-on-WhatsApp flag. Every method runs inside the tenant transaction (RLS). */
@Repository
class PackageOrderRepository {

    record Order(UUID id, UUID patientId, UUID packageId, long amountMinor, String currency, UUID paymentIntentId, String status,
                 UUID packageInstanceId, Instant invoiceLinkSentAt, Instant expiresAt) {
    }

    record Sellable(UUID id, String name, java.math.BigDecimal price) {
    }

    private static final String COLS = "id, patient_id, package_id, amount_minor, currency, payment_intent_id, status, package_instance_id, invoice_link_sent_at, expires_at";

    private final JdbcTemplate jdbc;

    PackageOrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Order map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Order(rs.getObject("id", UUID.class), rs.getObject("patient_id", UUID.class), rs.getObject("package_id", UUID.class),
                rs.getLong("amount_minor"), rs.getString("currency"), rs.getObject("payment_intent_id", UUID.class), rs.getString("status"),
                rs.getObject("package_instance_id", UUID.class),
                rs.getTimestamp("invoice_link_sent_at") == null ? null : rs.getTimestamp("invoice_link_sent_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant());
    }

    /** At most 10 (a WhatsApp list message): on sale, flagged, and tax-inclusive (the link price must equal the invoice total). */
    List<Sellable> sellable(UUID tenantId) {
        return jdbc.query("SELECT id, name, price FROM packages WHERE tenant_id = ? AND status = 'on_sale' AND sell_on_whatsapp AND tax_inclusive " +
                        "ORDER BY name, id LIMIT 10",
                (rs, i) -> new Sellable(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBigDecimal("price")), tenantId);
    }

    boolean isSellable(UUID tenantId, UUID packageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM packages WHERE tenant_id = ? AND id = ? AND status = 'on_sale' " +
                "AND sell_on_whatsapp AND tax_inclusive)", Boolean.class, tenantId, packageId));
    }

    int setSellOnWhatsapp(UUID tenantId, UUID packageId, boolean enabled) {
        return jdbc.update("UPDATE packages SET sell_on_whatsapp = ? WHERE tenant_id = ? AND id = ?", enabled, tenantId, packageId);
    }

    boolean sellOnWhatsapp(UUID tenantId, UUID packageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT sell_on_whatsapp FROM packages WHERE tenant_id = ? AND id = ?", Boolean.class, tenantId, packageId));
    }

    UUID createdBy(UUID tenantId, UUID packageId) {
        return jdbc.queryForObject("SELECT created_by FROM packages WHERE tenant_id = ? AND id = ?", UUID.class, tenantId, packageId);
    }

    /** Pending links older than their expiry become 'expired' (nothing was created for them). Returns how many. */
    int expireDue(UUID tenantId, Instant now) {
        return jdbc.update("UPDATE package_orders SET status = 'expired' WHERE tenant_id = ? AND status = 'pending' AND expires_at < ?", tenantId, Timestamp.from(now));
    }

    Optional<Order> openOrder(UUID tenantId, UUID patientId, UUID packageId, Instant now) {
        return jdbc.query("SELECT " + COLS + " FROM package_orders WHERE tenant_id = ? AND patient_id = ? AND package_id = ? AND status = 'pending' " +
                "AND expires_at >= ? ORDER BY created_at DESC LIMIT 1", PackageOrderRepository::map, tenantId, patientId, packageId, Timestamp.from(now)).stream().findFirst();
    }

    UUID insert(UUID tenantId, UUID patientId, UUID packageId, long amountMinor, String currency, Instant expiresAt) {
        return jdbc.queryForObject("INSERT INTO package_orders (tenant_id, patient_id, package_id, amount_minor, currency, expires_at) VALUES (?,?,?,?,?,?) RETURNING id",
                UUID.class, tenantId, patientId, packageId, amountMinor, currency, Timestamp.from(expiresAt));
    }

    void attachLink(UUID tenantId, UUID orderId, UUID intentId, Instant expiresAt) {
        jdbc.update("UPDATE package_orders SET payment_intent_id = ?, expires_at = ? WHERE tenant_id = ? AND id = ? AND status = 'pending'",
                intentId, Timestamp.from(expiresAt), tenantId, orderId);
    }

    void cancel(UUID tenantId, UUID orderId) {
        jdbc.update("UPDATE package_orders SET status = 'cancelled' WHERE tenant_id = ? AND id = ? AND status = 'pending'", tenantId, orderId);
    }

    Optional<Order> lock(UUID tenantId, UUID orderId) {
        return jdbc.query("SELECT " + COLS + " FROM package_orders WHERE tenant_id = ? AND id = ? FOR UPDATE", PackageOrderRepository::map, tenantId, orderId).stream().findFirst();
    }

    void markPaid(UUID tenantId, UUID orderId, UUID instanceId, Instant at) {
        jdbc.update("UPDATE package_orders SET status = 'paid', package_instance_id = ?, paid_at = ? WHERE tenant_id = ? AND id = ?",
                instanceId, Timestamp.from(at), tenantId, orderId);
    }

    Optional<Order> byInstance(UUID tenantId, UUID instanceId) {
        return jdbc.query("SELECT " + COLS + " FROM package_orders WHERE tenant_id = ? AND package_instance_id = ? FOR UPDATE", PackageOrderRepository::map, tenantId, instanceId)
                .stream().findFirst();
    }

    void markInvoiceLinkSent(UUID tenantId, UUID orderId, Instant at) {
        jdbc.update("UPDATE package_orders SET invoice_link_sent_at = ? WHERE tenant_id = ? AND id = ?", Timestamp.from(at), tenantId, orderId);
    }

    /** True when the patient's newest order is 'expired' (the chat then offers to talk to the clinic). */
    boolean lastOrderExpired(UUID tenantId, UUID patientId) {
        return jdbc.query("SELECT status FROM package_orders WHERE tenant_id = ? AND patient_id = ? ORDER BY created_at DESC LIMIT 1",
                (rs, i) -> "expired".equals(rs.getString(1)), tenantId, patientId).stream().findFirst().orElse(false);
    }
}
