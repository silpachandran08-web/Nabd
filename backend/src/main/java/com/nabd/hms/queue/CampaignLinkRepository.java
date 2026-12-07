package com.nabd.hms.queue;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** ADM-053: campaign_links (this module is its only writer). */
@Repository
class CampaignLinkRepository {

    private static final String COLS = "id, channel, tag, promo_code, url, created_at";

    private final JdbcTemplate jdbc;

    CampaignLinkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The clinic's WhatsApp number as digits, null when missing or not 8-15 digits. */
    String whatsappNumber(UUID tenantId) {
        List<String> found = jdbc.queryForList("SELECT whatsapp_number FROM tenants WHERE id = ?", String.class, tenantId);
        String d = found.isEmpty() || found.get(0) == null ? "" : found.get(0).replaceAll("\\D", "");
        return d.length() >= 8 && d.length() <= 15 ? d : null;
    }

    boolean tagExists(UUID tenantId, String tag) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM campaign_links WHERE tenant_id = ? AND lower(tag) = lower(?))", Boolean.class, tenantId, tag));
    }

    CampaignLinkController.Link insert(UUID tenantId, String channel, String tag, String promo, String url, UUID staffId, Instant now) {
        return jdbc.queryForObject("INSERT INTO campaign_links (tenant_id, channel, tag, promo_code, url, created_by, created_at) VALUES (?,?,?,?,?,?,?) RETURNING " + COLS,
                (rs, i) -> row(rs), tenantId, channel, tag, promo, url, staffId, Timestamp.from(now));
    }

    List<CampaignLinkController.Link> list(UUID tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM campaign_links WHERE tenant_id = ? ORDER BY created_at DESC, id DESC", (rs, i) -> row(rs), tenantId);
    }

    private static CampaignLinkController.Link row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new CampaignLinkController.Link(rs.getObject("id", UUID.class), rs.getString("channel"), rs.getString("tag"), rs.getString("promo_code"),
                rs.getString("url"), null, rs.getTimestamp("created_at").toInstant());
    }
}
