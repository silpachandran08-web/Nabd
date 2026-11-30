package com.nabd.hms.queue;

import com.nabd.hms.billing.FakePaymentGateway;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-021 QA (independent of the engineer's tests): booking deposits, policy, lifecycle edges, isolation, transaction boundary. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S28QaFin021DepositApiTest extends BookingRequestTestBase {

    @Autowired ObjectMapper json;
    @Autowired List<EventConsumer> consumers;

    private record Paid(Clinic c, byte[] secret, UUID appointmentId, Instant start, UUID advanceId) {
    }

    private long count(String sql, Object... args) {
        return su().queryForObject(sql, Long.class, args);
    }

    private ResponseEntity<Map> webhook(Clinic c, byte[] secret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(secret, body));
        return exchange("/v1/billing/gateway-webhooks/fake/" + c.tenant().id(), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> putDeposit(String token, Map<String, Object> body) {
        return exchange("/v1/setup/policies/booking_deposit", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private void deliver(Clinic c, DomainEventType type, Map<String, Object> data) {
        EventConsumer dep = consumers.stream().filter(x -> x.group().equals("billing-deposits")).findFirst().orElseThrow();
        dep.handle(new EventConsumer.Event("ev:in:x", "1-0", UUID.randomUUID().toString(), type.type(), c.tenant().id(), null, 1, json.valueToTree(data)));
    }

    private Clinic depositClinic(String appliesTo) {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", true, "amount", 200, "appliesTo", appliesTo)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/setup/policies/cancellation_window_hours", HttpMethod.PATCH, authedJsonBody(c.staffToken(), Map.of("value", "24")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return c;
    }

    private Paid pay(Clinic c, byte[] secret, ResponseEntity<Map> booked) {
        String intent = (String) ((Map) booked.getBody().get("deposit")).get("intentId");
        String cap = FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + intent.replace("-", ""), 20000);
        assertThat(webhook(c, secret, cap).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the gateway re-sends the capture under a new event id: still one advance
        webhook(c, secret, FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + intent.replace("-", ""), 20000));
        UUID appt = UUID.fromString((String) booked.getBody().get("appointmentId"));
        assertThat(count("SELECT count(*) FROM patient_advances WHERE tenant_id = ? AND appointment_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        UUID adv = su().queryForObject("SELECT id FROM patient_advances WHERE tenant_id = ? AND appointment_id = ?", UUID.class, c.tenant().id(), appt);
        Instant start = su().queryForObject("SELECT start_time FROM appointments WHERE id = ?", java.sql.Timestamp.class, appt).toInstant();
        return new Paid(c, secret, appt, start, adv);
    }

    private Paid paidDeposit() {
        Clinic c = depositClinic("all");
        byte[] secret = FakePaymentGateway.connect(c.tenant().id());
        return pay(c, secret, route(c, c.refA(), c.slot(), Map.of()));
    }

    private Map<String, Object> cancelData(Clinic c, UUID appointmentId, Instant start, Instant cancelledAt, String reasonCode) {
        Map<String, Object> d = new HashMap<>(Map.of("appointmentId", appointmentId.toString(), "doctorId", c.doctorId().toString(),
                "startTime", start.toString(), "status", "cancelled", "by", "patient", "reasonCode", reasonCode));
        d.put("cancelledAt", cancelledAt.toString());
        return d;
    }

    private Map<String, Object> noShow(Clinic c, UUID appointmentId) {
        return Map.of("appointmentId", appointmentId.toString(), "doctorId", c.doctorId().toString(), "markedBy", c.doctorId().toString());
    }

    private String advanceStatus(UUID id) {
        return su().queryForObject("SELECT status FROM patient_advances WHERE id = ?", String.class, id);
    }

    private long refunds(UUID advanceId) {
        return count("SELECT count(*) FROM gateway_refunds WHERE advance_id = ?", advanceId);
    }

    /** One checkout for the patient so they count as "billed here". */
    private void billOnce(Clinic c, UUID patient) {
        su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'CONS', 'Consultation', 'Consultation', 500, 0) "
                + "ON CONFLICT DO NOTHING", c.tenant().id());
        String entry = (String) post("/v1/queue/check-in", c.staffToken(), Map.of("patientId", patient.toString(), "doctorId", c.doctorId().toString())).getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(c.staffToken(), Map.of("status", s)), Map.class);
        }
        assertThat(post("/v1/billing/checkout/" + entry, c.staffToken(), Map.of("lineItems", List.of(Map.of("chargeCode", "CONS", "quantity", 1))))
                .getStatusCode().is2xxSuccessful()).isTrue();
    }

    // appliesTo 'new': a patient already billed here is not asked; a new patient is; 'all' asks everyone. The order is created outside a tx.
    @Test
    void appliesToNewSkipsBilledPatientsAndAllAsksEveryone() {
        Clinic c = depositClinic("new");
        FakePaymentGateway.connect(c.tenant().id());
        billOnce(c, c.patientA());
        ResponseEntity<Map> a = route(c, c.refA(), c.slot(2), Map.of());
        assertThat(a.getBody()).containsEntry("status", "CONFIRMED").doesNotContainKey("deposit");
        FakePaymentGateway.orderCalledInTx = null;
        ResponseEntity<Map> b = route(c, c.refB(), c.slot(4), Map.of());
        assertThat(b.getBody()).containsEntry("status", "CONFIRMED").containsKey("deposit");
        assertThat(FakePaymentGateway.orderCalledInTx).as("deposit order created outside a DB transaction").isFalse();
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.deposit_requested'", c.tenant().id())).isEqualTo(1);

        assertThat(putDeposit(c.staffToken(), Map.of("enabled", true, "amount", 200, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(route(c, c.refA(), c.slot(6), Map.of()).getBody()).containsKey("deposit");
    }

    // AC3: explicitly off (with an amount) and on-without-a-gateway both request nothing and never break the booking
    @Test
    void offOrNoGatewayRequestsNothingAndTheBookingStands() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", false, "amount", 200, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.OK);
        FakePaymentGateway.connect(c.tenant().id());
        assertThat(route(c, c.refA(), c.slot(), Map.of()).getBody()).containsEntry("status", "CONFIRMED").doesNotContainKey("deposit");

        Clinic d = depositClinic("all"); // on, but no gateway connected
        assertThat(route(d, d.refA(), d.slot(), Map.of()).getBody()).containsEntry("status", "CONFIRMED").doesNotContainKey("deposit");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE tenant_id IN (?, ?) AND purpose = 'deposit'", c.tenant().id(), d.tenant().id())).isZero();
    }

    // policy: validation is 422, not 500; setup:edit without Owner and no setup:edit at all are 403; each change audited
    @Test
    void depositPolicyValidationAndAccess() {
        Clinic c = clinic();
        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("enabled", true, "amount", -1, "appliesTo", "all"),
                Map.of("enabled", true, "amount", 1_000_001, "appliesTo", "all"),
                Map.of("enabled", true, "amount", 200, "appliesTo", "everyone"),
                Map.of("amount", 200, "appliesTo", "all"))) {
            ResponseEntity<Map> r = putDeposit(c.staffToken(), bad);
            assertThat(r.getStatusCode().is4xxClientError()).as(bad + " -> " + r.getStatusCode()).isTrue();
        }
        UUID billingOnly = seedRole(c.tenant().id(), "QaBilling", false, fullGrant("billing"));
        String b = loginAndGetAccessToken(seedStaff(c.tenant(), billingOnly, "qb" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(putDeposit(b, Map.of("enabled", true, "amount", 200, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID setup = seedRole(c.tenant().id(), "QaSetup", false, fullGrant("setup"));
        String s = loginAndGetAccessToken(seedStaff(c.tenant(), setup, "qs" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(putDeposit(s, Map.of("enabled", true, "amount", 200, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count("SELECT count(*) FROM clinic_policies WHERE tenant_id = ? AND policy_key LIKE 'booking_deposit%'", c.tenant().id())).isZero();
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", true, "amount", 150.5, "appliesTo", "new")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", false, "amount", 0, "appliesTo", "new")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'setup.booking_deposit_changed'", c.tenant().id())).isEqualTo(2);
    }

    // window edges: exactly 24 h before refunds; 23 h 59 m keeps it held; clinic-initiated moves keep it held
    @Test
    void cancelWindowEdges() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(24 * 3600 - 60), "illness"));
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(30 * 3600), "clinic_initiated"));
        assertThat(refunds(p.advanceId())).isZero();
        assertThat(advanceStatus(p.advanceId())).isEqualTo("held");
        FakePaymentGateway.refundCalledInTx = null;
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(24 * 3600), "illness"));
        assertThat(refunds(p.advanceId())).isEqualTo(1);
        assertThat(FakePaymentGateway.refundCalledInTx).as("deposit refund called outside a DB transaction").isFalse();
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.deposit_refund_requested'", c.tenant().id())).isEqualTo(1);
    }

    // AC5 depth: the forfeit invoice is tax-inclusive (total 200, tax > 0), fully paid; a later timely cancel refunds nothing
    @Test
    void aForfeitIsATaxedPaidInvoiceAndIsNeverRefundedAfterwards() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        deliver(c, DomainEventType.APPOINTMENT_NO_SHOW, noShow(c, p.appointmentId()));
        UUID inv = su().queryForObject("SELECT forfeit_invoice_id FROM patient_advances WHERE id = ?", UUID.class, p.advanceId());
        Map row = su().queryForMap("SELECT total, tax, status FROM invoices WHERE id = ?", inv);
        assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("200");
        assertThat((BigDecimal) row.get("tax")).isPositive();
        assertThat(row.get("status")).isEqualTo("paid");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.deposit_forfeited'", c.tenant().id())).isEqualTo(1);
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(48 * 3600), "illness"));
        assertThat(refunds(p.advanceId())).isZero();
        assertThat(advanceStatus(p.advanceId())).isEqualTo("forfeited");
    }

    // a failed deposit refund leaves the advance held (engineer's shortcut) and a redelivered cancel can try again, once
    @Test
    void aFailedDepositRefundStaysHeldAndCanBeRetriedOnce() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        Map<String, Object> cancel = cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(30 * 3600), "illness");
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancel);
        String prov = su().queryForObject("SELECT provider_refund_id FROM gateway_refunds WHERE advance_id = ?", String.class, p.advanceId());
        webhook(c, p.secret(), FakePaymentGateway.refundEvent("rf" + UUID.randomUUID(), "refund.failed", prov, 20000, "UPI handle closed"));
        assertThat(advanceStatus(p.advanceId())).isEqualTo("held");
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancel);
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancel);
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE advance_id = ? AND status = 'processing'", p.advanceId())).isEqualTo(1);
        assertThat(refunds(p.advanceId())).isEqualTo(2);
    }

    // event + isolation: the deposit refund event has ids and amounts only; another clinic can neither read nor write advances
    @Test
    void depositEventHasNoPhiAndAdvancesAreTenantIsolated() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(30 * 3600), "illness"));
        String prov = su().queryForObject("SELECT provider_refund_id FROM gateway_refunds WHERE advance_id = ?", String.class, p.advanceId());
        webhook(c, p.secret(), FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", prov, 20000, null));
        List<Map<String, Object>> ev = events(c, DomainEventType.GATEWAY_REFUND_PROCESSED.type());
        assertThat(ev).hasSize(1);
        assertThat(Set.of("tenantId", "gatewayRefundId", "amountMinor", "source", "version")).containsAll(ev.get(0).keySet());
        assertThat(ev.get(0)).containsEntry("source", "deposit");
        assertThat(String.valueOf(ev.get(0))).doesNotContain("Asha", c.refA(), c.patientA().toString());

        SeededTenant other = seedTenant();
        assertThat(inTenantTx(other.id(), () -> jdbc.queryForObject("SELECT count(*) FROM patient_advances WHERE id = ?", Long.class, p.advanceId()))).isZero();
        String refused;
        try {
            inTenantTx(other.id(), () -> jdbc.update("INSERT INTO patient_advances (tenant_id, patient_id, source, amount_minor, currency) VALUES (?, ?, 'deposit', 100, 'INR')",
                    c.tenant().id(), c.patientA()));
            refused = "inserted";
        } catch (RuntimeException e) {
            refused = String.valueOf(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e).getMessage()); // Spring maps 42501 to BadSqlGrammarException
        }
        assertThat(refused).contains("row-level security");
    }

    // FIN-021-D1: a deposit whose refund is in flight is still 'held', so a checkout before the gateway confirms applies it too: the patient gets the money twice
    @Test
    @Disabled("FIN-021-D1 open") // High: double credit (refund in flight + applied at checkout)
    void aDepositBeingRefundedIsNotAlsoAppliedAtCheckout() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, p.appointmentId(), p.start(), p.start().minusSeconds(30 * 3600), "illness"));
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE advance_id = ? AND status = 'processing'", p.advanceId())).isEqualTo(1);
        billOnce(c, c.patientA()); // a walk-in visit while the UPI refund is still processing (gateways take days)
        assertThat(advanceStatus(p.advanceId())).as("advance with a refund in flight must not be applied").isEqualTo("held");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.advance_applied'", c.tenant().id())).isZero();
    }

    // FIN-021-D2: a rescheduled booking leaves the deposit on the old appointment id, so a timely cancel of the new appointment refunds nothing (AC4)
    @Test
    @Disabled("FIN-021-D2 open") // Medium: AC4 fails for rescheduled bookings
    void aTimelyCancelAfterARescheduleRefundsTheDeposit() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        ResponseEntity<Map> moved = post("/v1/appointments/" + p.appointmentId() + "/reschedule", c.staffToken(), Map.of("newStartTime", c.slot(8).toString()));
        assertThat(moved.getStatusCode().is2xxSuccessful()).as(String.valueOf(moved.getBody())).isTrue();
        UUID newId = UUID.fromString((String) moved.getBody().get("id"));
        assertThat(newId).isNotEqualTo(p.appointmentId());
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, cancelData(c, newId, c.slot(8), c.slot(8).minusSeconds(30 * 3600), "illness"));
        assertThat(refunds(p.advanceId())).as("deposit refunded after the rescheduled appointment was cancelled in time").isEqualTo(1);
    }

    // FIN-021-D2 (same root cause): a no-show on the rescheduled appointment does not forfeit the deposit (AC5)
    @Test
    @Disabled("FIN-021-D2 open") // Medium: AC5 fails for rescheduled bookings
    void aNoShowAfterARescheduleForfeitsTheDeposit() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        ResponseEntity<Map> moved = post("/v1/appointments/" + p.appointmentId() + "/reschedule", c.staffToken(), Map.of("newStartTime", c.slot(8).toString()));
        UUID newId = UUID.fromString((String) moved.getBody().get("id"));
        deliver(c, DomainEventType.APPOINTMENT_NO_SHOW, noShow(c, newId));
        assertThat(advanceStatus(p.advanceId())).isEqualTo("forfeited");
    }
}
