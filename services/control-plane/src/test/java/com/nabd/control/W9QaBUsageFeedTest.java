package com.nabd.control;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.StreamRecords;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wave 9 QA-B: COM-015 control-plane usage consumer, poison events and isolation. */
class W9QaBUsageFeedTest extends ControlPlaneTestBase {

    static final String STREAM = "ev:in:comms";

    private void publish(UUID tenant, String day, String items) {
        String ce = "{\"specversion\":\"1.0\",\"id\":\"u:" + UUID.randomUUID() + "\",\"type\":\"comms.usage.reported.v1\",\"tenantid\":\"" + tenant + "\",\"data\":{\"tenantId\":\"" + tenant
                + "\",\"day\":\"" + day + "\",\"items\":" + items + ",\"whatsappMonthCount\":1,\"version\":1}}";
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", ce)).withStreamKey(STREAM));
    }

    private long count(UUID t) { return jdbc.queryForObject("SELECT count(*) FROM tenant_message_usage_daily WHERE tenant_id = ?", Long.class, t); }

    @Test
    void e2_e3_poisonEventsDoNotBlockTheStream_replayOverwrites_tenantsStaySeparate() {
        UUID bad = UUID.randomUUID(), neg = UUID.randomUUID(), a = UUID.randomUUID(), b = UUID.randomUUID();
        Long dlqBefore = valkey.opsForStream().size("ev:in:dlq");
        publish(bad, "2026-11-16", "[{\"channel\":\"telegram\",\"category\":\"utility\",\"count\":1,\"costMinor\":1,\"currency\":\"INR\"}]");
        publish(neg, "2026-11-16", "[{\"channel\":\"whatsapp\",\"category\":\"utility\",\"count\":-5,\"costMinor\":1,\"currency\":\"INR\"}]");
        publish(a, "2026-11-16", "[{\"channel\":\"whatsapp\",\"category\":\"utility\",\"count\":10,\"costMinor\":100,\"currency\":\"INR\"}]");
        publish(a, "2026-11-16", "[{\"channel\":\"whatsapp\",\"category\":\"utility\",\"count\":12,\"costMinor\":120,\"currency\":\"INR\"}]");
        publish(b, "2026-11-16", "[{\"channel\":\"whatsapp\",\"category\":\"utility\",\"count\":1,\"costMinor\":9,\"currency\":\"SAR\"}]");
        eventually(10_000, () -> count(b) == 1 && count(a) == 1); // good events land while the poison ones retry
        assertEquals(0, count(bad));
        assertEquals(0, count(neg));
        assertEquals(12L, jdbc.queryForObject("SELECT message_count FROM tenant_message_usage_daily WHERE tenant_id = ?", Long.class, a));
        assertEquals(9L, jdbc.queryForObject("SELECT cost_minor FROM tenant_message_usage_daily WHERE tenant_id = ?", Long.class, b));
        eventually(60_000, () -> valkey.opsForStream().size("ev:in:dlq") >= dlqBefore + 2);
        assertTrue(valkey.opsForStream().size("ev:in:dlq") >= dlqBefore + 2);
    }
}
