package com.nabd.hms.queue;

import com.nabd.hms.billing.FakePaymentGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-058: prepaid video consultations booked on WhatsApp. Covers the five acceptance criteria and the payment-before-link rule. The hold
 * expiry is exercised by moving hold_expires_at into the past (the job reads the injected ClinicClock, so a real wait is not needed).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@Import(Cln058TeleconsultApiTest.Partner.class)
class Cln058TeleconsultApiTest extends BookingRequestTestBase {

    /** The video partner stand-in: a link only while PARTNER_ON (so both the partner and the no-partner paths are covered in one context). */
    static volatile boolean PARTNER_ON = true;

    @TestConfiguration
    static class Partner {
        @Bean
        TeleconsultVideo testVideo() {
            return (tenantId, appointmentId, startsAt) -> PARTNER_ON ? Optional.of("https://video.test/j/" + appointmentId) : Optional.empty();
        }
    }

    @Autowired TeleconsultHoldJob job;
    @Autowired com.nabd.hms.platform.entitlements.PlanEntitlements planEntitlements;

    private long count(String sql, Object... args) {
        return su().queryForObject(sql, Long.class, args);
    }

    private ResponseEntity<Map> put(String path, String token, Map<String, Object> body) {
        return exchange(path, HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> get(String path, String token) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> bookVideo(Clinic c, String ref, Instant slot) {
        return bookVideo(c, ref, slot, c.edgeToken());
    }

    private ResponseEntity<Map> bookVideo(Clinic c, String ref, Instant slot, String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange(c.base() + "/teleconsult/appointments", HttpMethod.POST,
                new HttpEntity<>(Map.of("patientRef", ref, "doctorId", c.doctorId().toString(), "startTime", slot.toString()), h), Map.class);
    }

    private ResponseEntity<Map> offers(Clinic c) {
        return get(c.base() + "/teleconsult/doctors", c.edgeToken());
    }

    private ResponseEntity<Map> webhook(Clinic c, byte[] secret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Razorpay-Signature", FakePaymentGateway.sign(secret, body));
        return exchange("/v1/billing/gateway-webhooks/fake/" + c.tenant().id(), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private void pay(Clinic c, byte[] secret, Map booked) {
        String intent = (String) booked.get("paymentLinkId");
        long minor = ((Number) booked.get("amountMinor")).longValue();
        assertThat(webhook(c, secret, FakePaymentGateway.event("cap" + UUID.randomUUID(), "payment.captured", "order_" + intent.replace("-", ""), minor))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** Owner token = the seeded doctor (full access, Owner role). Fee code TELE = INR 400, a 20-minute video visit, switch on with acknowledgement. */
    private byte[] enable(Clinic c) {
        return enable(c, true);
    }

    private byte[] enable(Clinic c, boolean connectGateway) {
        su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'TELE', 'Video consultation', 'Consultation', 400, 0)",
                c.tenant().id());
        assertThat(put("/v1/teleconsult/settings", c.staffToken(), Map.of("enabled", true, "acknowledged", true)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/v1/doctors/" + c.doctorId() + "/teleconsult", c.staffToken(),
                Map.of("enabled", true, "feeChargeCode", "TELE", "slotMinutes", 20)).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String key : List.of("teleconsult_confirmed:2", "teleconsult_join:2", "teleconsult_hold_expired:0")) {
            String[] k = key.split(":");
            su().update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                    + "VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', 'Test body', ?, 'approved')", c.tenant().id(), k[0], c.tenant().slug() + "_" + k[0], Integer.parseInt(k[1]));
        }
        return connectGateway ? FakePaymentGateway.connect(c.tenant().id()) : null;
    }

    // AC1: teleconsult off (the default): no video option, and a direct booking attempt is refused
    @Test
    void offByDefaultNoVideoOptionAndNoBooking() {
        Clinic c = clinic();
        assertThat((List) offers(c).getBody().get("items")).isEmpty();
        Map<String, Object> view = get("/v1/teleconsult/settings", c.staffToken()).getBody();
        assertThat(view).containsEntry("enabled", false);
        ResponseEntity<Map> r = bookVideo(c, c.refA(), c.slot());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody())).contains("TELECONSULT_NOT_OFFERED");
        assertThat(count("SELECT count(*) FROM appointments WHERE tenant_id = ?", c.tenant().id())).isZero();
        // switched on at the clinic but no doctor enabled: still nothing offered
        assertThat(put("/v1/teleconsult/settings", c.staffToken(), Map.of("enabled", true, "acknowledged", true)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) offers(c).getBody().get("items")).isEmpty();
    }

    // owner acknowledgement is required, audited and Owner-only; the doctor fee is validated against the price list; the PUT is idempotent
    @Test
    void ownerAcknowledgesObligationsAndTheDoctorFeeIsValidated() {
        Clinic c = clinic();
        ResponseEntity<Map> noAck = put("/v1/teleconsult/settings", c.staffToken(), Map.of("enabled", true, "acknowledged", false));
        assertThat(noAck.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(noAck.getBody())).contains("ACK_REQUIRED");
        UUID role = seedRole(c.tenant().id(), "SetupMgr", false, fullGrant("setup"));
        String mgr = loginAndGetAccessToken(seedStaff(c.tenant(), role, "tm" + UUID.randomUUID() + "@a.com", phone(), false));
        ResponseEntity<Map> notOwner = put("/v1/teleconsult/settings", mgr, Map.of("enabled", true, "acknowledged", true));
        assertThat(notOwner.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(notOwner.getBody())).contains("NOT_OWNER");
        assertThat(put("/v1/teleconsult/settings", c.staffToken(), Map.of("enabled", true, "acknowledged", true)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'teleconsult.clinic_switch_changed'", c.tenant().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT ack_version FROM tenant_teleconsult_settings WHERE tenant_id = ?", String.class, c.tenant().id())).isNotBlank();

        // fee code must be an active price-list item; duration 5-120
        assertThat(put("/v1/doctors/" + c.doctorId() + "/teleconsult", c.staffToken(), Map.of("enabled", true, "feeChargeCode", "NOPE", "slotMinutes", 20))
                .getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        su().update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'TELE', 'Video consultation', 'Consultation', 400, 0)", c.tenant().id());
        assertThat(put("/v1/doctors/" + c.doctorId() + "/teleconsult", c.staffToken(), Map.of("enabled", true, "feeChargeCode", "TELE", "slotMinutes", 3))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map body = Map.of("enabled", true, "feeChargeCode", "TELE", "slotMinutes", 20);
        assertThat(put("/v1/doctors/" + c.doctorId() + "/teleconsult", c.staffToken(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/v1/doctors/" + c.doctorId() + "/teleconsult", c.staffToken(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM doctor_teleconsult_settings WHERE tenant_id = ?", c.tenant().id())).isEqualTo(1);
        assertThat(put("/v1/doctors/" + UUID.randomUUID() + "/teleconsult", c.staffToken(), body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // the offer carries the fee in minor units
        List<Map> items = (List<Map>) offers(c).getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(((Number) items.get(0).get("feeMinor")).longValue()).isEqualTo(40000L);
        assertThat(items.get(0)).containsEntry("slotMinutes", 20).containsEntry("currency", "INR");
    }

    // the module is a plan entitlement: a clinic whose plan lacks it cannot configure it, and is offered nothing
    @Test
    void aClinicWithoutTheModuleCannotConfigureIt() {
        Clinic c = clinic();
        su().update("INSERT INTO master.tenant_feature_overrides (tenant_id, feature_code, state, reason) VALUES (?, 'teleconsult', 'off', 'test: plan lacks video')", c.tenant().id());
        planEntitlements.evict(c.tenant().id()); // the 60 s snapshot was filled while the clinic was seeded
        ResponseEntity<Map> r = put("/v1/teleconsult/settings", c.staffToken(), Map.of("enabled", true, "acknowledged", true));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(r.getBody())).contains("MODULE_NOT_IN_PLAN");
        assertThat((List) offers(c).getBody().get("items")).isEmpty();
    }

    // AC2 + AC3 + payment-before-link: hold 15 min with a payment link; no link until paid; paid -> teleconsult class, confirmation, link 10 min before
    @Test
    void holdThenPayBooksTheVisitAndTheLinkComesOnlyAfterPayment() {
        PARTNER_ON = true;
        Clinic c = clinic();
        byte[] secret = enable(c);
        Instant before = Instant.now();
        ResponseEntity<Map> r = bookVideo(c, c.refA(), c.slot());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map booked = r.getBody();
        UUID appt = UUID.fromString((String) booked.get("appointmentId"));
        assertThat(((Number) booked.get("amountMinor")).longValue()).isEqualTo(40000L);
        assertThat(booked.get("currency")).isEqualTo("INR");
        assertThat((String) booked.get("paymentUrl")).isNotBlank();
        Instant until = Instant.parse((String) booked.get("holdExpiresAt"));
        assertThat(Duration.between(before, until)).isBetween(Duration.ofMinutes(14), Duration.ofMinutes(16));
        Map row = su().queryForMap("SELECT class, status, hold_expires_at, end_time, start_time FROM appointments WHERE id = ?", appt);
        assertThat(row.get("class")).isEqualTo("teleconsult");
        assertThat(row.get("hold_expires_at")).isNotNull();
        assertThat(Duration.between(((java.sql.Timestamp) row.get("start_time")).toInstant(), ((java.sql.Timestamp) row.get("end_time")).toInstant())).isEqualTo(Duration.ofMinutes(20));
        assertThat(su().queryForObject("SELECT state FROM teleconsult_visits WHERE appointment_id = ?", String.class, appt)).isEqualTo("held");
        assertThat(((Map) get("/v1/appointments/" + appt, c.staffToken()).getBody())).containsEntry("visitClass", "teleconsult").containsKey("holdExpiresAt");

        // unpaid: the sweep must not request the confirmation or the joining link
        job.runOnce();
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose IN ('teleconsult_join','teleconsult_confirmed')", c.tenant().id())).isZero();

        pay(c, secret, booked);
        Map after = su().queryForMap("SELECT class, status, hold_expires_at FROM appointments WHERE id = ?", appt);
        assertThat(after.get("hold_expires_at")).isNull();
        assertThat(after.get("status")).isEqualTo("scheduled");
        assertThat(su().queryForObject("SELECT state FROM teleconsult_visits WHERE appointment_id = ?", String.class, appt)).isEqualTo("paid");
        assertThat(su().queryForObject("SELECT status FROM patient_advances WHERE appointment_id = ?", String.class, appt)).isEqualTo("held");

        job.runOnce();
        job.runOnce(); // a second pass sends nothing more
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_confirmed' AND subject_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_join' AND subject_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        Map join = su().queryForMap("SELECT not_before FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_join' AND subject_id = ?", c.tenant().id(), appt);
        assertThat(((java.sql.Timestamp) join.get("not_before")).toInstant()).isEqualTo(c.slot().minus(Duration.ofMinutes(10)));
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'teleconsult.paid' AND entity_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        // no patient name or video link travels in the audit or events
        assertThat(String.valueOf(su().queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action LIKE 'teleconsult.%'", String.class, c.tenant().id()))).doesNotContain("Asha").doesNotContain("video.test");
    }

    // payment without a video partner: confirmed, no link requested, the gap is audited
    @Test
    void withoutAVideoPartnerTheVisitIsConfirmedAndNoLinkIsRequested() {
        PARTNER_ON = false;
        try {
            Clinic c = clinic();
            byte[] secret = enable(c);
            Map booked = bookVideo(c, c.refA(), c.slot()).getBody();
            UUID appt = UUID.fromString((String) booked.get("appointmentId"));
            pay(c, secret, booked);
            job.runOnce();
            assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_confirmed'", c.tenant().id())).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_join'", c.tenant().id())).isZero();
            assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'teleconsult.join_link_unavailable' AND entity_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        } finally {
            PARTNER_ON = true;
        }
    }

    // AC4: no payment within 15 minutes -> the slot is released, free to book again, and the patient is told; a late payment cannot revive it
    @Test
    void anExpiredHoldReleasesTheSlotAndTellsThePatient() {
        Clinic c = clinic();
        byte[] secret = enable(c);
        Map booked = bookVideo(c, c.refA(), c.slot()).getBody();
        UUID appt = UUID.fromString((String) booked.get("appointmentId"));
        assertThat(bookVideo(c, c.refB(), c.slot()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // held: taken
        job.runOnce();
        assertThat(statusOf(appt)).isEqualTo("scheduled"); // not yet due

        su().update("UPDATE appointments SET hold_expires_at = now() - interval '1 minute' WHERE id = ?", appt);
        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        assertThat(statusOf(appt)).isEqualTo("cancelled");
        assertThat(su().queryForObject("SELECT state FROM teleconsult_visits WHERE appointment_id = ?", String.class, appt)).isEqualTo("expired");
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_hold_expired' AND subject_id = ?", c.tenant().id(), appt)).isEqualTo(1);
        job.runOnce();
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'teleconsult_hold_expired'", c.tenant().id())).isEqualTo(1);
        assertThat(bookVideo(c, c.refB(), c.slot()).getStatusCode()).isEqualTo(HttpStatus.CREATED); // the slot is free again

        pay(c, secret, booked); // too late
        assertThat(su().queryForObject("SELECT state FROM teleconsult_visits WHERE appointment_id = ?", String.class, appt)).isEqualTo("expired");
        assertThat(statusOf(appt)).isEqualTo("cancelled");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'teleconsult.paid_after_release' AND entity_id = ?", c.tenant().id(), appt)).isEqualTo(1);
    }

    // a paid visit is never released by the sweep, even when hold_expires_at is in the past
    @Test
    void aPaidVisitIsNotReleasedByTheSweep() {
        Clinic c = clinic();
        byte[] secret = enable(c);
        Map booked = bookVideo(c, c.refA(), c.slot()).getBody();
        UUID appt = UUID.fromString((String) booked.get("appointmentId"));
        pay(c, secret, booked);
        su().update("UPDATE appointments SET hold_expires_at = now() - interval '1 hour' WHERE id = ?", appt); // would be due if still held
        job.runOnce();
        assertThat(statusOf(appt)).isEqualTo("scheduled");
        assertThat(su().queryForObject("SELECT state FROM teleconsult_visits WHERE appointment_id = ?", String.class, appt)).isEqualTo("paid");
    }

    // no gateway: the hold is released at once instead of leaving the patient on a slot nobody can pay for
    @Test
    void withoutAPaymentGatewayTheHoldIsReleasedAtOnce() {
        Clinic c = clinic();
        enable(c, false);
        ResponseEntity<Map> r = bookVideo(c, c.refA(), c.slot());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody())).contains("GATEWAY_NOT_CONNECTED");
        assertThat(count("SELECT count(*) FROM appointments WHERE tenant_id = ? AND status = 'scheduled'", c.tenant().id())).isZero();
    }

    // AC5: the visit becomes a queue entry of class teleconsult, so the doctor's day and ETA list it like any visit
    @Test
    void checkInOfAPaidVideoVisitCreatesAQueueEntryOfClassTeleconsult() {
        Clinic c = clinic();
        byte[] secret = enable(c);
        Map booked = bookVideo(c, c.refA(), c.slot()).getBody();
        UUID appt = UUID.fromString((String) booked.get("appointmentId"));
        pay(c, secret, booked);
        su().update("UPDATE appointments SET start_time = now(), end_time = now() + interval '20 minutes' WHERE id = ?", appt); // today (now, not +30 min: that crosses UTC midnight late in the day), for the check-in date rule
        ResponseEntity<Map> in = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of("patientId", c.patientA().toString(),
                "doctorId", c.doctorId().toString(), "appointmentId", appt.toString())), Map.class);
        assertThat(in.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT class FROM queue_entries WHERE tenant_id = ? AND appointment_id = ?", String.class, c.tenant().id(), appt)).isEqualTo("teleconsult");
        assertThat(in.getBody()).containsEntry("encounterClass", "teleconsult");
    }

    // tenancy: another clinic sees none of this, and a service identity of one clinic cannot act for another
    @Test
    void anotherClinicSeesNothingAndCannotBeReachedWithForeignIdentity() {
        Clinic a = clinic();
        byte[] secret = enable(a);
        Map booked = bookVideo(a, a.refA(), a.slot()).getBody();
        pay(a, secret, booked);
        Clinic b = clinic();
        assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM teleconsult_visits", Long.class))).isZero();
        assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM doctor_teleconsult_settings", Long.class))).isZero();
        assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM tenant_teleconsult_settings", Long.class))).isZero();
        assertThat(((Map) get("/v1/teleconsult/settings", b.staffToken()).getBody())).containsEntry("enabled", false);
        assertThat((List) offers(b).getBody().get("items")).isEmpty();
        assertThat(get(b.base() + "/teleconsult/doctors", a.edgeToken()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(bookVideo(b, b.refA(), b.slot(), a.edgeToken()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
