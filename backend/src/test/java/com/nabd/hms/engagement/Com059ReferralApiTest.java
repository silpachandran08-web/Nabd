package com.nabd.hms.engagement;

import com.nabd.hms.billing.ReferralRewardJob;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-059: a patient's referral code, the attribution of a friend, self-referral / staff / existing-patient refusals, the paid-first-visit reward through billing
 * (a held clinic credit applied at the next checkout), the monthly cap, the KSA default-off with the permit note, no cash type, tenant isolation.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
class Com059ReferralApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 3_000_000));

    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;
    @Autowired ReferralProgramService service;
    @Autowired ReferralRewardJob job;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, SeededStaff owner, String token, String ownerPhone) {
    }

    private String phone() {
        return "+91971" + String.format("%07d", 1_000_000 + SEQ.getAndIncrement());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String ph = phone();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "ref" + t.id() + "@a.com", ph, false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner), ph);
    }

    /** A Saudi clinic: the region cannot change after insert (NB-002), so it is inserted as SA (same as seedTenant otherwise). */
    private Clinic ksaClinic() {
        UUID id = UUID.randomUUID();
        String slug = "k" + id.toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,'SA','active','UTC','live',false,0)", id, slug, "Test KSA " + slug);
        inTenantTx(id, () -> jdbc.update("INSERT INTO departments (tenant_id, name, is_default) VALUES (?,'General',true)", id));
        SeededTenant t = tenantHandle(id, slug);
        String ph = phone();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(id), "ksa" + id + "@a.com", ph, false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner), ph);
    }

    private UUID patient(Clinic c, String phone, UUID guardian) {
        UUID tid = c.t().id();
        return inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender, guardian_id) VALUES (?,?,?,'1990-01-01','other',?) RETURNING id",
                UUID.class, tid, "Ref Patient " + SEQ.incrementAndGet(), phone, guardian));
    }

    private UUID patient(Clinic c) {
        return patient(c, phone(), null);
    }

    private String ref(Clinic c, UUID patient) {
        return inTenantTx(c.t().id(), () -> refs.refFor(patient));
    }

    private Map<String, Object> program(boolean enabled, String type, Long amount, Integer cap) {
        Map<String, Object> b = new HashMap<>();
        b.put("enabled", enabled);
        b.put("rewardType", type);
        b.put("amountMinor", amount);
        b.put("monthlyCap", cap);
        b.put("expiryDays", 90);
        return b;
    }

    private ResponseEntity<Map> put(Clinic c, Map<String, Object> body) {
        return exchange("/v1/setup/referral-program", HttpMethod.PUT, authedJsonBody(c.token(), body), Map.class);
    }

    private void on(Clinic c, long amount, int cap) {
        ResponseEntity<Map> r = put(c, program(true, "wallet_credit", amount, cap));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
    }

    private HttpHeaders internal(Clinic c) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(InternalTestTokens.mint(encoder, "patient-access-edge", c.t().id()));
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private ResponseEntity<Map> code(Clinic c, String patientRef) {
        return exchange("/internal/v1/patients/" + patientRef + "/referral-code?tenantId=" + c.t().id(), HttpMethod.GET, new HttpEntity<>(internal(c)), Map.class);
    }

    private ResponseEntity<Map> attribute(Clinic c, String code, String newRef) {
        HttpHeaders h = internal(c);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange("/internal/v1/referrals/attributions", HttpMethod.POST,
                new HttpEntity<>(Map.of("tenantId", c.t().id().toString(), "code", code, "newPatientRef", newRef), h), Map.class);
    }

    private String codeOf(Clinic c, UUID referrer) {
        ResponseEntity<Map> r = code(c, ref(c, referrer));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return (String) r.getBody().get("code");
    }

    /** The friend's first visit: a completed queue entry, the clinic told (visit.completed listener) and an invoice of the given status. */
    private UUID firstVisit(Clinic c, UUID friend, String invoiceStatus) {
        UUID tid = c.t().id();
        UUID entry = inTenantTx(tid, () -> jdbc.queryForObject("INSERT INTO queue_entries (tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE,?,'completed') RETURNING id",
                UUID.class, tid, friend, c.owner().id(), tid, 1 + (int) (Math.random() * 1_000_000)));
        su.update("INSERT INTO invoices (tenant_id, queue_entry_id, patient_id, doctor_id, subtotal, tax, total, paid, status, created_by) VALUES (?,?,?,?,100,0,100,?,?,?)",
                tid, entry, friend, c.owner().id(), "paid".equals(invoiceStatus) ? 100 : 0, invoiceStatus, c.owner().id());
        inTenantTx(tid, () -> service.onVisitCompleted(entry));
        return entry;
    }

    private String status(Clinic c, UUID friend) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT status FROM referral_attributions WHERE referred_patient_id = ?", String.class, friend));
    }

    @Test
    void t01_noCashRewardTypeCanBeSaved() {
        Clinic c = clinic();
        for (String bad : new String[]{"cash", "payout", "bank_transfer", "CASH "}) {
            ResponseEntity<Map> r = put(c, program(true, bad, 5000L, 5));
            assertThat(r.getStatusCode()).as(bad).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(r.getBody().get("code")).isEqualTo("CASH_NOT_ALLOWED");
        }
        ResponseEntity<Map> ok = put(c, program(true, "wallet_credit", 20000L, 5));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<String>) ok.getBody().get("rewardTypes")).containsExactly("discount", "addon", "wallet_credit");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT referral_reward_type FROM engagement_settings", String.class))).isEqualTo("wallet_credit");
        // the database refuses it too, whatever the API says
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> su.update("UPDATE engagement_settings SET referral_reward_type = 'cash' WHERE tenant_id = ?", c.t().id()));
        assertThat(put(c, program(true, "addon", null, 5)).getBody().get("code")).isEqualTo("REWARD_VALUE_REQUIRED");
        assertThat(put(c, program(true, "addon", null, 5)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(put(c, program(true, "discount", 100L, 51)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void t02_settingsNeedSetupPermissions() {
        Clinic c = clinic();
        assertThat(exchange("/v1/setup/referral-program", HttpMethod.GET, authed(c.token()), Map.class).getBody()).containsEntry("enabled", false).containsEntry("advertisingPermitRequired", false);
        SeededTenant other = seedTenant();
        assertThat(exchange("/v1/setup/referral-program", HttpMethod.PUT, new HttpEntity<>(program(true, "discount", 1L, 5), new HttpHeaders()), Map.class).getStatusCode().value()).isEqualTo(401);
        assertThat(exchange("/v1/setup/referral-program", HttpMethod.GET, authed(loginAndGetAccessToken(seedStaff(other, seedFullAccessRole(other.id()), "o" + other.id() + "@a.com", phone(), false))), Map.class)
                .getBody()).containsEntry("enabled", false);
    }

    @Test
    void t03_ksaIsOffByDefaultAndNeedsThePermitAcknowledgement() {
        Clinic c = ksaClinic();
        Map s = exchange("/v1/setup/referral-program", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(s).containsEntry("enabled", false).containsEntry("advertisingPermitRequired", true);
        assertThat(code(c, ref(c, patient(c))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN); // programme off
        ResponseEntity<Map> refused = put(c, program(true, "wallet_credit", 10000L, 5));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(refused.getBody().get("code")).isEqualTo("ADVERTISING_PERMIT_REQUIRED");
        Map<String, Object> body = program(true, "wallet_credit", 10000L, 5);
        body.put("advertisingPermitAcknowledged", true);
        ResponseEntity<Map> ok = put(c, body);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("advertisingPermitAcknowledgedAt")).isNotNull();
        assertThat(ok.getBody()).containsEntry("enabled", true);
    }

    @Test
    void t04_theCodeIsStablePerPatientAndGivesAWhatsAppLink() {
        Clinic c = clinic();
        UUID p = patient(c);
        String r = ref(c, p);
        assertThat(code(c, r).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN); // programme off: PROGRAMME_OFF
        assertThat(code(c, r).getBody().get("code")).isEqualTo("PROGRAMME_OFF");
        on(c, 20000, 5);
        ResponseEntity<Map> a = code(c, r);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
        String code = (String) a.getBody().get("code");
        assertThat(code).matches("[A-Z2-9]{7}");
        assertThat(a.getBody().get("link")).isNull(); // no clinic WhatsApp number yet
        su.update("UPDATE tenants SET whatsapp_number = '+91 98765 43210' WHERE id = ?", c.t().id());
        ResponseEntity<Map> b = code(c, r);
        assertThat(b.getBody().get("code")).isEqualTo(code);
        assertThat(b.getBody().get("link")).isEqualTo("https://wa.me/919876543210?text=REF-" + code);
        assertThat(codeOf(c, patient(c))).isNotEqualTo(code);
        // another clinic's identity cannot ask for this clinic's patient
        Clinic other = clinic();
        HttpHeaders h = internal(other);
        assertThat(exchange("/internal/v1/patients/" + r + "/referral-code?tenantId=" + c.t().id(), HttpMethod.GET, new HttpEntity<>(h), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(code(other, r).getStatusCode()).isIn(HttpStatus.NOT_FOUND, HttpStatus.FORBIDDEN);
    }

    @Test
    void t05_attributionIsIdempotentAndRefusesSelfFamilyStaffAndExistingPatients() {
        Clinic c = clinic();
        on(c, 20000, 5);
        String ph = phone();
        UUID referrer = patient(c, ph, null);
        String code = codeOf(c, referrer);
        UUID friend = patient(c);
        ResponseEntity<Map> a = attribute(c, code.toLowerCase(), ref(c, friend));
        assertThat(a.getStatusCode()).as(String.valueOf(a.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(attribute(c, code, ref(c, friend)).getBody().get("attributionId")).isEqualTo(a.getBody().get("attributionId")); // a new key, same patient: the first attribution stands
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM referral_attributions", Long.class))).isEqualTo(1L);

        assertThat(attribute(c, "ZZZZZZZ", ref(c, patient(c))).getBody().get("code")).isEqualTo("CODE_NOT_FOUND");
        assertThat(attribute(c, "ZZZZZZZ", ref(c, patient(c))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map> self = attribute(c, code, ref(c, referrer));
        assertThat(self.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(self.getBody().get("code")).isEqualTo("SELF_REFERRAL");
        ResponseEntity<Map> samePhone = attribute(c, code, ref(c, patient(c, ph, null)));
        assertThat(samePhone.getBody().get("code")).isEqualTo("SELF_REFERRAL");
        UUID child = patient(c, phone(), referrer); // a dependant of the referrer (family)
        assertThat(attribute(c, code, ref(c, child)).getBody().get("code")).isEqualTo("SELF_REFERRAL");

        UUID staffMember = patient(c, c.ownerPhone(), null);
        assertThat(attribute(c, code, ref(c, staffMember)).getBody().get("code")).isEqualTo("STAFF_NOT_ELIGIBLE");

        UUID existing = patient(c);
        firstVisit(c, existing, "paid");
        assertThat(attribute(c, code, ref(c, existing)).getBody().get("code")).isEqualTo("NOT_NEW_PATIENT");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM referral_attributions", Long.class))).isEqualTo(1L);
    }

    @Test
    void t06_aPaidFirstVisitIssuesTheCreditOnceAndPublishesTheEvent() {
        Clinic c = clinic();
        on(c, 20000, 5);
        UUID referrer = patient(c);
        UUID friend = patient(c);
        assertThat(attribute(c, codeOf(c, referrer), ref(c, friend)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, friend)).isEqualTo("pending");
        firstVisit(c, friend, "unpaid");
        assertThat(job.runOnce()).as("an unpaid visit earns nothing yet").isZero();
        assertThat(status(c, friend)).isEqualTo("pending");
        su.update("UPDATE invoices SET paid = 100, status = 'paid' WHERE patient_id = ? AND tenant_id = ?", friend, c.t().id());
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(status(c, friend)).isEqualTo("rewarded");
        assertThat(job.runOnce()).as("a repeated sweep issues nothing").isZero();

        Map adv = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT patient_id, source, amount_minor, status, applied_minor, (expires_at > now() + interval '89 days' AND expires_at < now() + interval '91 days') AS in_window, "
                + "(SELECT count(*) FROM patient_advances) AS n FROM patient_advances"));
        assertThat(adv.get("patient_id")).isEqualTo(referrer);
        assertThat(adv).containsEntry("source", "referral_reward").containsEntry("status", "held").containsEntry("in_window", true);
        assertThat(((Number) adv.get("amount_minor")).longValue()).isEqualTo(20000L);
        assertThat(((Number) adv.get("n")).longValue()).isEqualTo(1L);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE envelope->>'type' = 'engagement.referral.qualified.v1' AND tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
        String payload = su.queryForObject("SELECT envelope::text FROM outbox_cloudevents WHERE envelope->>'type' = 'engagement.referral.qualified.v1' AND tenant_id = ?", String.class, c.t().id());
        assertThat(su.queryForObject("SELECT envelope->'data'->>'rewardType' FROM outbox_cloudevents WHERE envelope->>'type' = 'engagement.referral.qualified.v1' AND tenant_id = ?", String.class, c.t().id())).isEqualTo("wallet_credit");
        assertThat(payload).doesNotContain("REF-").doesNotContain("phone");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT reward_ref = (SELECT id FROM patient_advances) FROM referral_attributions", Boolean.class))).isTrue();
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('referral.attributed','referral.qualified','referral.rewarded','billing.referral_credit_issued')",
                Integer.class, c.t().id())).isEqualTo(4);
    }

    @Test
    void t07_theMonthlyCapStopsTheSixthRewardAndTheRowSaysSo() {
        Clinic c = clinic();
        on(c, 1000, 2);
        UUID referrer = patient(c);
        String code = codeOf(c, referrer);
        List<UUID> friends = List.of(patient(c), patient(c), patient(c));
        for (UUID f : friends) {
            assertThat(attribute(c, code, ref(c, f)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            firstVisit(c, f, "paid");
        }
        assertThat(job.runOnce()).isEqualTo(2);
        assertThat(friends.stream().map(f -> status(c, f)).toList()).containsExactlyInAnyOrder("rewarded", "rewarded", "capped");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM patient_advances", Long.class))).isEqualTo(2L);
        Map page = exchange("/v1/setup/referral-program/rewards", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        List<Map> rows = (List<Map>) page.get("items");
        assertThat(page.get("total")).isEqualTo(3);
        assertThat(rows.stream().filter(r -> "capped".equals(r.get("status"))).toList()).hasSize(1).allSatisfy(r -> assertThat(r.get("reason")).isEqualTo("MONTHLY_CAP_REACHED"));
        assertThat(rows.stream().filter(r -> "rewarded".equals(r.get("status"))).map(r -> r.get("reason")).toList()).containsOnlyNulls();
        assertThat(rows).allSatisfy(r -> assertThat(r.get("referrerName")).isNotNull());
        // another clinic sees none of it
        Clinic other = clinic();
        assertThat(exchange("/v1/setup/referral-program/rewards", HttpMethod.GET, authed(other.token()), Map.class).getBody().get("total")).isEqualTo(0);
        // a code of this clinic means nothing in another one
        assertThat(attribute(other, code, ref(other, patient(other))).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND);
    }

    @Test
    void t08_aFreeAddOnIsGivenAtItsCataloguePriceAndAnUnknownOneWaits() {
        Clinic c = clinic();
        su.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'SCALE', 'Scaling', 'Procedure', 350.50, 0)", c.t().id());
        Map<String, Object> body = program(true, "addon", null, 5);
        body.put("addonChargeCode", "NOPE");
        assertThat(put(c, body).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID referrer = patient(c);
        UUID friend = patient(c);
        attribute(c, codeOf(c, referrer), ref(c, friend));
        firstVisit(c, friend, "paid");
        assertThat(job.runOnce()).as("an unknown add-on code is not guessed").isZero();
        assertThat(status(c, friend)).isEqualTo("pending");
        body.put("addonChargeCode", "SCALE");
        put(c, body);
        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(((Number) inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT amount_minor FROM patient_advances", Long.class))).longValue()).isEqualTo(35050L);
    }

    @Test
    void t09_theCreditPaysTheReferrersNextBillAndAnExpiredOneDoesNot() {
        Clinic c = clinic();
        su.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?, 'CONS', 'Consultation', 'Consultation', 500, 0)", c.t().id());
        on(c, 20000, 5);
        UUID referrer = patient(c);
        UUID friend = patient(c);
        attribute(c, codeOf(c, referrer), ref(c, friend));
        firstVisit(c, friend, "paid");
        assertThat(job.runOnce()).isEqualTo(1);
        su.update("UPDATE patient_advances SET expires_at = now() - interval '1 day' WHERE tenant_id = ?", c.t().id());
        Map expired = checkout(c, referrer);
        assertThat(new BigDecimal(expired.get("paid").toString())).as("an expired credit pays nothing").isEqualByComparingTo("0");
        su.update("UPDATE patient_advances SET expires_at = now() + interval '30 days' WHERE tenant_id = ?", c.t().id());
        Map ok = checkout(c, referrer);
        assertThat(new BigDecimal(ok.get("paid").toString())).isEqualByComparingTo("200");
        assertThat(new BigDecimal(ok.get("balanceDue").toString())).isEqualByComparingTo("300");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT status FROM patient_advances", String.class))).isEqualTo("applied");
        assertThat(su.queryForObject("SELECT method FROM invoice_payments WHERE invoice_id = ?::uuid AND tenant_id = ?", String.class, ok.get("id"), c.t().id())).isEqualTo("other");
    }

    private Map checkout(Clinic c, UUID patient) {
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient.toString(), "doctorId", c.owner().id().toString())), Map.class)
                .getBody().get("id");
        for (String s : new String[]{"waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending"}) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("status", s)), Map.class);
        }
        ResponseEntity<Map> out = exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineItems", List.of(Map.of("chargeCode", "CONS", "quantity", 1)))), Map.class);
        assertThat(out.getStatusCode().is2xxSuccessful()).as(String.valueOf(out.getBody())).isTrue();
        return exchange("/v1/billing/invoices/" + out.getBody().get("id"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
    }
}
