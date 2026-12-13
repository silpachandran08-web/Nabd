package com.nabd.hms.messaging;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.iam.api.StaffLicenceSync;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * COM-021 criterion 3: comms.sender.throttled.v1 (rating, block-rate or override change of a sender) -> a WhatsApp utility message to each
 * owner's own number. The in-app half is the Setup > WhatsApp banner (COM-022, reads the live sender state); platform ops get the same event
 * on the control-plane side. A shared Nabd sender (nil tenant) has no owner here. Tier-only changes do not alert. The text carries ratings
 * and lane names only. No approved sender_quality_alert template = no message (the banner stands); the dedupe key makes a redelivery harmless.
 */
@Component
class SenderQualityAlertConsumer implements EventConsumer {

    private static final UUID NO_TENANT = new UUID(0, 0);

    private final NotificationPort notifications;
    private final StaffLicenceSync staff;

    SenderQualityAlertConsumer(NotificationPort notifications, StaffLicenceSync staff) {
        this.notifications = notifications;
        this.staff = staff;
    }

    @Override
    public String group() {
        return "sender-quality-alerts";
    }

    @Override
    public Set<String> types() {
        return Set.of(DomainEventType.SENDER_THROTTLED.type());
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.DB_LEDGER;
    }

    @Override
    public void handle(Event event) {
        var d = event.data();
        String kind = d.path("kind").asString();
        if (NO_TENANT.equals(event.tenantId()) || "tier".equals(kind) || !notifications.sendable(NotificationPurpose.SENDER_QUALITY_ALERT, "en")) {
            return;
        }
        String change = switch (kind) {
            case "rating" -> "quality rating " + d.path("from").asString() + " to " + d.path("to").asString();
            case "block_rate" -> "block rate over 1.5% in 24 hours";
            default -> "ops override " + d.path("to").asString();
        };
        String effect = switch (d.path("throttleMode").asString()) {
            case "bulk_paused" -> "Recalls, reviews and campaigns are paused. Reminders and OTPs continue.";
            case "replies_only" -> "Only replies, OTPs and queue updates are sent.";
            default -> "All message types are sending.";
        };
        for (StaffLicenceSync.Contact owner : staff.owners()) {
            if (owner.phone() != null && !owner.phone().isBlank()) {
                notifications.request(new NotificationRequest(NotificationPurpose.SENDER_QUALITY_ALERT, "sender_quality", event.tenantId(), null, owner.phone(), "en",
                        List.of(change, effect), null, null, null, "sender-quality:" + d.path("version").asLong() + ":" + owner.staffId()));
            }
        }
    }
}
