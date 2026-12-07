package com.nabd.hms.specialty.api;

import java.util.Optional;
import java.util.UUID;

/** CLN-057: lets the prescription pad resolve a herbal line's formulation from the clinic's own list. Runs in the caller's tenant transaction. */
public interface AyuFormulations {

    record Formulation(UUID id, String name, String classicalRef, String form, boolean active) {
    }

    Optional<Formulation> find(UUID tenantId, UUID id);
}
