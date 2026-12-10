package com.nabd.hms.messaging;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-021 criterion 3: a rating change of the clinic's sender reaches each owner as a WhatsApp utility message, once. */
class Com021SenderQualityAlertApiTest extends S16E16FakeServicesBase {

    @Autowired
    SenderQualityAlertConsumer consumer;

    private SeededTenant clinic(boolean template) {
        SeededTenant t = seedTenant();
        seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@a.com", "+9195" + (10000000 + (int) (Math.random() * 89999999)), false);
        if (template) {
            inTenantTx(t.id(), () -> jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'sender_quality_alert', ?, 'en', 'UTILITY', 'Nabd', ?, 2, 'approved')""",
                    t.id(), "sqa_" + t.id().toString().substring(0, 8), "Your WhatsApp number: {{1}}. {{2}}"));
        }
        return t;
    }

    private void throttled(UUID tenant, String kind, String from, String to, String mode, long version) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tenantId", tenant.toString());
        data.put("senderAccountId", UUID.randomUUID().toString());
        data.put("kind", kind);
        data.put("from", from);
        data.put("to", to);
        data.put("throttleMode", mode);
        data.put("version", version);
        inTenantTx(tenant, () -> consumer.handle(new EventConsumer.Event("ev:in:comms", version + "-0", Long.toString(version),
                DomainEventType.SENDER_THROTTLED.type(), tenant, null, version, objectMapper.valueToTree(data))));
    }

    private int requests(UUID tenant) {
        return inTenantTx(tenant, () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'sender_quality_alert'", Integer.class));
    }

    @Test
    void aRatingChangeMessagesTheOwnerOnceAndATierChangeDoesNot() {
        SeededTenant t = clinic(true);
        throttled(t.id(), "rating", "GREEN", "YELLOW", "bulk_paused", 11);
        assertThat(requests(t.id())).isEqualTo(1);
        throttled(t.id(), "rating", "GREEN", "YELLOW", "bulk_paused", 11); // redelivery: same dedupe key
        assertThat(requests(t.id())).isEqualTo(1);
        throttled(t.id(), "tier", "TIER_1K", "TIER_10K", "bulk_paused", 12);
        assertThat(requests(t.id())).isEqualTo(1);
        throttled(t.id(), "block_rate", "auto", "bulk_paused", "bulk_paused", 13);
        assertThat(requests(t.id())).isEqualTo(2);
    }

    @Test
    void noApprovedTemplateOrTheSharedSenderSendsNothingAndDoesNotFail() {
        SeededTenant t = clinic(false);
        throttled(t.id(), "rating", "GREEN", "RED", "replies_only", 21);
        assertThat(requests(t.id())).isZero();
        SeededTenant with = clinic(true);
        throttled(new UUID(0, 0), "rating", "GREEN", "RED", "replies_only", 22);
        assertThat(requests(with.id())).isZero();
    }
}
