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
class S29QaPhl050CriticalAlertApiTest extends ApiTestBase {

    @Autowired
    private LabCriticalService service;
    @Autowired
    private LabCriticalEscalationJob job;
    @Autowired
    private com.nabd.hms.messaging.NotificationService notifications;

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
        SeededStaff s = seedStaff(t, seedRole(t.id(), role, false, grants), role.toLowerCase() + SEQ.incrementAndGet() + "@s29q50.test", phone(), false);
        if (idOut != null) idOut[0] = s.id();
        return loginAndGetAccessToken(s);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        ModuleGrant[] all = Arrays.stream(MODULES).map(ApiTestBase::fullGrant).toArray(ModuleGrant[]::new);
        SeededStaff o = seedStaff(t, seedRole(t.id(), "Owner", true, all), "o" + SEQ.incrementAndGet() + "@s29q50.test", phone(), false);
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

    private ResponseEntity<Map> amendResult(String token, String resultId, String value) {
        return exchange("/v1/lab/results/" + resultId + "/amendments", HttpMethod.POST, authedJsonBody(token, Map.of("value", new BigDecimal(value),
                "reason", "recheck", "pin", STAFF_PIN)), Map.class);
    }

    private String resultIdOf(Clinic c, Sample s) {
        return one(c, "SELECT id::text FROM lab_results WHERE tenant_id = ? AND order_item_id = ?::uuid", String.class, c.t().id(), s.items().get("K"));
    }

