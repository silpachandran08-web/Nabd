package com.nabd.hms.realtime;

import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * ACC-021: the 'sse-fanout' consumer group (OPS-017). Turns committed domain events into {type, id, v, fields} deltas on
 * the realtime topics. Idempotent on the CloudEvents id (Valkey key), so a redelivery never duplicates a delta; v is the
 * event's own monotonic version, so clients apply a delta only when v is newer. The event data is PHI-free by contract
 * and is passed through minus the tenant id: ids, statuses, tokens, versions, no names.
 * visit.eta.updated.v1 is pushed by EtaProjection straight to the hub (a Valkey delta, not an outbox event); the route stays for outbox producers.
 */
@Component
class SseFanoutConsumer implements EventConsumer {

    private record Route(List<RealtimeTopic> topics, String idField) {
    }

    private static final java.util.Map<String, Route> BASE_ROUTES = java.util.Map.of(
            "comms.message.status_changed.v1", new Route(List.of(RealtimeTopic.MESSAGES, RealtimeTopic.INBOX), "messageId"), // COM-006; COM-031: ticks in the inbox
            "visit.queue_entry.created.v1", new Route(List.of(RealtimeTopic.QUEUE, RealtimeTopic.NURSING), "entryId"),
            "visit.queue_entry.changed.v1", new Route(List.of(RealtimeTopic.QUEUE, RealtimeTopic.NURSING), "entryId"),
            "visit.eta.updated.v1", new Route(List.of(RealtimeTopic.QUEUE), "entryId"),
            "scheduling.doctor_status.changed.v1", new Route(List.of(RealtimeTopic.DOCTOR_STATUS), "doctorId"),
            "scheduling.doctor_delay.changed.v1", new Route(List.of(RealtimeTopic.DOCTOR_STATUS), "doctorId"),
            "scheduling.appointment.booked.v1", new Route(List.of(RealtimeTopic.REQUESTS), "appointmentId"),
            "scheduling.appointment.cancelled.v1", new Route(List.of(RealtimeTopic.REQUESTS), "appointmentId"),
            "scheduling.appointment.rescheduled.v1", new Route(List.of(RealtimeTopic.REQUESTS), "appointmentId"),
            "scheduling.booking.routed.v1", new Route(List.of(RealtimeTopic.REQUESTS), "appointmentId")); // ACC-009/010
    /** Map.of holds 10 pairs at most: later additions go here. ACC-025: a no-show is a change on the requests board. FIN-020: the checkout screen sees an invoice turn paid. */
    private static final Route BILLING_ROUTE = new Route(List.of(RealtimeTopic.BILLING), "invoiceId");
    private static final java.util.Map<String, Route> ROUTES;
    static {
        java.util.Map<String, Route> all = new java.util.HashMap<>(BASE_ROUTES);
        Route doctorStatus = new Route(List.of(RealtimeTopic.DOCTOR_STATUS), "doctorId"); // ACC-024: ids and minutes only
        for (String t : List.of("scheduling.doctor_delay.announced.v1", "scheduling.doctor_delay.cleared.v1", "scheduling.queue.paused.v1")) all.put(t, doctorStatus);
        all.put("scheduling.appointment.no_show.v1", new Route(List.of(RealtimeTopic.REQUESTS), "appointmentId"));
        all.put("scheduling.appointment.confirmed.v1", new Route(List.of(RealtimeTopic.REQUESTS, RealtimeTopic.QUEUE), "appointmentId")); // COM-043: confirmed-by-patient chip
        Route inbox = new Route(List.of(RealtimeTopic.INBOX), "threadId"); // COM-030/032: ids only; the open inbox then re-reads
        for (String t : List.of("comms.inbound.received.v1", "comms.thread.mode_changed.v1", "comms.thread.tagged_clinical.v1")) all.put(t, inbox);
        all.put("nursing.inbox_item.created.v1", new Route(List.of(RealtimeTopic.NURSING), "itemId")); // CLN-016
        all.put("nursing.inbox_item.sla_breached.v1", new Route(List.of(RealtimeTopic.NURSING), "itemId"));
        all.put("nursing.task.created.v1", new Route(List.of(RealtimeTopic.NURSING), "taskId")); // CLN-017
        all.put("nursing.task.escalated.v1", new Route(List.of(RealtimeTopic.NURSING), "taskId"));
        all.put("billing.payment.recorded.v1", BILLING_ROUTE);
        all.put("billing.invoice.paid.v1", BILLING_ROUTE);
        Route approvals = new Route(List.of(RealtimeTopic.BILLING), "approvalId"); // FIN-018: the desk banner and the owner inbox
        all.put("billing.discount.approval_requested.v1", approvals);
        all.put("billing.discount.approval_decided.v1", approvals);
        Route worklist = new Route(List.of(RealtimeTopic.PHARMACY_WORKLIST), "entryId"); // PHL-012: ids and status only
        all.put("pharmacy.worklist.entry_created.v1", worklist);
        all.put("pharmacy.worklist.status_changed.v1", worklist);
        all.put("pharmacy.verification.line_refused.v1", new Route(List.of(RealtimeTopic.QUEUE), "prescriptionId")); // PHL-017: ids and a code only; the prescriber reads the refusal in the app
        all.put("pharmacy.sync.conflict_raised.v1", new Route(List.of(RealtimeTopic.PHARMACY_SYNC), "conflictId")); // PHL-037: the open conflicts inbox
        all.put("lab.order.placed.v1", new Route(List.of(RealtimeTopic.LAB_WORKLIST), "orderId")); // PHL-043: a STAT order reaches the open lab worklist
        Route critical = new Route(List.of(RealtimeTopic.LAB_CRITICAL), "alertId"); // PHL-050: the doctor's red banner and the lab's countdown
        all.put("lab.critical_value.raised.v1", critical);
        all.put("lab.critical_value.escalated.v1", critical);
        all.put("lab.critical_value.acknowledged.v1", critical);
        Route results = new Route(List.of(RealtimeTopic.RESULTS), "sampleId"); // CLN-015: the open results inbox re-reads (ids only; the doctor filter is the server's)
        all.put("lab.result.validated.v1", results);
        all.put("clinical.result.acknowledged.v1", new Route(List.of(RealtimeTopic.RESULTS), "reviewId"));
        all.put("lab.qc.run_rejected.v1", new Route(List.of(RealtimeTopic.LAB_WORKLIST), "runId")); // PHL-054: ids and rule names only
        all.put("reporting.ops_alert.raised.v1", new Route(List.of(RealtimeTopic.OPS), "code")); // ADM-042: code and severity only
        ROUTES = java.util.Map.copyOf(all);
    }
    /** Revocation: these end the staff member's open streams (or the tenant's, for a role) so permissions are re-checked on reconnect. */
    private static final Set<String> CLOSERS = Set.of("iam.session.revoked.v1", "iam.staff.changed.v1", "iam.role.changed.v1");

