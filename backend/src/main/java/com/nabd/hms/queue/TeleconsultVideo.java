package com.nabd.hms.queue;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * CLN-058: the video partner behind an adapter (CEO-18: Nabd does not own the video surface; the partner and its contract are a founder
 * decision). Implement this as a Spring bean to make joining links; with no bean the visit is booked and paid, the confirmation says the
 * clinic will share the link, and the audit trail records {@code teleconsult.join_link_unavailable}. The link must be for one patient and one
 * visit; it carries no patient data.
 */
public interface TeleconsultVideo {

    /** The joining link for this visit, or empty when the partner cannot make one now. Called outside any transaction. */
    Optional<String> joinUrl(UUID tenantId, UUID appointmentId, Instant startsAt);
}