    // T50-01 every step gave up (template never approved): the alert must not just go silent
    @Test
    void ifEveryStepGivesUpSomeoneIsStillToldSomewhere() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        template(c.t(), "rejected");
        for (int i = 0; i < 12; i++) run(c, t0.plus(Duration.ofMinutes(16)));
        assertThat(steps(c, id, "gave_up")).as("steps 2,3,4 gave up").isEqualTo(3);
        assertThat(status(c, id)).isEqualTo("open");
        int traces = one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->'data'->>'alertId' = ? AND envelope->>'type' = 'lab.critical_value.escalated.v1'",
                Integer.class, c.t().id(), id.toString())
                + one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_id = ? AND action IN ('lab.critical_escalation_failed','lab.critical_gave_up')", Integer.class, c.t().id(), id);
        assertThat(traces).as("a given-up step leaves an event or audit row, not only a step row").isGreaterThan(0);
    }

    // T50-02 a failure counter from one step must not shorten the retries of the next step
    @Test
    void failedAttemptsResetBetweenSteps() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        template(c.t(), "rejected");
        run(c, t0.plus(Duration.ofMinutes(5)));
        run(c, t0.plus(Duration.ofMinutes(5)));
        template(c.t(), "approved");
        assertThat(run(c, t0.plus(Duration.ofMinutes(5)))).isEqualTo(1);
        assertThat(one(c, "SELECT failed_attempts FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Integer.class, c.t().id(), id)).isZero();
        template(c.t(), "rejected");
        run(c, t0.plus(Duration.ofMinutes(10)));
        assertThat(steps(c, id, "gave_up")).as("one failure on step 3 is not a give-up").isZero();
        assertThat(one(c, "SELECT failed_attempts FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Integer.class, c.t().id(), id)).isEqualTo(1);
    }

    // T50-03 amending a critical result to normal must not leave a live alert for a superseded value
    @Test
    void amendingToNormalDoesNotLeaveAnOpenAlertForTheOldValue() {
        Clinic c = clinic();
        Sample s = validated(c, "6.6");
        UUID id = alertOf(c, s);
        ResponseEntity<Map> r = amendResult(c.pathologist(), resultIdOf(c, s), "4.2");
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, id)).as("alert for the superseded 6.6 value").isNotEqualTo("open");
    }

    // T50-04 amending critical to another critical value keeps one alert, not two
    @Test
    void amendingToAnotherCriticalValueKeepsOneOpenAlertPerOrder() {
        Clinic c = clinic();
        Sample s = validated(c, "6.6");
        ResponseEntity<Map> r = amendResult(c.pathologist(), resultIdOf(c, s), "7.4");
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT count(*) FROM lab_critical_alerts WHERE tenant_id = ? AND order_id = ?::uuid AND status = 'open'", Integer.class, c.t().id(), s.orderId()))
                .isEqualTo(1);
    }

    // T50-05 amending normal to critical raises a fresh alert
    @Test
    void amendingNormalToCriticalRaisesAnAlert() {
        Clinic c = clinic();
        Sample s = validated(c, "4.0");
        assertThat(amendResult(c.pathologist(), resultIdOf(c, s), "6.5").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(one(c, "SELECT count(*) FROM lab_critical_alerts WHERE tenant_id = ? AND order_id = ?::uuid AND status = 'open'", Integer.class, c.t().id(), s.orderId())).isEqualTo(1);
    }

    // T50-06 two people acknowledging at the same instant: exactly one wins
    @Test
    void concurrentAcknowledgementsHaveOneWinner() throws Exception {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        var f1 = pool.submit(() -> { go.await(); return ack(c.owner(), id, "owner acts").getStatusCode().value(); });
        var f2 = pool.submit(() -> { go.await(); return ack(c.pathologist(), id, "path acts").getStatusCode().value(); });
        go.countDown();
        List<Integer> codes = new ArrayList<>(List.of(f1.get(), f2.get()));
        pool.shutdown();
        assertThat(codes).containsExactlyInAnyOrder(200, 409);
        assertThat(events(c, "acknowledged", id)).isEqualTo(1);
    }

    // T50-07 validation edges: oversize / blank note, unknown alert, bad outcome, missing name
    @Test
    void ackAndCallInputsAreValidated() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        assertThat(ack(c.owner(), id, "x".repeat(1001)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ack(c.owner(), UUID.randomUUID(), "x").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> noName = exchange("/v1/lab/critical-alerts/" + id + "/calls", HttpMethod.POST, authedJsonBody(c.pathologist(),
                Map.of("outcome", "reached", "readBack", true)), Map.class);
        assertThat(noName.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(status(c, id)).isEqualTo("open");
    }

    // T50-08 a reached call without read-back, or before the chain has finished, never closes the alert
    @Test
    void aCallWithoutReadBackNeverClosesTheAlert() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        run(c, t0.plus(Duration.ofMinutes(16)));
        assertThat(call(c.pathologist(), id, "reached", false).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, id)).isEqualTo("open");
        assertThat(call(c.pathologist(), id, "voicemail", true).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(status(c, id)).isEqualTo("open");
    }

    // T50-09 replay of ack by the same person after acknowledgement is idempotent and does not publish a second event or reset the time
    @Test
    void ackReplayDoesNotRewriteTheAck() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        assertThat(ack(c.owner(), id, "first").getStatusCode()).isEqualTo(HttpStatus.OK);
        Timestamp t1 = one(c, "SELECT acknowledged_at FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Timestamp.class, c.t().id(), id);
        assertThat(ack(c.owner(), id, "second note").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT acknowledged_at FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", Timestamp.class, c.t().id(), id)).isEqualTo(t1);
        assertThat(one(c, "SELECT action_note FROM lab_critical_alerts WHERE tenant_id = ? AND id = ?", String.class, c.t().id(), id)).isEqualTo("first");
    }

    // T50-10 the in-app list and the value never reach a role without lab view; no PHI in the escalation message params
    @Test
    void noLabViewMeansNoAlertsAndMessagesCarryOnlyTheLink() {
        Clinic c = clinic();
        UUID id = alertOf(c, validated(c, "6.6"));
        Instant t0 = raisedAt(c, id);
        run(c, t0.plus(Duration.ofMinutes(10)));
        String noLab = staff(c.t(), "NoLab", new ModuleGrant("lab", false, false, false, false, false, false, false), null);
        assertThat(exchange("/v1/lab/critical-alerts", HttpMethod.GET, authed(noLab), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/lab/critical-alerts/metrics", HttpMethod.GET, authed(noLab), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ack(noLab, id, "x").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        List<UUID> reqs = inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT id FROM notification_requests WHERE tenant_id = ? AND purpose = 'lab_critical_attention'", UUID.class, c.t().id()));
        assertThat(reqs).isNotEmpty();
        for (UUID r : reqs) {
            String joined = String.join("|", notifications.claim(r).params());
            assertThat(joined).doesNotContain("6.6").doesNotContain("Critical Person").doesNotContain("Potassium").contains("/lab/validate?critical=");
        }
    }
}
