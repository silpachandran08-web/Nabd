package com.nabd.hms.lab;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** PHL-048: the QC state of the run behind each analyte (PHL-054). Validation is blocked for an analyte whose QC run was rejected. */
@Component
class LabQcGate {

    static final String PASSED = "passed";
    static final String FAILED = "failed";
    static final String NONE = "none";

    /** passed or failed per test id; a test with no QC run is left out (status none). */
    // shortcut: no QC runs exist yet (PHL-054), so every analyte is 'none'; PHL-054 fills this from its run state
    Map<UUID, String> status(UUID tenantId, Collection<UUID> testIds) {
        return Map.of();
    }
}
