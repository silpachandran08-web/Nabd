package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.queue.api.ReadingRequests;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/** CLN-049: files a held booking request for a patch-test reading; reception accepts, moves or declines it like any other request (ACC-010). */
@Service
class ReadingRequestsImpl implements ReadingRequests {

    private static final int TRIES = 8;

    private final BookingRequestRepository repo;
    private final TenantContext tenant;

    ReadingRequestsImpl(BookingRequestRepository repo, TenantContext tenant) {
        this.repo = repo;
        this.tenant = tenant;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID requestReading(UUID patientId, UUID doctorId, Instant start) {
        UUID t = tenant.current();
        BookingDecision.Policy policy = repo.policy(t);
        Instant at = start;
        for (int i = 0; i < TRIES; i++, at = at.plus(MINUTES, ChronoUnit.MINUTES)) {
            Instant end = at.plus(MINUTES, ChronoUnit.MINUTES);
            if (repo.overlaps(t, doctorId, at, end, new UUID(0, 0))) continue;
            UUID id = repo.insertRouted(t, patientId, doctorId, at, end, "requested", "desk", "follow_up", null, policy.version(), null, null);
            repo.insertDetails(t, id, "patch_test_reading", List.of(), null, start);
            return id;
        }
        throw new ApiException(HttpStatus.CONFLICT, "reading-slot-taken", "No free time near the reading",
                "The doctor has no free quarter hour near the reading time. Book the reading by hand.");
    }
}
