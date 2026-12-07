package com.nabd.hms.exchange;

import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.exchange.CareContextCallbackService.Identifier;
import com.nabd.hms.exchange.internal.hie.HieTransport;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IDC-057 against a real Postgres: a closed visit of a patient with a verified ABHA becomes an ABDM care context linked by the worker; ABDM off, no ABHA and an
 * opt-out send nothing; a gateway outage retries with backoff for 24 h and then alerts; patient-initiated discovery, link init and confirm match by exact ABHA only,
 * and a link reference is single use and bound to its patient. The gateway is a recording stand-in (the ABDM sandbox is external). TEST DATA: all synthetic.
 */
class Idc057CareContextApiTest extends ApiTestBase {

    @TestConfiguration
    static class Cfg {
        @Bean
        @Primary
        Rec idc057Transport() {
            return new Rec();
        }
    }

    static class Rec implements HieTransport {
        final List<Message> sent = new CopyOnWriteArrayList<>();
        volatile boolean refuse;

        @Override
        public Ack send(Message m) {
            sent.add(m);
            return refuse ? Ack.failed("gateway-down") : Ack.ok(null);
        }
    }

    @Autowired Rec transport;
    @Autowired CareContextService service;
    @Autowired CareContextJob job;
    @Autowired CareContextCallbackService callbacks;
    @Autowired TenantScope tenantScope;
    @Autowired FieldCipher fieldCipher;
    @Value("${app.identity.blind-index-key:${app.crypto.key:}}") String blindKey;

    private static final String NUMBER = "91555555555701";
    private static final String ADDRESS = "asha.test57@sbx";

