package com.nabd.hms.queue;

import com.nabd.hms.billing.FakePaymentGateway;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.shared.events.consumer.EventConsumer;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-021: the optional booking deposit. Off by default; when on, a paid deposit is a held advance that is refunded, forfeited or applied. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin021DepositApiTest extends BookingRequestTestBase {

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

    private EventConsumer depositConsumer() {
        return consumers.stream().filter(x -> x.group().equals("billing-deposits")).findFirst().orElseThrow();
    }

    /** Delivers one event the way the OPS-017 stream does (VALKEY_SET: no transaction around handle). */
    private void deliver(Clinic c, DomainEventType type, Map<String, Object> data) {
        depositConsumer().handle(new EventConsumer.Event("ev:in:x", "1-0", UUID.randomUUID().toString(), type.type(), c.tenant().id(), null, 1,
                json.valueToTree(data)));
    }

    /** Deposits on at INR 200, a WhatsApp booking confirmed with a deposit link, and the link paid at the fake gateway. */
    private Paid paidDeposit() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", true, "amount", 200, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/setup/policies/cancellation_window_hours", HttpMethod.PATCH, authedJsonBody(c.staffToken(), Map.of("value", "24")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        byte[] secret = FakePaymentGateway.connect(c.tenant().id());
        ResponseEntity<Map> r = route(c, c.refA(), c.slot(), Map.of());
        assertThat(r.getBody()).containsEntry("status", "CONFIRMED");
        Map dep = (Map) r.getBody().get("deposit");
        assertThat(dep).as("deposit link offered").isNotNull();
        assertThat(((Number) dep.get("amountMinor")).longValue()).isEqualTo(20000L);
        assertThat(dep.get("currency")).isEqualTo("INR");
        assertThat((String) dep.get("url")).isNotBlank();
        String intent = (String) dep.get("intentId");
        assertThat(webhook(c, secret, FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + intent.replace("-", ""), 20000))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID appt = UUID.fromString((String) r.getBody().get("appointmentId"));
        Map adv = su().queryForMap("SELECT id, status, amount_minor, patient_id FROM patient_advances WHERE tenant_id = ? AND appointment_id = ?", c.tenant().id(), appt);
        assertThat(adv.get("status")).isEqualTo("held");
        assertThat(((Number) adv.get("amount_minor")).longValue()).isEqualTo(20000L);
        assertThat(adv.get("patient_id")).isEqualTo(c.patientA());
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.deposit_paid' AND entity_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        return new Paid(c, secret, appt, c.slot(), (UUID) adv.get("id"));
    }

    private Map<String, Object> cancelData(Paid p, Instant cancelledAt) {
        Map<String, Object> d = new HashMap<>(Map.of("appointmentId", p.appointmentId().toString(), "doctorId", p.c().doctorId().toString(),
                "startTime", p.start().toString(), "status", "cancelled", "by", "staff", "reasonCode", "illness"));
        d.put("cancelledAt", cancelledAt.toString());
        return d;
    }

    private String advanceStatus(Paid p) {
        return su().queryForObject("SELECT status FROM patient_advances WHERE id = ?", String.class, p.advanceId());
    }

    // AC3: deposits off (the default) never ask for a deposit, even with a gateway connected
    @Test
    void depositsOffNeverRequestADeposit() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        FakePaymentGateway.connect(c.tenant().id());
        ResponseEntity<Map> r = route(c, c.refA(), c.slot(), Map.of());
        assertThat(r.getBody()).containsEntry("status", "CONFIRMED").doesNotContainKey("deposit");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE tenant_id = ? AND purpose = 'deposit'", c.tenant().id())).isZero();
    }

    // authz: setup:edit is not enough, the policy is the Owner's; a bad amount is 422
    @Test
    void onlyTheOwnerSetsTheDepositPolicy() {
        Clinic c = clinic();
        UUID role = seedRole(c.tenant().id(), "SetupMgr", false, fullGrant("setup"));
        String mgr = loginAndGetAccessToken(seedStaff(c.tenant(), role, "sm" + UUID.randomUUID() + "@a.com", phone(), false));
        ResponseEntity<Map> r = putDeposit(mgr, Map.of("enabled", true, "amount", 200, "appliesTo", "all"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(r.getBody())).contains("NOT_OWNER");
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", true, "amount", 0, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(putDeposit(c.staffToken(), Map.of("enabled", true, "amount", 200, "appliesTo", "all")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'setup.booking_deposit_changed'", c.tenant().id())).isEqualTo(1);
    }

    // AC4: INR 200, cancelled 30 h before with a 24 h window: refunded to source, WhatsApp asked for, event published; a repeat does nothing
    @Test
    void aTimelyCancelRefundsTheDepositAndTellsThePatient() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        su().update("DELETE FROM whatsapp_templates WHERE tenant_id = ? AND name = 'deposit_refunded'", c.tenant().id());
        su().update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'deposit_refunded', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, your booking deposit was refunded.', 1, 'approved')",
                c.tenant().id(), c.tenant().slug() + "_deposit_refunded");
        assertThat(post("/v1/appointments/" + p.appointmentId() + "/cancel", c.staffToken(), Map.of("reasonCode", "illness")).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> published = events(c, DomainEventType.APPOINTMENT_CANCELLED.type()).get(0);
        assertThat(published).containsKey("cancelledAt"); // the window is measured from it

        Map<String, Object> data = cancelData(p, p.start().minusSeconds(30 * 3600));
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, data);
        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, data); // duplicate cancel
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE tenant_id = ? AND advance_id = ?", c.tenant().id(), p.advanceId())).isEqualTo(1);
        Map gr = su().queryForMap("SELECT status, amount_minor, provider_refund_id FROM gateway_refunds WHERE advance_id = ?", p.advanceId());
        assertThat(gr.get("status")).isEqualTo("processing");
        assertThat(((Number) gr.get("amount_minor")).longValue()).isEqualTo(20000L);
        assertThat(advanceStatus(p)).isEqualTo("held"); // money has not moved yet

        String body = FakePaymentGateway.refundEvent("rp" + UUID.randomUUID(), "refund.processed", (String) gr.get("provider_refund_id"), 20000, null);
        assertThat(webhook(c, p.secret(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(webhook(c, p.secret(), body).getStatusCode()).isEqualTo(HttpStatus.OK); // duplicate webhook
        assertThat(advanceStatus(p)).isEqualTo("refunded");
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'deposit_refunded'", c.tenant().id())).isEqualTo(1);
        List<Map<String, Object>> done = events(c, DomainEventType.GATEWAY_REFUND_PROCESSED.type());
        assertThat(done).hasSize(1);
        assertThat(done.get(0)).containsEntry("source", "deposit");
        assertThat(String.valueOf(done.get(0))).doesNotContain("Asha"); // no PHI in the event
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.deposit_refunded' AND entity_id = ?", c.tenant().id(), p.advanceId())).isEqualTo(1);

        deliver(c, DomainEventType.APPOINTMENT_CANCELLED, data); // after the refund: nothing more
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE advance_id = ?", p.advanceId())).isEqualTo(1);
    }

    // a cancel inside the window keeps the deposit held (for the next checkout)
    @Test
    void aLateCancelKeepsTheDepositHeld() {
        Paid p = paidDeposit();
        deliver(p.c(), DomainEventType.APPOINTMENT_CANCELLED, cancelData(p, p.start().minusSeconds(10 * 3600)));
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE advance_id = ?", p.advanceId())).isZero();
        assertThat(advanceStatus(p)).isEqualTo("held");
    }

    // AC5: a no-show forfeits the deposit into a paid, taxed no-show fee invoice; a repeated event makes no second invoice
    @Test
    void aNoShowForfeitsTheDepositIntoANoShowFeeInvoice() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        Map<String, Object> data = Map.of("appointmentId", p.appointmentId().toString(), "doctorId", c.doctorId().toString(), "markedBy", c.doctorId().toString());
        deliver(c, DomainEventType.APPOINTMENT_NO_SHOW, data);
        deliver(c, DomainEventType.APPOINTMENT_NO_SHOW, data);
        assertThat(advanceStatus(p)).isEqualTo("forfeited");
        assertThat(count("SELECT count(*) FROM gateway_refunds WHERE advance_id = ?", p.advanceId())).isZero();
        UUID inv = su().queryForObject("SELECT forfeit_invoice_id FROM patient_advances WHERE id = ?", UUID.class, p.advanceId());
        assertThat(inv).isNotNull();
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ? AND patient_id = ?", c.tenant().id(), c.patientA())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM invoice_line_items WHERE invoice_id = ? AND charge_name = 'No-show fee'", inv)).isEqualTo(1);
        Map body = exchange("/v1/billing/invoices/" + inv, HttpMethod.GET, authed(c.staffToken()), Map.class).getBody();
        assertThat(new BigDecimal(body.get("paid").toString())).isEqualByComparingTo("200");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.deposit_forfeited' AND entity_id = ?", c.tenant().id(), p.advanceId())).isEqualTo(1);
    }

    // AC6: checkout applies the held deposit and shows what is left to pay; the advance is invisible to another clinic
    @Test
    void checkoutAppliesTheHeldDepositAndShowsTheRemainingBalance() {
        Paid p = paidDeposit();
        Clinic c = p.c();
        su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'CONS', 'Consultation', 'Consultation', 500, 0)",
                c.tenant().id());
        String entry = (String) post("/v1/queue/check-in", c.staffToken(), Map.of("patientId", c.patientA().toString(), "doctorId", c.doctorId().toString()))
                .getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(c.staffToken(), Map.of("status", s)), Map.class);
        }
        ResponseEntity<Map> out = post("/v1/billing/checkout/" + entry, c.staffToken(), Map.of("lineItems", List.of(Map.of("chargeCode", "CONS", "quantity", 1))));
        assertThat(out.getStatusCode().is2xxSuccessful()).as(String.valueOf(out.getBody())).isTrue();
        String inv = (String) out.getBody().get("id");
        Map body = exchange("/v1/billing/invoices/" + inv, HttpMethod.GET, authed(c.staffToken()), Map.class).getBody();
        assertThat(new BigDecimal(body.get("paid").toString())).isEqualByComparingTo("200");
        assertThat(new BigDecimal(body.get("balanceDue").toString())).isEqualByComparingTo("300");
        assertThat(advanceStatus(p)).isEqualTo("applied");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.advance_applied' AND entity_id = ?::uuid", c.tenant().id(), inv)).isEqualTo(1);

        SeededTenant other = seedTenant();
        assertThat(inTenantTx(other.id(), () -> jdbc.queryForObject("SELECT count(*) FROM patient_advances", Long.class))).isZero();
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM patient_advances", Long.class))).isEqualTo(1L);
    }
}
