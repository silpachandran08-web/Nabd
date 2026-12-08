package com.nabd.hms.pharmacy;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PHL-006: what the pharmacist chose per item for the dispense being billed (course length, FEFO-override batches). The dispense service
 * sets it around the billing call on the request thread; RxDispensingImpl reads it when billing asks the pharmacy to issue the stock. */
@Component
class DispenseHints {

    record Pick(UUID batchId, int qty) {
    }

    record Hint(Integer courseDays, List<Pick> picks, String reason, UUID actorId) {
    }

    /** PHL-024: the second signer of a witness-register item sold on this dispense. */
    record Witness(UUID staffId, String pin) {
    }

    private final ThreadLocal<Map<UUID, Hint>> current = new ThreadLocal<>();
    private final ThreadLocal<Witness> witness = new ThreadLocal<>();

    void setWitness(Witness w) {
        witness.set(w);
    }

    Witness witness() {
        return witness.get();
    }

    void set(Map<UUID, Hint> hints) {
        current.set(hints);
    }

    void clear() {
        current.remove();
        witness.remove();
    }

    Hint of(UUID itemId) {
        Map<UUID, Hint> m = current.get();
        return m == null ? null : m.get(itemId);
    }
}
