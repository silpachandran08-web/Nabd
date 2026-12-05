package com.nabd.control;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** COM-015: the Control Plane keeps each clinic's daily message usage from comms.usage.reported.v1 (the Gateway's rollup), for billing. */
class Com015UsageFeedTest extends ControlPlaneTestBase {

    static final String STREAM = "ev:in:comms";
    @Autowired ObjectMapper json;

    private void publish(UUID tenant, String day, String items) {
        String ce = "{\"specversion\":\"1.0\",\"id\":\"usage:" + tenant + ":" + day + "\",\"source\":\"comms-gateway\",\"type\":\"comms.usage.reported.v1\","
                + "\"subject\":\"" + tenant + "\",\"tenantid\":\"" + tenant + "\",\"region\":\"in\",\"data\":{\"tenantId\":\"" + tenant + "\",\"day\":\"" + day
                + "\",\"items\":" + items + ",\"whatsappMonthCount\":9,\"version\":20773}}";
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", ce)).withStreamKey(STREAM));
    }

    private List<Map<String, Object>> rows(UUID tenant) {
        return jdbc.queryForList("SELECT day::text AS day, channel, category, message_count, cost_minor, currency FROM tenant_message_usage_daily "
                + "WHERE tenant_id = ? ORDER BY day, channel, category", tenant);
    }

    @Test
    void aReportedDayLandsPerChannelAndCategory_aReplayOverwritesTheSameRowsAndOtherCommsEventsAreIgnored() {
        UUID t = UUID.randomUUID(), marker = UUID.randomUUID();
        String items = "[{\"channel\":\"whatsapp\",\"category\":\"utility\",\"count\":120,\"costMinor\":1380,\"currency\":\"INR\"},"
                + "{\"channel\":\"sms\",\"category\":\"otp\",\"count\":4,\"costMinor\":72,\"currency\":\"INR\"}]";
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", "{\"specversion\":\"1.0\",\"id\":\"n1\",\"type\":\"comms.notification.requested.v1\",\"tenantid\":\""
                + t + "\",\"data\":{}}")).withStreamKey(STREAM));
        publish(t, "2026-11-16", items);
        publish(t, "2026-11-16", items); // at-least-once: the same event again
        publish(marker, "2026-11-16", "[{\"channel\":\"whatsapp\",\"category\":\"marketing\",\"count\":1,\"costMinor\":78,\"currency\":\"INR\"}]");
        eventually(10_000, () -> !rows(marker).isEmpty()); // everything before it has been handled
        List<Map<String, Object>> r = rows(t);
        assertEquals(2, r.size());
        assertEquals("whatsapp", r.get(1).get("channel"));
        assertEquals("utility", r.get(1).get("category"));
        assertEquals(120L, r.get(1).get("message_count"));
        assertEquals(1380L, r.get(1).get("cost_minor"));
        assertEquals("INR", r.get(1).get("currency").toString().trim());
        assertTrue(r.stream().allMatch(x -> "2026-11-16".equals(x.get("day"))));
    }
}
