package com.nabd.hms.common;

import java.util.UUID;

/**
 * Shared kernel: a module that reacts to visit.completed.v1 implements this. The outbox allows one handler per event type, so
 * patient.proxy.VisitInstructionsConsumer (the registered one) calls every listener, inside the clinic's transaction. Idempotent.
 */
public interface VisitCompletedListener {

    void onVisitCompleted(UUID entryId);
}
