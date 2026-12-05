package com.nabd.hms.pharmacy.api;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/** CLN-025: what the prescriber's routing choice needs from the clinic pharmacy. Runs in the caller's tenant transaction. */
public interface RxRouting {

    /** The tenant's pharmacy mode code: external, hybrid or in_house. */
    String mode();

    /** The coded drugs among {@code drugIds} that the clinic pharmacy stocks (active, with a stock balance). */
    Set<String> stockedKeys(Collection<String> drugIds, Collection<String> names);

    /** The patient buys elsewhere: an open worklist entry for the prescription leaves the queue (cancelled). True when one was withdrawn. */
    boolean withdrawFromQueue(UUID prescriptionId);
}