    private record World(UUID tenant, String hfr, UUID patient, UUID visit, UUID encounter, String facility) {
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
                p.setObject(i + 1, args[i] instanceof Instant t ? Timestamp.from(t) : args[i]);
            }
            p.executeUpdate();
        }
    }

    private String blindIndex(UUID tenant, String type, String normalised) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(blindKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((tenant + "|" + type + "|" + normalised).getBytes(StandardCharsets.UTF_8)));
    }

    private void identifier(Connection c, UUID tenant, UUID patient, String type, String value) throws Exception {
        UUID id = UUID.randomUUID();
        ins(c, "INSERT INTO patient_identifiers (id, tenant_id, patient_id, id_type, blind_index, value_enc, last4, verified_via) VALUES (?,?,?,?,?,?,?,'abdm_mobile_otp')",
                id, tenant, patient, type, blindIndex(tenant, type, value), fieldCipher.encrypt(value.getBytes(StandardCharsets.UTF_8),
                        FieldCipher.Aad.of(tenant, "patient_identifiers", "value_enc", id)), value.substring(value.length() - 4));
    }

    /** One clinic with one completed visit; abdm: ABDM on with a verified facility id; abha: the patient has a number and an address. */
    private World world(boolean abdm, boolean abha) throws Exception {
        SeededTenant t = seedTenant();
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID visit = UUID.randomUUID();
        UUID encounter = UUID.randomUUID();
        String hfr = "HFR-" + t.slug().substring(1, 9);
        try (Connection c = su()) {
            ins(c, "INSERT INTO staff (id, tenant_id, role_id, email, name, status) VALUES (?, ?, ?, ?, 'Dr Test Fiftyseven', 'active')", doctor, t.id(), UUID.randomUUID(), "c57-" + doctor + "@a.com");
            ins(c, "INSERT INTO patients (id, tenant_id, name, phone, dob, gender, address, change_seq) VALUES (?, ?, 'Test Patient Fiftyseven', '+919800057057', '1990-04-04', 'female', 'Test Street 57', ?)",
                    patient, t.id(), System.nanoTime());
            ins(c, "INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, queue_date, token_number, status, change_seq, department_id, encounter_id, current_stage) VALUES (?, ?, ?, ?, '2026-03-10', 1, 'completed', ?, ?, ?, 'COMPLETED')",
                    visit, t.id(), patient, doctor, System.nanoTime(), UUID.randomUUID(), encounter);
            if (abdm) {
                ins(c, "INSERT INTO tenant_integrations_abdm (tenant_id, enabled, hfr_id, verified_at) VALUES (?, true, ?, now())", t.id(), hfr);
            }
            if (abha) {
                identifier(c, t.id(), patient, "ABHA_NUMBER", NUMBER);
                identifier(c, t.id(), patient, "ABHA_ADDRESS", ADDRESS);
            }
        }
        String facility = inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, t.id()));
        return new World(t.id(), hfr, patient, visit, encounter, facility);
    }

    private void close(World w) {
        tenantScope.run(w.tenant(), () -> service.onVisitCompleted(w.visit()));
    }

    private List<Map<String, Object>> rows(UUID tenant) {
        return inTenantTx(tenant, () -> jdbc.queryForList("SELECT * FROM abdm_care_contexts WHERE tenant_id = ? ORDER BY created_at", tenant));
    }

    private int count(UUID tenant, String sql, Object... args) {
        Object[] all = new Object[args.length + 1];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = tenant;
        return inTenantTx(tenant, () -> jdbc.queryForObject(sql + " AND tenant_id = ?", Integer.class, all));
    }

    private List<HieTransport.Message> sentFor(World w) {
        return transport.sent.stream().filter(m -> w.tenant().equals(m.tenantId())).toList();
    }

    private void awaitReply(World w, int n) throws InterruptedException {
        for (int i = 0; i < 300 && sentFor(w).size() < n; i++) {
            Thread.sleep(10);
        }
        assertThat(sentFor(w)).hasSizeGreaterThanOrEqualTo(n);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> patientOf(Map<String, Object> reply) {
        return (Map<String, Object>) reply.get("patient");
    }

    // ---- AC1: a verified-ABHA patient's closed visit is linked as a care context within the first worker pass ----
    @Test
    void aClosedVisitOfAnAbhaPatientIsLinkedAsACareContextWithinTheFirstPass() throws Exception {
        World w = world(true, true);
        close(w);
        assertThat(rows(w.tenant())).hasSize(1);
        assertThat(rows(w.tenant()).get(0)).containsEntry("link_status", "pending").containsEntry("reference", w.encounter().toString())
                .satisfies(r -> assertThat((String) r.get("display")).matches("OPD visit \\d{1,2} [A-Z][a-z]{2} \\d{4}, " + java.util.regex.Pattern.quote(w.facility())));
        assertThat(rows(w.tenant()).get(0).get("abha_address_hash")).isEqualTo(CareContextService.sha256(w.tenant() + "|" + ADDRESS));

        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        HieTransport.Message m = sentFor(w).get(0);
        assertThat(m.target()).isEqualTo("abdm");
        assertThat(m.body()).contains("\"operation\":\"link\"").contains("\"referenceNumber\":\"" + w.encounter() + "\"").contains(w.hfr()).contains("OPD visit ")
                .contains("\"hiTypes\":[\"OPConsultation\"]").contains(NUMBER).contains(ADDRESS);
        Map<String, Object> row = rows(w.tenant()).get(0);
        assertThat(row).containsEntry("link_status", "linked").containsEntry("attempts", 1);
        assertThat(row.get("linked_at")).isNotNull();
        assertThat(count(w.tenant(), "SELECT count(*) FROM audit_log WHERE action = 'exchange.care_context_linked'")).isEqualTo(1);
        assertThat(count(w.tenant(), "SELECT count(*) FROM outbox_events WHERE event_type = 'identity.abdm.care_context_linked.v1' AND payload->>'encounterId' = '" + w.encounter() + "'")).isEqualTo(1);

        job.runOnce();
        close(w); // a redelivered visit event
        assertThat(sentFor(w)).as("linked once").hasSize(1);
        assertThat(rows(w.tenant())).hasSize(1);
        assertThat(CareContextJob.class.getDeclaredMethods()).anyMatch(x -> x.getName().equals("scheduled")
                && x.getAnnotation(org.springframework.scheduling.annotation.Scheduled.class).fixedDelayString().contains(":60000"));
    }

    // ---- AC3: ABDM off for the clinic, or no ABHA on the patient: nothing is stored or sent ----
    @Test
    void nothingIsSentWhenAbdmIsOffOrThePatientHasNoAbha() throws Exception {
        World off = world(false, true);
        close(off);
        World none = world(true, false);
        close(none);
        assertThat(rows(off.tenant())).isEmpty();
        assertThat(rows(none.tenant())).isEmpty();
        job.runOnce();
        assertThat(sentFor(off)).isEmpty();
        assertThat(sentFor(none)).isEmpty();

        World switchedOffLater = world(true, true); // switched off between close and send
        close(switchedOffLater);
        try (Connection c = su()) {
            ins(c, "UPDATE tenant_integrations_abdm SET enabled = false WHERE tenant_id = ?", switchedOffLater.tenant());
        }
        job.runOnce();
        assertThat(sentFor(switchedOffLater)).isEmpty();
        assertThat(rows(switchedOffLater.tenant()).get(0)).containsEntry("link_status", "skipped").containsEntry("last_error", "abdm-off");
    }

    // ---- consent/opt-out: an opted-out patient is skipped (audited) and never offered ----
    @Test
    void anOptedOutPatientIsSkippedAndNeverOffered() throws Exception {
        World w = world(true, true);
        try (Connection c = su()) {
            ins(c, "INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?, ?)", w.tenant(), w.patient());
        }
        close(w);
        assertThat(rows(w.tenant()).get(0)).containsEntry("link_status", "skipped").containsEntry("last_error", "hie-opt-out");
        assertThat(count(w.tenant(), "SELECT count(*) FROM audit_log WHERE action = 'exchange.care_context_skipped'")).isEqualTo(1);
        job.runOnce();
        assertThat(sentFor(w)).isEmpty();
        Map<String, Object> reply = callbacks.discover(w.hfr(), "req-oo", "tx-oo", ADDRESS, List.of()).orElseThrow();
        assertThat(reply).containsKey("error").doesNotContainKey("patient");

        World late = world(true, true); // opt-out after the visit closed, before the send
        close(late);
        try (Connection c = su()) {
            ins(c, "INSERT INTO hie_opt_outs (tenant_id, patient_id) VALUES (?, ?)", late.tenant(), late.patient());
        }
        job.runOnce();
        assertThat(sentFor(late)).isEmpty();
        assertThat(rows(late.tenant()).get(0)).containsEntry("link_status", "skipped");
    }

    // ---- AC4: gateway outage: retried with backoff for 24 h, then dead with an alert ----
    @Test
    void aGatewayOutageRetriesWithBackoffFor24HoursThenAlerts() throws Exception {
        World w = world(true, true);
        close(w);
        transport.refuse = true;
        try {
            job.runOnce();
            Map<String, Object> row = rows(w.tenant()).get(0);
            assertThat(row).containsEntry("link_status", "failed").containsEntry("attempts", 1).containsEntry("last_error", "gateway-down");
            assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isAfter(Instant.now().plusSeconds(30));
            int before = sentFor(w).size();
            job.runOnce();
            assertThat(sentFor(w)).as("not due yet").hasSize(before);

            try (Connection c = su()) {
                ins(c, "UPDATE abdm_care_contexts SET next_attempt_at = now() - interval '1 second' WHERE tenant_id = ?", w.tenant());
            }
            job.runOnce();
            assertThat(rows(w.tenant()).get(0)).containsEntry("link_status", "failed").containsEntry("attempts", 2);
            assertThat(((Timestamp) rows(w.tenant()).get(0).get("next_attempt_at")).toInstant()).as("backoff doubles").isAfter(Instant.now().plusSeconds(90));

            transport.refuse = false; // the gateway is back inside the window: linked on the next due pass
            try (Connection c = su()) {
                ins(c, "UPDATE abdm_care_contexts SET next_attempt_at = now() - interval '1 second' WHERE tenant_id = ?", w.tenant());
            }
            job.runOnce();
            assertThat(rows(w.tenant()).get(0)).containsEntry("link_status", "linked").containsEntry("attempts", 3);
        } finally {
            transport.refuse = false;
        }

        World late = world(true, true);
        close(late);
        transport.refuse = true;
        try {
            job.runOnce();
            try (Connection c = su()) {
                ins(c, "UPDATE abdm_care_contexts SET created_at = now() - interval '25 hours', next_attempt_at = now() - interval '1 second' WHERE tenant_id = ?", late.tenant());
            }
            int before = sentFor(late).size();
            job.runOnce();
            assertThat(rows(late.tenant()).get(0)).containsEntry("link_status", "dead");
            assertThat(sentFor(late)).as("no attempt after the window").hasSize(before);
            assertThat(count(late.tenant(), "SELECT count(*) FROM audit_log WHERE action = 'exchange.care_context_dead'")).isEqualTo(1);
        } finally {
            transport.refuse = false;
        }
    }

    // ---- AC2: discovery matches by exact ABHA only and returns this facility's care contexts ----
    @Test
    void discoveryMatchesByExactAbhaOnlyAndReturnsThisFacilitysCareContexts() throws Exception {
        World w = world(true, true);
        close(w);
        World other = world(true, true); // the same ABHA at another clinic: its care contexts are not offered here
        close(other);
        transport.refuse = true; // not yet linked by the worker: the patient may link it herself
        job.runOnce();
        transport.refuse = false;

        Map<String, Object> ok = callbacks.discover(w.hfr(), "req-d1", "tx-1", ADDRESS, List.of()).orElseThrow();
        Map<String, Object> p = patientOf(ok);
        assertThat(ok).containsEntry("operation", "on-discover").containsEntry("transactionId", "tx-1");
        assertThat(p).containsEntry("display", "T*** P*** F***").containsEntry("count", 1).containsEntry("hiType", "OPConsultation");
        assertThat(p.toString()).contains(w.encounter().toString()).doesNotContain(other.encounter().toString()).doesNotContain("Fiftyseven");
        assertThat(callbacks.discover(w.hfr(), "req-d2", "tx-2", null, List.of(new Identifier("ABHA_NUMBER", "91-5555-5555-5701"))).orElseThrow()).containsKey("patient");

        for (Map<String, Object> miss : List.of(
                callbacks.discover(w.hfr(), "req-d3", "tx-3", "someone.else@sbx", List.of()).orElseThrow(),
                callbacks.discover(w.hfr(), "req-d4", "tx-4", ADDRESS, List.of(new Identifier("ABHA_NUMBER", "91111111111111"))).orElseThrow(), // ids that disagree
                callbacks.discover(w.hfr(), "req-d5", "tx-5", "asha.test", List.of()).orElseThrow(), // not a fuzzy match
                callbacks.discover(w.hfr(), "req-d6", "tx-6", null, List.of()).orElseThrow())) {
            assertThat(miss).containsKey("error").doesNotContainKey("patient");
        }
        assertThat(callbacks.discover("HFR-UNKNOWN", "req-d7", "tx-7", ADDRESS, List.of())).as("an unknown facility id is dropped").isEmpty();
        awaitReply(w, 1);
        assertThat(sentFor(w).stream().filter(m -> m.body().contains("\"operation\":\"on-discover\""))).isNotEmpty();
    }

    // ---- patient-initiated link: init then confirm, the reference is single use, bound to its patient and its care contexts ----
    @Test
    void aLinkReferenceIsSingleUseAndBoundToItsPatientAndCareContexts() throws Exception {
        World w = world(true, true);
        close(w);
        transport.refuse = true;
        job.runOnce();
        transport.refuse = false;
        World stranger = world(true, true);
        close(stranger);

        Map<String, Object> disc = callbacks.discover(w.hfr(), "req-1", "tx-1", ADDRESS, List.of()).orElseThrow();
        String ref = (String) patientOf(disc).get("referenceNumber");
        String cc = w.encounter().toString();

        assertThat(callbacks.init(w.hfr(), "req-i0", "tx-i0", "someone.else@sbx", ref, List.of(cc)).orElseThrow()).as("the ABHA must be the patient's own").containsKey("error");
        assertThat(callbacks.init(w.hfr(), "req-i1", "tx-i1", ADDRESS, ref, List.of(stranger.encounter().toString())).orElseThrow()).as("another clinic's care context").containsKey("error");
        assertThat(callbacks.init(w.hfr(), "req-i2", "tx-i2", ADDRESS, ref, List.of(cc, UUID.randomUUID().toString())).orElseThrow()).as("unknown reference").containsKey("error");
        assertThat(callbacks.init(w.hfr(), "req-i3", "tx-i3", ADDRESS, "not-a-ref", List.of(cc)).orElseThrow()).containsKey("error");

        Map<String, Object> init = callbacks.init(w.hfr(), "req-i4", "tx-i4", ADDRESS, ref, List.of(cc)).orElseThrow();
        @SuppressWarnings("unchecked") Map<String, Object> link = (Map<String, Object>) init.get("link");
        String linkRef = (String) link.get("referenceNumber");
        assertThat(link).containsEntry("authenticationType", "MEDIATE");
        assertThat(linkRef).hasSizeGreaterThanOrEqualTo(32);
        assertThat(((Map<?, ?>) callbacks.init(w.hfr(), "req-i4", "tx-i4", ADDRESS, ref, List.of(cc)).orElseThrow().get("link")).get("referenceNumber")).as("a repeated init is idempotent").isEqualTo(linkRef);

        assertThat(callbacks.confirm(w.hfr(), "req-c0", "tx-c0", linkRef, " ").orElseThrow()).as("no token").containsKey("error");
        Map<String, Object> strangerBefore = rows(stranger.tenant()).get(0);
        assertThat(callbacks.confirm(stranger.hfr(), "req-c1", "tx-c1", linkRef, "123456").orElseThrow()).as("another clinic cannot use it").containsKey("error");
        assertThat(rows(w.tenant()).get(0)).containsEntry("link_status", "failed");

        Map<String, Object> done = callbacks.confirm(w.hfr(), "req-c2", "tx-c2", linkRef, "123456").orElseThrow();
        assertThat(done).containsKey("patient").containsEntry("operation", "on-confirm");
        assertThat(rows(w.tenant()).get(0)).containsEntry("link_status", "linked");
        assertThat(count(w.tenant(), "SELECT count(*) FROM outbox_events WHERE event_type = 'identity.abdm.care_context_linked.v1'")).isEqualTo(1);
        assertThat(count(w.tenant(), "SELECT count(*) FROM audit_log WHERE action = 'exchange.care_context_linked'")).isEqualTo(1);
        assertThat(callbacks.confirm(w.hfr(), "req-c3", "tx-c3", linkRef, "123456").orElseThrow()).as("replay").containsKey("error");
        assertThat(callbacks.discover(w.hfr(), "req-d9", "tx-d9", ADDRESS, List.of()).orElseThrow()).as("nothing left to link").containsKey("error");
        assertThat(rows(stranger.tenant()).get(0)).as("the other clinic's row is untouched by the cross-clinic confirm").isEqualTo(strangerBefore);

        World expired = world(true, true); // an expired reference
        close(expired);
        transport.refuse = true;
        job.runOnce();
        transport.refuse = false;
        String er = (String) patientOf(callbacks.discover(expired.hfr(), "req-e1", "tx-e1", ADDRESS, List.of()).orElseThrow()).get("referenceNumber");
        Map<?, ?> ei = (Map<?, ?>) callbacks.init(expired.hfr(), "req-e2", "tx-e2", ADDRESS, er, List.of(expired.encounter().toString())).orElseThrow().get("link");
        try (Connection c = su()) {
            ins(c, "UPDATE abdm_link_requests SET expires_at = now() - interval '1 second' WHERE tenant_id = ?", expired.tenant());
        }
        assertThat(callbacks.confirm(expired.hfr(), "req-e3", "tx-e3", (String) ei.get("referenceNumber"), "123456").orElseThrow()).containsKey("error");
        assertThat(rows(expired.tenant()).get(0)).containsEntry("link_status", "failed");
    }

    // ---- tenancy: RLS keeps one clinic's care contexts and link requests from another ----
    @Test
    void careContextsAreInvisibleToAnotherClinic() throws Exception {
        World a = world(true, true);
        World b = world(true, true);
        close(a);
        assertThat(inTenantTx(b.tenant(), () -> jdbc.queryForObject("SELECT count(*) FROM abdm_care_contexts", Integer.class))).isZero();
        assertThat(inTenantTx(a.tenant(), () -> jdbc.queryForObject("SELECT count(*) FROM abdm_care_contexts", Integer.class))).isEqualTo(1);
        Optional<Map<String, Object>> reply = callbacks.discover(b.hfr(), "req-t1", "tx-t1", ADDRESS, List.of());
        assertThat(reply.orElseThrow()).as("clinic B holds the same ABHA but has no care context").containsKey("error");
    }
}
