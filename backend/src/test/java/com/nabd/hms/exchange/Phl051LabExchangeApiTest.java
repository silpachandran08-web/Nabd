package com.nabd.hms.exchange;

import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.exchange.internal.hie.Hl7Oru;
import com.nabd.hms.exchange.reader.ClinicalRecordReader;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PHL-051 against a real Postgres: a released lab report becomes an ABDM care context and/or an HL7 ORU^R01 per the clinic's connections; opt-out, sensitive
 * reports, amendments, retries and tenant isolation. The exchange itself is a recording stand-in (the real channels are external). TEST DATA: all synthetic.
 */
class Phl051LabExchangeApiTest extends ApiTestBase {

    @TestConfiguration
    static class Cfg {
        @Bean
        @Primary
        Rec phl051Transport() {
            return new Rec();
        }
    }

    /** Records every message; answers like an HL7 receiver (a proper MSA) unless told to refuse. */
    static class Rec implements HieTransport {
        final List<Message> sent = new CopyOnWriteArrayList<>();
        volatile boolean refuse;

        @Override
        public Ack send(Message m) {
            sent.add(m);
            if (refuse) return Ack.failed("receiver-down");
            if ("abdm".equals(m.target())) return Ack.ok(null);
            Hl7Oru.Ack a = Hl7Oru.parseAck("MSA|AA|" + m.controlId(), m.controlId());
            return a.accepted() ? Ack.ok(m.controlId()) : Ack.failed(a.error());
        }
    }

    @Autowired Rec transport;
    @Autowired LabExchangeConsumer consumer;
    @Autowired LabExchangeJob job;
    @Autowired LabExchangeService service;
    @Autowired ClinicalRecordReader reader;
    @Autowired TenantScope tenantScope;
    @Autowired FieldCipher fieldCipher;

    private record World(UUID tenant, UUID patient, UUID order, UUID report, UUID test, UUID item, UUID careContext) {
    }

    private Connection su() throws SQLException {
        Connection c = superuserConnection();
        try (Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
        }
        return c;
    }

