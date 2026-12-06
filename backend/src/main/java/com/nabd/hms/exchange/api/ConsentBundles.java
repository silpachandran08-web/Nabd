package com.nabd.hms.exchange.api;

import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * IDC-044 (doc 07 s5.2): the custodian adapter. Builds one read-only FHIR R4 Bundle of the providing facility's records for one consent
 * artefact, from exactly one tenant context, on a separate connection as nabd_exchange_reader (SELECT only, no widening setting): shared data
 * never travels by widening row security.
 *
 * <p>What goes in is decided by the artefact as the consent plane holds it now, never by the caller: the artefact must be ACTIVE, inside its
 * validity window and under its access cap (PEP 2: checked again here, whatever the caller checked), and only its categories are read. A sensitivity
 * label (mental_health, hiv_sti, ...) is disclosed only when the artefact's categories name it. The {@link Scope} can only narrow further.
 * Category tokens: notes, prescriptions, labs, vitals, allergies, conditions, documents (an unknown token reads nothing).
 *
 * <p>This only builds: counting the access (ConsentArtefacts.recordAccess), the audit rows and any caching belong to the caller (IDC-045, IDC-058).
 * The caller must be a party to the artefact (its facility's tenant bound); the artefact is not found otherwise.
 */
public interface ConsentBundles {

    /**
     * @param artefactId   the consent artefact
     * @param from         earliest record time to disclose (inclusive), null = no lower bound
     * @param to           latest record time to disclose (exclusive), null = no upper bound
     * @param careContexts the encounters (queue_entries.encounter_id) to disclose, null or empty = every encounter; records that belong to no
     *                     encounter (allergies, conditions) are then left out
     */
    record Scope(UUID artefactId, Instant from, Instant to, List<UUID> careContexts) {
    }

    /** @throws com.nabd.hms.common.ApiException 404 not a party / no record of the person there, 410 'artefact-not-active', 503 when the adapter is off */
    ObjectNode buildBundle(Scope scope, UUID accessId);
}
