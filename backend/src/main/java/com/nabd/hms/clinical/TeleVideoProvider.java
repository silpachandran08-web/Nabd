package com.nabd.hms.clinical;

import java.time.Instant;
import java.util.UUID;

/**
 * CLN-059: the compliant video partner behind an adapter (CEO-18: Nabd creates the room and the short-lived per-person join links; the
 * partner carries the media). Region-pinned: {@code region} is the clinic's region code and the partner account behind the adapter must
 * be in it, recording included. A link names one room and one role; it carries no patient data. Called outside a clinical read path.
 */
interface TeleVideoProvider {

    record Room(String partner, String ref) {
    }

    String name();

    /** Idempotent per session: asking twice for the same session gives the same room. {@code recording} is true only with the patient's consent. */
    Room createRoom(UUID tenantId, UUID sessionId, String region, boolean recording);

    /** A link for {@code role} ("doctor" or "patient") that stops working at {@code expiresAt}. */
    String joinUrl(Room room, String role, Instant expiresAt);
}
