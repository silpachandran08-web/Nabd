package com.nabd.hms.reports;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-034: nightly alert rollups, the owner's own analytics, the CSO's cross-tenant view, simulation and the audited tier change. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln034AlertAnalyticsApiTest extends ApiTestBase {

    @Autowired AlertAnalyticsRepository repo;
    @Autowired AlertRollupJob job;
    @Autowired ClinicClock clock;

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private record Clinic(SeededTenant tenant, String token, LocalDate day, Instant start) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "c34-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(owner);
        LocalDate day = clock.today(t.id()).minusDays(1);
        Clinic c = new Clinic(t, token, day, clock.dayStart(t.id(), day));
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Rollup Pat", "phone", "+9199" + (10000000 + (int) (Math.random() * 89999999)), "dob", "1971-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", owner.id().toString())), Map.class).getBody().get("id");
        UUID rx = su().queryForObject("INSERT INTO prescriptions (tenant_id, queue_entry_id, patient_id, doctor_id) VALUES (?,?::uuid,?::uuid,?) RETURNING id",
                UUID.class, t.id(), entry, patient, owner.id());
        su().update("UPDATE prescriptions SET status = 'signed', signed_by = ?, signed_at = ? WHERE id = ?", owner.id(), Timestamp.from(c.start().plusSeconds(36000)), rx);
        rxByTenant.put(t.id(), rx);
        return c;
    }

    private final Map<UUID, UUID> rxByTenant = new java.util.HashMap<>();

    /** n alerts of one rule on the clinic's day, the first `overridden` of them overridden with the reason. */
    private void alerts(Clinic c, String rule, String kind, String severity, String tier, int n, int overridden, String reason) {
        su().update("INSERT INTO rx_alert_events (tenant_id, prescription_id, line_key, warning_key, rule_id, kind, severity, tier, shown_at, decision, reason_code) "
                        + "SELECT ?, ?, 'drug-' || g, 'w-' || ? || '-' || g, ?, ?, ?, ?, ?, CASE WHEN g <= ? THEN 'overridden' END, CASE WHEN g <= ? THEN ? END FROM generate_series(1, ?) g",
                c.tenant().id(), rxByTenant.get(c.tenant().id()), rule, rule, kind, severity, tier, Timestamp.from(c.start().plusSeconds(32400)), overridden, overridden, reason, n);
    }

    private void project(Clinic c) {
        inTenantTx(c.tenant().id(), () -> repo.refreshDay(c.tenant().id(), c.day(), c.start(), clock.dayStart(c.tenant().id(), c.day().plusDays(1))));
    }

    @Test
    void rollupIsIdempotentAndOwnerSeesOnlyOwnAggregates() {
        Clinic a = clinic();
        Clinic b = clinic();
        alerts(a, "ddi:major-pair-x", "ddi", "major", "interruptive", 10, 4, "benefit_outweighs_risk");
        alerts(a, "allergy:severe", "allergy", "severe", "interruptive", 4, 1, "tolerated_before");
        alerts(b, "ddi:major-pair-x", "ddi", "major", "interruptive", 50, 50, "benefit_outweighs_risk");
        project(a);
        project(a);
        project(b);
        assertThat(su().queryForObject("SELECT count(*) FROM alert_rollups_daily WHERE tenant_id = ?", Integer.class, a.tenant().id())).isEqualTo(2);

        String q = "?from=" + a.day() + "&to=" + a.day();
        ResponseEntity<Map> r = exchange("/v1/reports/clinical-alerts" + q, HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) r.getBody().get("rows");
        assertThat(rows).hasSize(2);
        Map<String, Object> ddi = rows.stream().filter(x -> "ddi:major-pair-x".equals(x.get("key"))).findFirst().orElseThrow();
        assertThat(((Number) ddi.get("shown")).intValue()).isEqualTo(10);
        assertThat(((Number) ddi.get("overrideRate")).doubleValue()).isEqualTo(0.4);
        assertThat((Map<String, Object>) ddi.get("reasons")).containsEntry("benefit_outweighs_risk", 4);
        assertThat(((Number) r.getBody().get("interruptivePer20Rx")).doubleValue()).isEqualTo(280.0); // 14 interruptive over 1 signed Rx
        // no patient identifiers: the rollup never copies the line or warning keys
        assertThat(String.valueOf(r.getBody())).doesNotContain("drug-").doesNotContain("w-1");
        assertThat(exchange("/v1/reports/clinical-alerts?groupBy=doctor", HttpMethod.GET, authed(a.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // the other clinic's 50 are not in a's numbers (RLS)
        assertThat(rows.stream().mapToInt(x -> ((Number) x.get("shown")).intValue()).sum()).isEqualTo(14);
    }

    @Test
    void jobProjectsYesterdayWithoutAnyManualCall() {
        Clinic c = clinic();
        alerts(c, "controlled:caution", "controlled", "caution", "required_decision", 3, 0, null);
        assertThat(job.refresh(c.tenant().id())).isGreaterThanOrEqualTo(1);
        assertThat(su().queryForObject("SELECT shown FROM alert_rollups_daily WHERE tenant_id = ? AND rule_id = 'controlled:caution'", Integer.class, c.tenant().id())).isEqualTo(3);
    }

    @Test
    void csoSeesTuningCandidatesAndSimulatesAndTheChangeIsAudited() {
        Clinic c = clinic();
        alerts(c, "ddi:cln34-noisy", "ddi", "moderate", "interruptive", 120, 115, "benefit_outweighs_risk");
        alerts(c, "ddi:cln34-quiet", "ddi", "minor", "advisory", 120, 10, "x");
        project(c);
        String op = platformLoginAndGetAccessToken(seedOperator("c34-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));

        ResponseEntity<Map> r = exchange("/internal/v1/cds/alert-analytics?week=" + c.day(), HttpMethod.GET, authed(op), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rules = (List<Map<String, Object>>) r.getBody().get("rules");
        Map<String, Object> noisy = rules.stream().filter(x -> "ddi:cln34-noisy".equals(x.get("ruleId"))).findFirst().orElseThrow();
        assertThat(noisy.get("tuningCandidate")).isEqualTo(true);
        assertThat(noisy.get("relaxable")).isEqualTo(true);
        assertThat(rules.stream().filter(x -> "ddi:cln34-quiet".equals(x.get("ruleId"))).findFirst().orElseThrow().get("tuningCandidate")).isEqualTo(false);
        assertThat(String.valueOf(r.getBody())).doesNotContain(c.tenant().id().toString());

        // a clinic user (staff token) is refused on the internal surface; an advisory floor breach is refused for the CSO
        assertThat(exchange("/internal/v1/cds/alert-analytics", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
        ResponseEntity<Map> below = exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST,
                authedJsonBody(op, Map.of("changes", List.of(Map.of("kind", "ddi", "severity", "major", "tier", "advisory")))), Map.class);
        assertThat(below.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<Map> sim = exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST,
                authedJsonBody(op, Map.of("changes", List.of(Map.of("kind", "ddi", "severity", "moderate", "tier", "advisory")))), Map.class);
        assertThat(sim.getStatusCode()).as("%s", sim.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) sim.getBody().get("interruptivePer20Rx")).doubleValue()).isLessThanOrEqualTo(((Number) sim.getBody().get("currentInterruptivePer20Rx")).doubleValue());

        // activation records the CSO, the reason and before/after of the changed rule
        try {
            List<Map<String, Object>> v1 = su().queryForList("SELECT kind, severity, tier FROM alert_tiers WHERE region = 'IN' AND version = 1");
            List<Map<String, Object>> next = v1.stream().map(x -> "ddi".equals(x.get("kind")) && "major".equals(x.get("severity"))
                    ? Map.<String, Object>of("kind", "ddi", "severity", "major", "tier", "required_decision") : x).toList();
            ResponseEntity<Map> ok = exchange("/internal/v1/clinical/alert-tiers/IN/versions", HttpMethod.POST,
                    authedJsonBody(op, Map.of("tiers", next, "csoAckRef", "CSO-C34", "reason", "override rate 96% over 4 weeks")), Map.class);
            assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
            String after = su().queryForObject("SELECT after::text FROM audit_log WHERE tenant_id IS NULL AND action = 'alert_tiers.version_activated' ORDER BY created_at DESC LIMIT 1", String.class);
            assertThat(after).contains("CSO-C34").contains("override rate 96%").contains("ddi:major").contains("interruptive").contains("required_decision");
        } finally {
            su().update("DELETE FROM alert_tier_versions WHERE version > 1");
            su().update("UPDATE alert_tier_versions SET status = 'active' WHERE version = 1");
        }
    }
}
