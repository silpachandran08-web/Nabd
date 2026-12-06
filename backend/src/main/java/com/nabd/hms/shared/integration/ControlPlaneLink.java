package com.nabd.hms.shared.integration;

import java.util.Map;

/** PLT-063: this cell's calls to the Control Plane. The only implementation talks HTTP; tests use a fake. */
public interface ControlPlaneLink {

    /** The federated fleet view ({regions:[{cell, region, available, summary}]}), or null when the Control Plane cannot be reached. */
    Map<String, Object> fleet();

    /**
     * Tells the global login router that this identifier (staff email or mobile) signs in in {@code region}. Fire and forget, after the
     * caller's transaction commits and retried a few times when the Control Plane is down (PLT-063): a final failure is logged without the identifier and the user is simply asked to choose a country.
     */
    void registerLoginRoute(String identifier, String region);
}