    private static void ins(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Instant t) p.setTimestamp(i + 1, Timestamp.from(t));
                else if (args[i] instanceof String[] arr) p.setArray(i + 1, c.createArrayOf("text", arr));
                else p.setObject(i + 1, args[i]);
            }
            p.executeUpdate();
        }
    }

    private void identifier(Connection c, UUID tenant, UUID patient, String type, String value) throws SQLException {
        UUID id = UUID.randomUUID();
        ins(c, "INSERT INTO patient_identifiers (id, tenant_id, patient_id, id_type, blind_index, value_enc, last4, verified_via) VALUES (?,?,?,?,?,?,?,'abdm_mobile_otp')",
                id, tenant, patient, type, (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""),
                fieldCipher.encrypt(value.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(tenant, "patient_identifiers", "value_enc", id)), value.substring(value.length() - 4));
    }

    /** One clinic, one patient, one released v1 report (one numeric result with a LOINC code). abdm: verified HFR and an ABHA; hl7: a nabidh connection. */
    private World world(boolean abdm, boolean hl7) throws SQLException {
        SeededTenant t = seedTenant();
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID visit = UUID.randomUUID();
        UUID encounter = UUID.randomUUID();
        UUID test = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        UUID item = UUID.randomUUID();
        UUID report = UUID.randomUUID();
        Instant at = Instant.parse("2026-03-10T09:00:00Z");
        try (Connection c = su()) {
            ins(c, "INSERT INTO staff (id, tenant_id, role_id, email, name, status) VALUES (?, ?, ?, ?, 'Dr Test Lab', 'active')", doctor, t.id(), UUID.randomUUID(), "p51-" + doctor + "@a.com");
            ins(c, "INSERT INTO patients (id, tenant_id, name, phone, dob, gender, address, change_seq) VALUES (?, ?, 'Test Patient Fiftyone', '+919800051051', '1990-04-04', 'female', 'Test Street 51', ?)",
                    patient, t.id(), System.nanoTime());
            ins(c, "INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, queue_date, token_number, status, change_seq, department_id, encounter_id, current_stage) VALUES (?, ?, ?, ?, '2026-03-10', 1, 'completed', ?, ?, ?, 'COMPLETED')",
                    visit, t.id(), patient, doctor, System.nanoTime(), UUID.randomUUID(), encounter);
            ins(c, "INSERT INTO lab_tests (id, tenant_id, code, name, sample_type, container, tat_minutes, charge_item_id, loinc) VALUES (?,?, 'LIP', 'Test Lipid profile', 'blood', 'sst', 60, ?, '2093-3')",
                    test, t.id(), UUID.randomUUID());
            ins(c, "INSERT INTO lab_orders (id, tenant_id, patient_id, queue_entry_id, encounter_id, source, priority, destination_kind, status) VALUES (?,?,?,?,?, 'consult', 'routine', 'inhouse', 'released')",
                    order, t.id(), patient, visit, encounter);
            ins(c, "INSERT INTO lab_order_items (id, tenant_id, order_id, test_id, price_snapshot, display_order) VALUES (?,?,?,?, 0, 1)", item, t.id(), order, test);
            ins(c, "INSERT INTO lab_results (tenant_id, order_item_id, sample_id, test_id, patient_id, value_numeric, unit, flag, status, released_at, sensitivity) VALUES (?,?,?,?,?, 5.2, 'mmol/L', 'H', 'released', ?, ?)",
                    t.id(), item, UUID.randomUUID(), test, patient, at, new String[0]);
            ins(c, "INSERT INTO lab_reports (id, tenant_id, order_id, patient_id, version, status, file_id, pdf_sha256, verify_code, created_by, released_at) VALUES (?,?,?,?, 1, 'released', ?, 'x', ?, ?, ?)",
                    report, t.id(), order, patient, UUID.randomUUID(), "V-" + UUID.randomUUID(), doctor, at);
            if (abdm) {
                ins(c, "INSERT INTO tenant_integrations_abdm (tenant_id, enabled, hfr_id, verified_at) VALUES (?, true, 'IN-TEST-HFR-51', now())", t.id());
                identifier(c, t.id(), patient, "ABHA_NUMBER", "91555555555551");
            }
            if (hl7) ins(c, "INSERT INTO hie_connections (tenant_id, target, facility_code) VALUES (?, 'nabidh', 'FAC-51')", t.id());
        }
        return new World(t.id(), patient, order, report, test, item, encounter);
    }

    /** A corrected v2: v1 superseded, the result amended, a new released report row. */
    private UUID amend(World w, boolean sensitive) throws SQLException {
        UUID v2 = UUID.randomUUID();
        try (Connection c = su()) {
            ins(c, "UPDATE lab_reports SET status = 'superseded' WHERE id = ?", w.report());
            ins(c, "UPDATE lab_results SET status = 'amended', value_numeric = 6.1 WHERE order_item_id = ?", w.item());
            ins(c, "INSERT INTO lab_reports (id, tenant_id, order_id, patient_id, version, status, sensitive, file_id, pdf_sha256, verify_code, created_by, released_at) "
                            + "SELECT ?, tenant_id, order_id, patient_id, 2, 'released', ?, file_id, 'x', ?, created_by, now() FROM lab_reports WHERE id = ?",
                    v2, sensitive, "V-" + UUID.randomUUID(), w.report());
        }
        return v2;
    }

    private void release(World w, UUID reportId) throws Exception {
        consumer.handle(new OutboxEvent(1L, w.tenant(), "lab.report.released.v1", "{\"reportId\":\"" + reportId + "\",\"orderId\":\"" + w.order() + "\"}", 0));
    }

    private List<Map<String, Object>> rows(World w) {
        return inTenantTx(w.tenant(), () -> jdbc.queryForList("SELECT * FROM lab_exchange_submissions WHERE tenant_id = ? ORDER BY report_version, target", w.tenant()));
    }

    private int audits(World w, String action) {
        return inTenantTx(w.tenant(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, w.tenant(), action));
    }

    private List<HieTransport.Message> sentFor(World w) {
        return transport.sent.stream().filter(m -> w.tenant().equals(m.tenantId())).toList();
    }

    // ---- AC1: an ABHA-linked patient's released report becomes a care context the consent-scoped adapter can select ----
    @Test
    void anAbhaLinkedReportBecomesACareContextAndTheDiagnosticReportIsSelectableByIt() throws Exception {
        World w = world(true, false);
        release(w, w.report());
        List<Map<String, Object>> r = rows(w);
        assertThat(r).hasSize(1);
        assertThat(r.get(0)).containsEntry("target", "abdm").containsEntry("status", "pending").containsEntry("external_ref", w.careContext().toString());

        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        HieTransport.Message m = sentFor(w).get(0);
        assertThat(m.contentType()).isEqualTo("application/json");
        assertThat(m.body()).contains("\"referenceNumber\":\"" + w.careContext() + "\"").contains("\"hiTypes\":[\"DiagnosticReport\"]").contains("\"status\":\"final\"").contains("IN-TEST-HFR-51");
        assertThat(rows(w).get(0)).containsEntry("status", "sent").containsEntry("attempts", 1);
        assertThat(audits(w, "exchange.lab_submission_sent")).isEqualTo(1);

        // the care context reference is the encounter the IDC-044 adapter filters by, and the released result carries the test's LOINC code
        var snap = inTenantTx(w.tenant(), () -> reader.read(jdbc, w.tenant(), w.patient(), Set.of("labs"), null, null)).orElseThrow();
        assertThat(snap.labReports()).anyMatch(x -> w.careContext().equals(x.encounterId()) && w.report().equals(x.value().id()));
        assertThat(snap.labResults()).allMatch(x -> w.careContext().equals(x.encounterId()) && "2093-3".equals(x.value().result().loinc()));

        job.runOnce();
        assertThat(sentFor(w)).as("a sent submission is not sent again").hasSize(1);
        release(w, w.report());
        assertThat(rows(w)).as("a redelivered event adds nothing").hasSize(1);
    }

    // ---- AC2: a clinic connected to NABIDH gets an ORU^R01 on the next pass (every minute), acknowledged ----
    @Test
    void aConnectedClinicSendsAnOruWithinTheFirstPassAndItIsAcked() throws Exception {
        World w = world(false, true);
        release(w, w.report());
        job.runOnce();
        List<HieTransport.Message> sent = sentFor(w);
        assertThat(sent).hasSize(1);
        String hl7 = sent.get(0).body();
        assertThat(sent.get(0).target()).isEqualTo("nabidh");
        assertThat(hl7).startsWith("MSH|^~\\&|NABD|FAC-51|NABIDH|NABIDH|").contains("|ORU^R01^ORU_R01|").contains("|2093-3^Test Lipid profile^LN||5.2|mmol/L||H|||F|").contains("|LAB^Laboratory report v1^L|");
        Map<String, Object> row = rows(w).get(0);
        assertThat(row).containsEntry("status", "sent").containsEntry("external_ref", sent.get(0).controlId());
        Timestamp created = (Timestamp) row.get("created_at");
        Timestamp done = (Timestamp) row.get("sent_at");
        assertThat(done.toInstant()).isBefore(created.toInstant().plusSeconds(300));
        assertThat(LabExchangeJob.class.getDeclaredMethods()).anyMatch(x -> x.getName().equals("scheduled")
                && x.getAnnotation(Scheduled.class).fixedDelayString().contains(":60000"));
    }

    // ---- NFR: a refusal is retried with backoff, then dead; a connection that was never configured does not send ----
    @Test
    void aRefusedSubmissionIsRetriedWithBackoffAndDiesAfterTheLastAttempt() throws Exception {
        World w = world(false, true);
        release(w, w.report());
        transport.refuse = true;
        try {
            job.runOnce();
            Map<String, Object> row = rows(w).get(0);
            assertThat(row).containsEntry("status", "failed").containsEntry("attempts", 1).containsEntry("last_error", "receiver-down");
            assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isAfter(Instant.now().plusSeconds(30));
            int before = sentFor(w).size();
            job.runOnce();
            assertThat(sentFor(w)).as("not due yet").hasSize(before);

            for (int i = 2; i <= LabExchangeService.MAX_ATTEMPTS; i++) {
                try (Connection c = su()) {
                    ins(c, "UPDATE lab_exchange_submissions SET next_attempt_at = now() - interval '1 second' WHERE tenant_id = ?", w.tenant());
                }
                job.runOnce();
            }
            assertThat(rows(w).get(0)).containsEntry("status", "dead").containsEntry("attempts", LabExchangeService.MAX_ATTEMPTS);
            assertThat(audits(w, "exchange.lab_submission_dead")).isEqualTo(1);
        } finally {
            transport.refuse = false;
        }
    }

    // ---- AC3: HIE opt-out: nothing is sent, the skip is audited (at queueing, and when the opt-out comes after) ----
    @Test
    void anOptedOutPatientIsNeverSentAndTheSkipIsAudited() throws Exception {
        World w = world(true, true);
        try (Connection c = su()) {
            ins(c, "INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?, ?)", w.tenant(), w.patient());
        }
        release(w, w.report());
        assertThat(rows(w)).hasSize(2).allMatch(x -> "skipped".equals(x.get("status")) && "hie-opt-out".equals(x.get("last_error")));
        assertThat(audits(w, "exchange.lab_submission_skipped")).isEqualTo(2);
        job.runOnce();
        assertThat(sentFor(w)).isEmpty();

        World late = world(false, true);
        release(late, late.report());
        try (Connection c = su()) {
            ins(c, "INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?, ?)", late.tenant(), late.patient());
        }
        job.runOnce();
        assertThat(sentFor(late)).isEmpty();
        assertThat(rows(late).get(0)).containsEntry("status", "skipped").containsEntry("last_error", "hie-opt-out");
        assertThat(audits(late, "exchange.lab_submission_skipped")).isEqualTo(1);
    }

    // ---- AC4: an amendment is re-sent as a corrected message / amended care context ----
    @Test
    void anAmendedReportIsSentAgainAsCorrected() throws Exception {
        World w = world(true, true);
        release(w, w.report());
        job.runOnce();
        assertThat(sentFor(w)).hasSize(2);
        UUID v2 = amend(w, false);
        release(w, v2);
        job.runOnce();
        List<HieTransport.Message> sent = sentFor(w);
        assertThat(sent).hasSize(4);
        HieTransport.Message hl7 = sent.stream().skip(2).filter(m -> "nabidh".equals(m.target())).findFirst().orElseThrow();
        assertThat(hl7.body().lines().filter(l -> l.startsWith("OBR")).findFirst().orElseThrow()).endsWith("|C");
        assertThat(hl7.body()).contains("|6.1|mmol/L||H|||C|").contains("|LAB^Laboratory report v2^L|");
        HieTransport.Message abdm = sent.stream().skip(2).filter(m -> "abdm".equals(m.target())).findFirst().orElseThrow();
        assertThat(abdm.body()).contains("\"status\":\"amended\"").contains("\"reportVersion\":2");
        assertThat(rows(w)).hasSize(4).allMatch(x -> "sent".equals(x.get("status")));
    }

    // ---- only released, non-sensitive results are shareable ----
    @Test
    void sensitiveAndUnreleasedReportsAreNeverSent() throws Exception {
        World s = world(true, true);
        try (Connection c = su()) {
            ins(c, "UPDATE lab_reports SET sensitive = true WHERE id = ?", s.report());
        }
        release(s, s.report());
        assertThat(rows(s)).hasSize(2).allMatch(x -> "skipped".equals(x.get("status")) && "sensitive".equals(x.get("last_error")));

        World labelled = world(false, true); // the report flag is clear but a result carries an IDC-028 label: fail closed
        try (Connection c = su()) {
            ins(c, "UPDATE lab_results SET sensitivity = ARRAY['hiv_sti'] WHERE order_item_id = ?", labelled.item());
        }
        release(labelled, labelled.report());
        assertThat(rows(labelled)).hasSize(1).allMatch(x -> "skipped".equals(x.get("status")) && "sensitive".equals(x.get("last_error")));

        World held = world(false, true);
        try (Connection c = su()) {
            ins(c, "UPDATE lab_reports SET status = 'withheld', released_at = NULL WHERE id = ?", held.report());
        }
        release(held, held.report());
        assertThat(rows(held)).isEmpty();
        job.runOnce();
        assertThat(sentFor(s)).isEmpty();
        assertThat(sentFor(labelled)).isEmpty();
        assertThat(sentFor(held)).isEmpty();
    }

    // ---- tenancy: another clinic's rows are invisible under row security, and a clinic with no connection queues nothing ----
    @Test
    void submissionsAreTenantIsolatedAndAClinicWithNoConnectionQueuesNothing() throws Exception {
        World a = world(false, true);
        World b = world(false, false);
        release(a, a.report());
        release(b, b.report());
        assertThat(rows(b)).isEmpty();
        int seenByB = inTenantTx(b.tenant(), () -> jdbc.queryForObject("SELECT count(*) FROM lab_exchange_submissions WHERE report_id = ?", Integer.class, a.report()));
        assertThat(seenByB).isZero();
        int connsSeenByB = inTenantTx(b.tenant(), () -> jdbc.queryForObject("SELECT count(*) FROM hie_connections WHERE tenant_id = ?", Integer.class, a.tenant()));
        assertThat(connsSeenByB).isZero();
        job.runOnce();
        assertThat(sentFor(a)).hasSize(1);
        assertThat(sentFor(b)).isEmpty();
    }
}
