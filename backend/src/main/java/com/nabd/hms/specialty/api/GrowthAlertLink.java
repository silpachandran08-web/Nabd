package com.nabd.hms.specialty.api;

import java.util.UUID;

/** CLN-053: lets the vitals save run the faltering-growth rules for the child. Runs in the caller's transaction and bound tenant. */
public interface GrowthAlertLink {

    /** Call after the visit's vitals are stored. Does nothing for a patient who is not a child, or when no growth reference is loaded for them. */
    void vitalsRecorded(UUID patientId, UUID staffId);
}
