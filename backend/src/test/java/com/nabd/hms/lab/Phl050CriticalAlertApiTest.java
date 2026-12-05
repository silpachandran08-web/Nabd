package com.nabd.hms.lab;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PHL-050: a validated critical result opens an alert for the ordering doctor; with no acknowledgement the chain runs (5 min doctor message
 * without the value, 10 min duty doctor, 15 min lab manager phones and logs the call); an acknowledgement stops it and stores the time to ack;
 * a restart or a failed send never skips or repeats a step. Time is driven by passing an explicit "now" to the escalation run.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl050CriticalAlertApiTest extends ApiTestBase {

    @Autowired
    private LabCriticalService service;
    @Autowired
    private LabCriticalEscalationJob job;

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000) + 600_000);
    private static final String[] MODULES = {"staff", "patients", "queue", "setup", "clinical", "billing", "reports", "pharmacy", "departments", "lab"};

    /** owner = the ordering doctor; tech enters (lab edit); pathologist validates (lab approve) and is the "lab manager"; doctor = another doctor (lab order). */
    private record Clinic(SeededTenant t, String owner, UUID ownerId, String tech, String pathologist, UUID pathologistId, String doctor, String testId) {
    }

    private record Sample(String id, String orderId, Map<String, String> items) {
    }

    private String phone() {
        return "+9197" + (10000000 + SEQ.incrementAndGet());
    }

    private String staff(SeededTenant t, String role, ModuleGrant lab, UUID[] idOut) {
        ModuleGrant[] grants = Arrays.stream(MODULES).map(m -> "lab".equals(m) ? lab : fullGrant(m)).toArray(ModuleGrant[]::new);
        SeededStaff s = seedStaff(t, seedRole(t.id(), role, false, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@p50.test", phone(), false);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@p50.test", phone(), false);
        UUID[] pid = new UUID[1];
        String tech = staff(t, "Technician", new ModuleGrant("lab", true, false, true, false, false, false, false), null);
        String path = staff(t, "Pathologist", new ModuleGrant("lab", true, false, false, false, true, false, false), pid);
        String doc = staff(t, "Doctor", new ModuleGrant("lab", true, true, false, false, false, false, false), null);
        template(t, "approved");
        String owner = loginAndGetAccessToken(o);
        ResponseEntity<Map> r = exchange("/v1/lab/tests", HttpMethod.POST, authedJsonBody(owner, Map.of("code", "K" + SEQ.incrementAndGet(), "name", "Potassium",
                "sampleType", "serum", "container", "sst_gold", "volumeMl", 3, "unit", "mmol/L", "tatMinutes", 240, "price", 100)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        String testId = (String) r.getBody().get("id");
        Map<String, Object> band = new HashMap<>(Map.of("sex", "any", "ageMinDays", 0, "low", new BigDecimal("3.5"), "high", new BigDecimal("5.1"),
                "criticalHigh", new BigDecimal("6.0")));
        assertThat(exchange("/v1/lab/tests/" + testId + "/ranges", HttpMethod.PUT, authedJsonBody(owner, Map.of("ranges", List.of(band))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return new Clinic(t, owner, o.id(), tech, path, pid[0], doc, testId);
    }

    private void template(SeededTenant t, String status) {
        inTenantTx(t.id(), () -> jdbc.update("DELETE FROM whatsapp_templates WHERE tenant_id = ? AND name = 'lab_critical_attention'", t.id()));
        inTenantTx(t.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'lab_critical_attention', ?, 'en', 'UTILITY', 'Clinic', 'An urgent lab result needs your attention: {{1}}', 1, ?)""",
                t.id(), "m_" + UUID.randomUUID().toString().substring(0, 8), status));
    }

    private Sample sample(Clinic c) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("name", "Critical Person" + SEQ.incrementAndGet(),
                "phone", phone(), "dob", java.time.LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class);
        assertThat(p.getStatusCode().is2xxSuccessful()).as("%s", p.getBody()).isTrue();
        String patientId = (String) p.getBody().get("id");
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId,
                "doctorId", c.ownerId().toString())), Map.class);
        String entry = (String) q.getBody().get("id");
        ResponseEntity<Map> o = exchange("/v1/lab/orders", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("patientId", patientId, "queueEntryId", entry,
                "items", List.of(Map.of("testId", c.testId())), "priority", "routine", "destination", Map.of("kind", "inhouse"))), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) o.getBody().get("orderId");
        List<Map<String, Object>> orders = (List<Map<String, Object>>) exchange("/v1/lab/orders?queueEntryId=" + entry, HttpMethod.GET, authed(c.owner()), Map.class)
                .getBody().get("items");
        String item = (String) ((List<Map<String, Object>>) orders.get(0).get("items")).get(0).get("id");
        ResponseEntity<Map> col = exchange("/v1/lab/orders/" + orderId + "/collections", HttpMethod.POST, authedJsonBody(c.owner(), Map.of(
                "identityCheck", Map.of("method", "name_dob"), "collectedAt", "2026-11-24T10:00:00Z",
                "containers", List.of(Map.of("container", "SST", "testItemIds", List.of(item))))), Map.class);
        assertThat(col.getStatusCode()).as("%s", col.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> s = ((List<Map<String, Object>>) col.getBody().get("samples")).get(0);
        return new Sample((String) s.get("sampleId"), orderId, Map.of("K", item));
    }

    /** Enters and validates one potassium value; returns the sample. */
    private Sample validated(Clinic c, String value) {
        Sample s = sample(c);
        ResponseEntity<Map> e = exchange("/v1/lab/samples/" + s.id() + "/results", HttpMethod.PUT, authedJsonBody(c.tech(),
                Map.of("results", List.of(Map.of("orderItemId", s.items().get("K"), "value", new BigDecimal(value))))), Map.class);
        assertThat(e.getStatusCode()).as("%s", e.getBody()).isEqualTo(HttpStatus.OK);
        String rid = (String) ((List<Map<String, Object>>) e.getBody().get("results")).get(0).get("id");
        ResponseEntity<Map> v = exchange("/v1/lab/samples/" + s.id() + "/validation", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("resultIds", List.of(rid), "pin", STAFF_PIN)), Map.class);
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        return s;
    }

    private <T> T one(Clinic c, String sql, Class<T> type, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, type, args));
    }

    private List<Map<String, Object>> open(String token) {
        ResponseEntity<List> r = exchange("/v1/lab/critical-alerts?status=open", HttpMethod.GET, authed(token), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private UUID alertOf(Clinic c, Sample s) {
        return one(c, "SELECT id FROM lab_critical_alerts WHERE tenant_id = ? AND order_id = ?::uuid", UUID.class, c.t().id(), s.orderId());
    }

    private Instant raisedAt(Clinic c, UUID alert) {
        return one(c, "SELECT created_at FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Timestamp.class, c.t().id(), alert).toInstant();
    }

    private int run(Clinic c, Instant now) {
        return inTenantTx(c.t().id(), () -> service.runDue(now));
    }

    private int steps(Clinic c, UUID alert, String outcome) {
        return one(c, "SELECT count(*) FROM lab_critical_alert_steps WHERE tenant_id = ? AND alert_id = ? AND outcome = ?", Integer.class, c.t().id(), alert, outcome);
    }

    private int messages(Clinic c, UUID alert) {
        return one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'lab_critical_attention' AND subject_id = ?", Integer.class, c.t().id(), alert);
    }

    private int events(Clinic c, String type, UUID alert) {
        return one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = ? AND envelope->'data'->>'alertId' = ?",
                Integer.class, c.t().id(), "lab.critical_value." + type + ".v1", alert.toString());
    }

    private String status(Clinic c, UUID alert) {
        return one(c, "SELECT status FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", String.class, c.t().id(), alert);
    }

    private ResponseEntity<Map> ack(String token, UUID alert, String action) {
        return exchange("/v1/lab/critical-alerts/" + alert + "/acknowledge", HttpMethod.POST, authedJsonBody(token, Map.of("action", action)), Map.class);
    }

    private ResponseEntity<Map> call(String token, UUID alert, String outcome, boolean readBack) {
        return exchange("/v1/lab/critical-alerts/" + alert + "/calls", HttpMethod.POST, authedJsonBody(token,
                Map.of("calledName", "Dr Rao", "outcome", outcome, "readBack", readBack, "note", "told")), Map.class);
    }

    // ---- AC1: a critical potassium 6.6 alerts the ordering doctor in the app at once and starts the clock; a normal value does not ----
    @Test
    void aCriticalValueAlertsTheOrderingDoctorAtOnce() {
        Clinic c = clinic();
        Sample normal = validated(c, "4.0");
        assertThat(open(c.owner())).isEmpty();
        Sample s = validated(c, "6.6");
        UUID id = alertOf(c, s);

        List<Map<String, Object>> list = open(c.owner());
        assertThat(list).hasSize(1);
        Map<String, Object> a = list.get(0);
        assertThat(a).containsEntry("id", id.toString()).containsEntry("orderingDoctorId", c.ownerId().toString()).containsEntry("status", "open")
                .containsEntry("testName", "Potassium").containsEntry("step", 1);
        assertThat(new BigDecimal(String.valueOf(a.get("value")))).isEqualByComparingTo("6.6");
        assertThat(Instant.parse((String) a.get("ackDeadline"))).isEqualTo(Instant.parse((String) a.get("raisedAt")).plus(Duration.ofMinutes(15)));
        assertThat(events(c, "raised", id)).isEqualTo(1);
        assertThat(steps(c, id, "done")).as("step 1 is the in-app alert").isEqualTo(1);
        assertThat(messages(c, id)).isZero();
        assertThat(one(c, "SELECT count(*) FROM lab_critical_alerts WHERE tenant_id = ? AND order_id = ?::uuid", Integer.class, c.t().id(), normal.orderId())).isZero();
    }

    // ---- AC2: the timeline at a fixed clock: 5 min doctor message (no value), 10 min duty doctor, 15 min lab manager phones with read-back ----
    @Test
    void theChainRunsOnTimeAndTheLabManagerMustLogACall() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);

        assertThat(run(c, t0.plus(Duration.ofMinutes(4)))).isZero();
        assertThat(steps(c, id, "done")).isEqualTo(1);
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isEqualTo(1);
        assertThat(messages(c, id)).as("step 2: the ordering doctor").isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND subject_id = ? AND dedupe_key LIKE ?", Integer.class, c.t().id(), id,
                "lab-critical:" + id + ":2:" + c.ownerId())).isEqualTo(1);
        assertThat(one(c, "SELECT param_count FROM whatsapp_templates WHERE tenant_id = ? AND name = 'lab_critical_attention'", Integer.class, c.t().id()))
                .as("the template carries one parameter: the link").isEqualTo(1);
        assertThat(run(c, t0.plus(Duration.ofMinutes(9)))).isZero();
        assertThat(run(c, t0.plus(Duration.ofMinutes(10)))).isEqualTo(1);
        assertThat(messages(c, id)).as("step 3: the duty doctor falls back to the owners").isEqualTo(2);

        assertThat(call(c.pathologist(), id, "reached", true).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, id)).as("a call before the lab manager step is only logged").isEqualTo("open");
        assertThat(run(c, t0.plus(Duration.ofMinutes(15)))).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND dedupe_key = ?", Integer.class, c.t().id(),
                "lab-critical:" + id + ":4:" + c.pathologistId())).as("step 4: the validator, the lab manager").isEqualTo(1);
        assertThat(events(c, "escalated", id)).as("steps 2, 3 and 4").isEqualTo(3);
        assertThat(one(c, "SELECT step FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Integer.class, c.t().id(), id)).isEqualTo(4);
        assertThat(one(c, "SELECT next_step_at IS NULL FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Boolean.class, c.t().id(), id)).isTrue();

        assertThat(call(c.pathologist(), id, "no_answer", false).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, id)).isEqualTo("open");
        assertThat(call(c.pathologist(), id, "reached", true).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, id)).isEqualTo("expired_logged");
        assertThat(open(c.owner())).isEmpty();
        assertThat(one(c, "SELECT count(*) FROM lab_critical_call_logs WHERE tenant_id = ? AND alert_id = ?", Integer.class, c.t().id(), id)).isEqualTo(3);
    }

    // ---- AC3: an acknowledgement with an action note stops the chain and stores the time to ack ----
    @Test
    void anAcknowledgementStopsTheChainAndStoresTheTimeToAck() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isEqualTo(1);

        assertThat(ack(c.tech(), id, "seen").getStatusCode()).as("lab:view alone cannot acknowledge").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/critical-alerts/" + id + "/acknowledge", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("action", " ")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> r = ack(c.owner(), id, "Gave calcium gluconate, repeat K+ in 1 h");
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(status(c, id)).isEqualTo("acknowledged");
        assertThat(one(c, "SELECT action_note FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", String.class, c.t().id(), id)).startsWith("Gave calcium");
        assertThat(one(c, "SELECT acknowledged_by FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", UUID.class, c.t().id(), id)).isEqualTo(c.ownerId());
        assertThat(one(c, "SELECT (envelope->'data'->>'minutesToAck')::int FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'lab.critical_value.acknowledged.v1' "
                + "AND envelope->'data'->>'alertId' = ?", Integer.class, c.t().id(), id.toString())).isBetween(0, 1);

        assertThat(run(c, t0.plus(Duration.ofMinutes(30)))).as("nothing more is sent").isZero();
        assertThat(steps(c, id, "done")).isEqualTo(2);
        assertThat(open(c.owner())).isEmpty();
        assertThat(ack(c.owner(), id, "again").getStatusCode()).as("the same person repeating is idempotent").isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> other = ack(c.pathologist(), id, "me too");
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) other.getBody().get("type")).endsWith("/already-acknowledged");
        assertThat(events(c, "acknowledged", id)).isEqualTo(1);
    }

    // ---- AC5: a restart mid-chain skips and repeats nothing; the run catches up in order ----
    @Test
    void aRestartMidChainSkipsAndRepeatsNothing() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isEqualTo(1);
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).as("the same tick again").isZero();
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isZero();
        assertThat(messages(c, id)).isEqualTo(1);

        assertThat(run(c, t0.plus(Duration.ofMinutes(16)))).as("after a long stop: steps 3 and 4, once each").isEqualTo(2);
        assertThat(run(c, t0.plus(Duration.ofMinutes(17)))).isZero();
        assertThat(one(c, "SELECT string_agg(step::text, ',' ORDER BY step) FROM lab_critical_alert_steps WHERE tenant_id = ? AND alert_id = ?", String.class, c.t().id(), id))
                .isEqualTo("1,2,3,4");
        assertThat(messages(c, id)).isEqualTo(3);
        assertThat(events(c, "escalated", id)).isEqualTo(3);

        UUID second = alertOf(c, validated(c, "6.8"));
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_critical_alerts SET created_at = created_at - interval '6 minutes', next_step_at = now() - interval '1 minute' "
                + "WHERE tenant_id = ? AND id = ?", c.t().id(), second));
        job.runOnce(Instant.now());
        assertThat(steps(c, second, "done")).as("the scheduled job runs the due step").isEqualTo(2);
    }

    // ---- a send that fails is not marked done; it is retried, then given up so the chain still moves on ----
    @Test
    void aFailedSendIsNotMarkedDoneAndIsGivenUpAfterThreeTries() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        template(c.t(), "rejected");

        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isZero();
        assertThat(steps(c, id, "done")).as("step 2 is not marked done").isEqualTo(1);
        assertThat(one(c, "SELECT failed_attempts FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Integer.class, c.t().id(), id)).isEqualTo(1);
        assertThat(messages(c, id)).isZero();
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isZero();
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).as("third failure: given up").isEqualTo(1);
        assertThat(steps(c, id, "gave_up")).isEqualTo(1);
        assertThat(one(c, "SELECT step FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Integer.class, c.t().id(), id)).isEqualTo(2);

        template(c.t(), "approved");
        assertThat(run(c, t0.plus(Duration.ofMinutes(10)))).as("the chain moved on").isEqualTo(1);
        assertThat(messages(c, id)).isEqualTo(1);
    }

    // ---- AC4: the metric query: acknowledged within 15 min of all raised ----
    @Test
    void theMetricCountsAcknowledgementsWithinFifteenMinutes() {
        Clinic c = clinic();
        UUID quick = alertOf(c, validated(c, "6.6"));
        UUID slow = alertOf(c, validated(c, "6.7"));
        UUID never = alertOf(c, validated(c, "6.9"));
        assertThat(ack(c.owner(), quick, "treated").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ack(c.owner(), slow, "treated late").getStatusCode()).isEqualTo(HttpStatus.OK);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE lab_critical_alerts SET created_at = created_at - interval '20 minutes' WHERE tenant_id = ? AND id = ?", c.t().id(), slow));

        ResponseEntity<Map> m = exchange("/v1/lab/critical-alerts/metrics?days=28", HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(m.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(m.getBody()).containsEntry("total", 3).containsEntry("acknowledgedInTime", 1).containsEntry("limitMinutes", 15);
        assertThat(((Number) m.getBody().get("percent")).doubleValue()).isEqualTo(33.3);
        assertThat(status(c, never)).isEqualTo("open");
    }

    // ---- the call log needs lab:validate; tenants are isolated ----
    @Test
    void permissionsAndTenantIsolation() {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));

        assertThat(call(c.doctor(), id, "reached", true).getStatusCode()).as("lab:order is not lab:validate").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(c.tech(), id, "reached", true).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(c.pathologist(), id, "maybe", true).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(c.pathologist(), id, "voicemail", false).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/lab/critical-alerts?status=closed", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(open(other.owner())).isEmpty();
        assertThat(ack(other.owner(), id, "not mine").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(other.pathologist(), id, "reached", true).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(new ArrayList<>(open(c.tech()))).as("lab:view lists the open alerts").hasSize(1);
    }
}
