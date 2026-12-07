package com.nabd.hms.realtime;

import java.util.Arrays;
import java.util.Optional;

/** ACC-021: the SSE topics and the permission each one needs (checked at subscribe, and again whenever a role or session changes). */
public enum RealtimeTopic {
    QUEUE("queue", "queue:view"),
    NURSING("nursing", "nursing:view"),
    DOCTOR_STATUS("doctor-status", "queue:view"),
    REQUESTS("requests", "queue:create"),
    EXCEPTIONS("exceptions", "queue:view"),
    INBOX("inbox", "inbox:view"), // COM-030: the WhatsApp inbox (thread ids only; the screen then reads /v1/inbox)
    MESSAGES("messages", "patients:view"), // COM-006: delivery ticks on the patient file
    BILLING("billing", "billing:view"), // FIN-020: an invoice turns paid on the checkout screen
    PHARMACY_WORKLIST("pharmacy.worklist", "pharmacy:dispense"), // PHL-012: the In-house dispensing worklist
    PHARMACY_SYNC("pharmacy.sync", "pharmacy:edit"), // PHL-037: the offline-sync conflicts inbox count (ids, type and severity only)
    LAB_WORKLIST("lab.worklist", "lab:view"), // PHL-043: a lab order was placed (ids, priority and count only)
    LAB_CRITICAL("lab.critical", "lab:view"), // PHL-050: a critical value alert opened, escalated or was acknowledged (ids and step only)
    RESULTS("results", "clinical:view"), // CLN-015: a result was released or acknowledged (ids only; the doctor's inbox then re-reads /v1/clinical/results-inbox)
    OPS("ops", "reports:view"); // ADM-042: the owner's live operations alerts (doctor late, pharmacy wait, booking requests waiting)

    private final String wire;
    private final String permission;

    RealtimeTopic(String wire, String permission) {
        this.wire = wire;
        this.permission = permission;
    }

    public String wire() {
        return wire;
    }

    public String permission() {
        return permission;
    }

    public static Optional<RealtimeTopic> parse(String s) {
        return Arrays.stream(values()).filter(t -> t.wire.equals(s)).findFirst();
    }
}
