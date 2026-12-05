package com.nabd.hms.platform.maintenance;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.OutboxEventHandler;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * PLT-060: consumes platform.maintenance.scheduled.v1 and sends each active owner one WhatsApp utility message (date, start and end
 * in the clinic's own time zone, nothing else), deduplicated per window and owner so an outbox retry never sends twice. A clinic
 * without an approved maintenance_notice template gets no message (the in-app notice is unaffected); the template is a Meta approval (external).
 */
@Component
class MaintenanceScheduledNotifier implements OutboxEventHandler {

    private final ObjectMapper mapper;
    private final ActorDirectory actors;
    private final NotificationPort notifications;
    private final ClinicClock clinicClock;

    MaintenanceScheduledNotifier(ObjectMapper mapper, ActorDirectory actors, NotificationPort notifications, ClinicClock clinicClock) {
        this.mapper = mapper;
        this.actors = actors;
        this.notifications = notifications;
        this.clinicClock = clinicClock;
    }

    @Override
    public String eventType() {
        return "platform.maintenance.scheduled.v1";
    }

    @Override
    public void handle(OutboxEvent e) throws Exception {
        if (!notifications.sendable(NotificationPurpose.MAINTENANCE_NOTICE, "en")) {
            return;
        }
        JsonNode p = mapper.readTree(e.payloadJson());
        UUID window = UUID.fromString(p.path("windowId").asString());
        ZoneId zone = clinicClock.zone(e.tenantId());
        var start = Instant.parse(p.path("startsAt").asString()).atZone(zone);
        var end = Instant.parse(p.path("endsAt").asString()).atZone(zone);
        List<String> params = List.of(start.format(DateTimeFormatter.ISO_LOCAL_DATE), start.format(DateTimeFormatter.ofPattern("HH:mm")),
                end.format(DateTimeFormatter.ofPattern("HH:mm")));
        for (ActorDirectory.OwnerContact o : actors.activeOwners(e.tenantId())) {
            if (o.mobilePhone() != null && !o.mobilePhone().isBlank()) {
                notifications.request(new NotificationRequest(NotificationPurpose.MAINTENANCE_NOTICE, "maintenance_window", window, null,
                        o.mobilePhone(), "en", params, null, null, null, "maintenance:" + window + ":" + o.id()));
            }
        }
    }
}