    private final RealtimeHub hub;
    private final ObjectMapper json;

    SseFanoutConsumer(RealtimeHub hub, ObjectMapper json) {
        this.hub = hub;
        this.json = json;
    }

    @Override
    public String group() {
        return "sse-fanout";
    }

    @Override
    public Set<String> types() {
        Set<String> all = new java.util.HashSet<>(ROUTES.keySet());
        all.addAll(CLOSERS);
        return all;
    }

    @Override
    public Idempotency idempotency() {
        return Idempotency.VALKEY_SET;
    }

    @Override
    public void handle(Event e) {
        if (CLOSERS.contains(e.type())) {
            String staff = e.data().path("staffId").asString("");
            hub.closeStreams(e.tenantId(), staff.isEmpty() ? null : UUID.fromString(staff));
            return;
        }
        Route r = ROUTES.get(e.type());
        ObjectNode fields = json.createObjectNode();
        e.data().properties().forEach(en -> {
            if (!en.getKey().equals("tenantId") && !en.getKey().equals("version")) {
                fields.set(en.getKey(), en.getValue());
            }
        });
        String id = e.data().path(r.idField()).asString(e.subject() == null ? e.id() : e.subject().toString());
        for (RealtimeTopic t : r.topics()) {
            ObjectNode delta = json.createObjectNode().put("type", e.type()).put("id", id).put("v", e.version()).put("topic", t.wire());
            delta.set("fields", fields);
            hub.publish(e.tenantId(), t, delta.toString());
        }
    }
}
