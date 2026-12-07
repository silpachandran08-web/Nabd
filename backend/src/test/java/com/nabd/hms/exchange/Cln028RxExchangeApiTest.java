package com.nabd.hms.exchange;

import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.exchange.api.RxRecordExchange;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-028 against a real Postgres, through the real signing flow: a signed prescription of an ABHA-linked patient at an ABDM clinic becomes a
 * PrescriptionRecord care-context link; no ABHA, ABDM off, no consent, an exchange opt-out, a revoked or labelled prescription and a draft send nothing.
 * The exchange itself is a recording stand-in (the real channel is external). TEST DATA: all synthetic.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln028RxExchangeApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);
    private static final String BUNDLE_READY = "exchange.care_context.bundle_ready.v1";

    @TestConfiguration
    static class Cfg {
        @Bean
        @Primary
        Rec cln028Transport() {
            return new Rec();
        }
    }

    static class Rec implements HieTransport {
        final List<Message> sent = new CopyOnWriteArrayList<>();
        volatile boolean refuse;

        @Override
        public Ack send(Message m) {
            sent.add(m);
            return refuse ? Ack.failed("receiver-down") : Ack.ok(null);
        }
    }

    @Autowired Rec transport;
    @Autowired OutboxDispatcher dispatcher;
    @Autowired RxExchangeJob job;
    @Autowired RxRecordExchange exchange;
    @Autowired FieldCipher fieldCipher;

    private record World(SeededTenant tenant, String token, UUID patient, String queueEntry, UUID prescription, UUID careContext) {
        UUID t() {
            return tenant.id();
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    /** One clinic with a licensed doctor; abdm = ABDM on with a verified HFR id; abha = the patient has an ABHA number; consent = data-processing granted. Signs one Rx. */
    private World signed(boolean abdm, boolean abha, boolean consent, String drug, boolean sign) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "c28" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        su().update("UPDATE staff SET name = 'Dr Test Rx' WHERE id = ?", staff.id());
        String token = loginAndGetAccessToken(staff);
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Test Patient 28", "phone", phone(), "dob", "1980-02-02",
                "gender", "female")), Map.class);
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID patient = UUID.fromString((String) p.getBody().get("id"));
        if (abdm) su().update("INSERT INTO tenant_integrations_abdm (tenant_id, enabled, hfr_id, verified_at) VALUES (?, true, 'IN-TEST-HFR-28', now())", tenant.id());
        if (abha) {
            UUID id = UUID.randomUUID();
            String value = "91555555555528";
            su().update("INSERT INTO patient_identifiers (id, tenant_id, patient_id, id_type, blind_index, value_enc, last4, verified_via) VALUES (?,?,?,?,?,?,?,'abdm_mobile_otp')",
                    id, tenant.id(), patient, "ABHA_NUMBER", (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""),
                    fieldCipher.encrypt(value.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(tenant.id(), "patient_identifiers", "value_enc", id)), value.substring(10));
        }
        su().update("DELETE FROM consents WHERE tenant_id = ? AND patient_id = ? AND consent_type = 'data_processing'", tenant.id(), patient);
        su().update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?,?,'data_processing', " + (consent ? "NULL" : "now()") + ")", tenant.id(), patient);
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient.toString(), "doctorId", staff.id().toString())),
                Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(token, Map.of("items",
                List.of(Map.of("drugName", drug, "dosage", "1 tab", "frequency", "BD", "quantity", 10, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        if (sign) {
            assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            for (int i = 0; i < 5; i++) dispatcher.poll();
        }
        UUID rx = su().queryForObject("SELECT id FROM prescriptions WHERE tenant_id = ? AND queue_entry_id = ?::uuid", UUID.class, tenant.id(), qe);
        UUID cc = su().queryForObject("SELECT encounter_id FROM queue_entries WHERE tenant_id = ? AND id = ?::uuid", UUID.class, tenant.id(), qe);
        return new World(tenant, token, patient, qe, rx, cc);
    }

    private List<Map<String, Object>> rows(World w) {
        return inTenantTx(w.t(), () -> jdbc.queryForList("SELECT * FROM rx_exchange_submissions WHERE tenant_id = ?", w.t()));
    }

    private int count(World w, String sql) {
        return inTenantTx(w.t(), () -> jdbc.queryForObject(sql, Integer.class, w.t()));
    }

    private int audits(World w, String action) {
        return count(w, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = '" + action + "'");
    }

    private int bundleReady(World w) {
        return count(w, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = '" + BUNDLE_READY + "'");
    }

    private List<HieTransport.Message> sentFor(World w) {
        return transport.sent.stream().filter(m -> w.t().equals(m.tenantId())).toList();
    }

    // ---- AC1 + AC3 + AC4: a signed Rx of an ABHA-linked patient is built, checked, announced and linked; free-text drug, no HPR id ----
    @Test
    void aSignedRxOfAnAbhaLinkedPatientBecomesAPrescriptionCareContextLink() {
        World w = signed(true, true, true, "Test free text drug", true);
        List<Map<String, Object>> r = rows(w);
        assertThat(r).hasSize(1);
        assertThat(r.get(0)).containsEntry("status", "pending").containsEntry("prescription_id", w.prescription()).containsEntry("care_context", w.careContext());

        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        HieTransport.Message m = sentFor(w).get(0);
        assertThat(m.target()).isEqualTo("abdm");
        assertThat(m.body()).contains("\"referenceNumber\":\"" + w.careContext() + "\"").contains("\"hiTypes\":[\"Prescription\"]").contains("\"bundleType\":\"PrescriptionRecord\"")
                .contains("IN-TEST-HFR-28").contains("\"bundleSha256\":\"");
        Map<String, Object> sent = rows(w).get(0);
        assertThat(sent).containsEntry("status", "sent").containsEntry("attempts", 1);
        assertThat((String) sent.get("bundle_sha256")).hasSize(64);
        assertThat(bundleReady(w)).isEqualTo(1);
        assertThat(audits(w, "exchange.rx_submission_sent")).isEqualTo(1);
        assertThat(audits(w, "exchange.rx_prescriber_hpr_missing")).as("AC4: the owner is told once, with ids only").isEqualTo(1);

        job.runOnce();
        assertThat(sentFor(w)).as("a sent submission is not sent again").hasSize(1);
        inTenantTx(w.t(), () -> exchange.onSigned(w.prescription(), UUID.fromString(w.queueEntry())));
        assertThat(rows(w)).hasSize(1);
    }

    // ---- AC2: no ABHA: nothing generated, nothing queued, nothing sent ----
    @Test
    void aPatientWithoutAbhaGetsNothing() {
        World w = signed(true, false, true, "Test drug", true);
        assertThat(rows(w)).isEmpty();
        job.runOnce();
        assertThat(sentFor(w)).isEmpty();
        assertThat(bundleReady(w)).isZero();
    }

    @Test
    void aClinicWithAbdmOffGetsNothing() {
        World w = signed(false, true, true, "Test drug", true);
        assertThat(rows(w)).isEmpty();
        job.runOnce();
        assertThat(sentFor(w)).isEmpty();
    }

    @Test
    void aDraftPrescriptionIsNeverQueued() {
        World w = signed(true, true, true, "Test drug", false);
        inTenantTx(w.t(), () -> exchange.onSigned(w.prescription(), UUID.fromString(w.queueEntry())));
        assertThat(rows(w)).isEmpty();
    }

    // ---- consent and opt-out: fail closed, at queueing and again at send time ----
    @Test
    void noDataProcessingConsentSkipsItWithAnAuditRow() {
        World w = signed(true, true, false, "Test drug", true);
        assertThat(rows(w)).hasSize(1);
        assertThat(rows(w).get(0)).containsEntry("status", "skipped").containsEntry("last_error", "no-consent");
        job.runOnce();
        assertThat(sentFor(w)).isEmpty();
        assertThat(audits(w, "exchange.rx_submission_skipped")).isEqualTo(1);
        assertThat(bundleReady(w)).isZero();
    }

    @Test
    void anExchangeOptOutSkipsItAtQueueingAndAnOptOutAfterSigningStopsTheSend() {
        World a = signed(true, true, true, "Test drug", false);
        su().update("INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?,?)", a.t(), a.patient());
        exchange("/v1/clinical/prescriptions/" + a.queueEntry() + "/sign", HttpMethod.POST, authed(a.token()), Map.class);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        assertThat(rows(a)).hasSize(1);
        assertThat(rows(a).get(0)).containsEntry("status", "skipped").containsEntry("last_error", "hie-opt-out");

        World b = signed(true, true, true, "Test drug", true);
        su().update("INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?,?)", b.t(), b.patient()); // after queueing, before the send
        job.runOnce();
        assertThat(sentFor(a)).isEmpty();
        assertThat(sentFor(b)).isEmpty();
        assertThat(rows(b).get(0)).containsEntry("status", "skipped").containsEntry("last_error", "hie-opt-out");
    }

    @Test
    void aRevokedOrLabelledPrescriptionIsNotSent() {
        World revoked = signed(true, true, true, "Test drug", true);
        su().update("UPDATE prescription_rx_tokens SET revoked_at = now(), revoke_reason = 'test', revoked_by = (SELECT id FROM staff WHERE tenant_id = ? LIMIT 1) WHERE tenant_id = ? AND prescription_id = ?", revoked.t(), revoked.t(), revoked.prescription());
        World labelled = signed(true, true, true, "Test drug", true);
        su().update("UPDATE prescriptions SET sensitivity = ARRAY['mental_health'] WHERE tenant_id = ? AND id = ?", labelled.t(), labelled.prescription());
        job.runOnce();
        assertThat(sentFor(revoked)).isEmpty();
        assertThat(rows(revoked).get(0)).containsEntry("status", "skipped").containsEntry("last_error", "superseded");
        assertThat(sentFor(labelled)).isEmpty();
        assertThat(rows(labelled).get(0)).containsEntry("status", "skipped").containsEntry("last_error", "sensitive");
    }

    // ---- retries: a refusing exchange is retried with a backoff, the bundle is announced once ----
    @Test
    void aRefusedLinkIsRetriedAndTheBundleIsAnnouncedOnce() {
        World w = signed(true, true, true, "Test drug", true);
        transport.refuse = true;
        try {
            job.runOnce();
        } finally {
            transport.refuse = false;
        }
        Map<String, Object> failed = rows(w).get(0);
        assertThat(failed).containsEntry("status", "failed").containsEntry("attempts", 1).containsEntry("last_error", "receiver-down");
        assertThat(bundleReady(w)).isEqualTo(1);
        su().update("UPDATE rx_exchange_submissions SET next_attempt_at = now() - interval '1 minute' WHERE tenant_id = ?", w.t());
        job.runOnce();
        assertThat(rows(w).get(0)).containsEntry("status", "sent").containsEntry("attempts", 2);
        assertThat(bundleReady(w)).as("announced once, not once per attempt").isEqualTo(1);
    }

    // ---- tenant isolation ----
    @Test
    void anotherClinicSeesNoSubmission() {
        World a = signed(true, true, true, "Test drug", true);
        World b = signed(false, false, true, "Test drug", true);
        assertThat(rows(a)).hasSize(1);
        assertThat(inTenantTx(b.t(), () -> jdbc.queryForList("SELECT 1 FROM rx_exchange_submissions WHERE prescription_id = ?", a.prescription()))).isEmpty();
    }
}
