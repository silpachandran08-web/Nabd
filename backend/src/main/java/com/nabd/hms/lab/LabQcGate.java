package com.nabd.hms.lab;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * PHL-048/PHL-054: the QC state behind each analyte. Validation is blocked for an analyte with an unresolved QC rejection (any analyser:
 * results do not record the analyser that ran them yet, so the block is per analyte, the safe side).
 * A lab with no QC run for an analyte is NOT blocked (status none): the spec does not say that missing daily QC blocks release, see DECISIONS_PENDING.
 */
@Component
class LabQcGate {

    static final String PASSED = "passed";
    static final String FAILED = "failed";
    static final String NONE = "none";

    private final LabQcRepository repo;

    LabQcGate(LabQcRepository repo) {
        this.repo = repo;
    }

    /** passed or failed per test id; a test with no QC run is left out (status none). */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    Map<UUID, String> status(UUID tenantId, Collection<UUID> testIds) {
        Map<UUID, String> out = new HashMap<>();
        repo.testsWithRuns(tenantId, testIds).forEach(t -> out.put(t, PASSED));
        repo.blockedTests(tenantId, testIds).forEach(t -> out.put(t, FAILED));
        return out;
    }
}
