package com.nabd.comms.onboarding;

import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** COM-017: publishes the catalogued {@code comms.sender.activated.v1} on ev:&lt;region&gt;:comms (CloudEvents envelope in one field "ce"). The CloudEvents id is stable per sender, so a re-publish dedupes. */
public class SenderActivatedEvents {

    public static final String TYPE = "comms.sender.activated.v1";

    private final StringRedisTemplate valkey;
    private final ObjectMapper json;
    private final Clock clock;
    private final String region;

    public SenderActivatedEvents(StringRedisTemplate valkey, ObjectMapper json, Clock clock, String region) {
        this.valkey = valkey;
        this.json = json;
        this.clock = clock;
        this.region = region;
    }

    public void publish(UUID tenantId, UUID senderId, Instant activatedAt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tenantId", tenantId.toString());
        data.put("senderAccountId", senderId.toString());
        data.put("at", activatedAt.toString());
        data.put("version", 1); // a sender activates once
        Map<String, Object> ce = new LinkedHashMap<>();
        ce.put("specversion", "1.0");
        ce.put("id", "sender-activated:" + senderId);
        ce.put("source", "core/messaging");
        ce.put("type", TYPE);
        ce.put("time", clock.instant().toString());
        ce.put("subject", senderId.toString());
        ce.put("tenantid", tenantId.toString());
        ce.put("region", region);
        ce.put("dataschema", "urn:nabd:event-schema:" + TYPE);
        ce.put("datacontenttype", "application/json");
        ce.put("data", data);
        valkey.opsForStream().add(StreamRecords.string(Map.of("ce", json.writeValueAsString(ce))).withStreamKey("ev:" + region + ":comms"));
    }
}
