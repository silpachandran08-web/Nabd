package com.nabd.control;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Writes to tenant_directory. Every write is an idempotent upsert, so a redelivered event changes nothing. */
@Component
public class TenantDirectory {

    private final JdbcTemplate jdbc;

    TenantDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Applied only when the event is newer than the last status applied for this tenant (data.version is monotonic per tenant). */
    void status(UUID tenantId, String status, long version) {
        jdbc.update("INSERT INTO tenant_directory (tenant_id, status, status_version) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant_id) DO UPDATE SET status = excluded.status, status_version = excluded.status_version, updated_at = now() "
                + "WHERE tenant_directory.status_version < excluded.status_version", tenantId, status, version);
    }

    void region(UUID tenantId, String regionCode, String cell) {
        jdbc.update("INSERT INTO tenant_directory (tenant_id, region_code, cell) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant_id) DO UPDATE SET region_code = excluded.region_code, cell = excluded.cell, updated_at = now()",
                tenantId, regionCode, cell);
    }

    void brand(UUID tenantId, UUID brandId, UUID ownerId) {
        jdbc.update("INSERT INTO tenant_directory (tenant_id, brand_id, owner_id) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant_id) DO UPDATE SET brand_id = excluded.brand_id, owner_id = excluded.owner_id, updated_at = now()",
                tenantId, brandId, ownerId);
    }

    /** COM-015: one closed clinic day's message usage (counts and provider cost, never a recipient). A replay overwrites the same rows. */
    void usage(UUID tenantId, tools.jackson.databind.JsonNode data) {
        java.time.LocalDate day = java.time.LocalDate.parse(data.path("day").asString("")); // throws on a malformed event: retried, then dead-lettered
        if (!data.path("items").isArray() || !data.path("version").isIntegralNumber()) {
            throw new IllegalArgumentException("usage event without items/version");
        }
        for (tools.jackson.databind.JsonNode i : data.path("items")) {
            if (!i.path("count").isIntegralNumber() || !i.path("costMinor").isIntegralNumber() || i.path("channel").asString("").isBlank()
                    || i.path("category").asString("").isBlank() || i.path("currency").asString("").length() != 3) {
                throw new IllegalArgumentException("malformed usage item");
            }
            jdbc.update("INSERT INTO tenant_message_usage_daily (tenant_id, day, channel, category, message_count, cost_minor, currency) VALUES (?,?,?,?,?,?,?) "
                    + "ON CONFLICT (tenant_id, day, channel, category) DO UPDATE SET message_count = excluded.message_count, cost_minor = excluded.cost_minor, "
                    + "currency = excluded.currency, updated_at = now()", tenantId, day, i.path("channel").asString(), i.path("category").asString(),
                    i.path("count").asLong(), i.path("costMinor").asLong(), i.path("currency").asString());
        }
    }
}
