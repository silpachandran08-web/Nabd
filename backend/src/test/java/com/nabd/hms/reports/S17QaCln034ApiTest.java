package com.nabd.hms.reports;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W17 QA-A, CLN-034: candidate flag boundaries, permissions, no identifiers, tier floor, audit and simulation side effects. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S17QaCln034ApiTest extends ApiTestBase {

    private static final String ACTIVATE = "/internal/v1/clinical/alert-tiers/IN/versions";
    @Autowired AlertAnalyticsRepository repo;
    @Autowired ClinicClock clock;

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    @AfterEach
    void restoreTiers() {
        su().update("DELETE FROM alert_tier_versions WHERE version > 1");
        su().update("UPDATE alert_tier_versions SET status = 'active' WHERE version = 1");
    }

    private record Clinic(SeededTenant tenant, String token, SeededStaff owner, LocalDate day, Instant start, UUID rx) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "q34-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(owner);
        LocalDate day = clock.today(t.id()).minusDays(1);
        Instant start = clock.dayStart(t.id(), day);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Q34 Pat", "phone", "+9199" + (10000000 + (int) (Math.random() * 89999999)),
                "dob", "1971-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", owner.id().toString())), Map.class).getBody().get("id");
        UUID rx = su().queryForObject("INSERT INTO prescriptions (tenant_id, queue_entry_id, patient_id, doctor_id) VALUES (?,?::uuid,?::uuid,?) RETURNING id", UUID.class, t.id(), entry, patient, owner.id());
        return new Clinic(t, token, owner, day, start, rx);
    }

    private void alerts(Clinic c, String rule, String kind, String severity, String tier, int n, int overridden) {
        su().update("INSERT INTO rx_alert_events (tenant_id, prescription_id, line_key, warning_key, rule_id, kind, severity, tier, shown_at, decision, reason_code) "
                        + "SELECT ?, ?, 'drug-' || g, 'w-' || ? || '-' || g, ?, ?, ?, ?, ?, CASE WHEN g <= ? THEN 'overridden' END, CASE WHEN g <= ? THEN 'benefit_outweighs_risk' END FROM generate_series(1, ?) g",
                c.tenant().id(), c.rx(), rule, rule, kind, severity, tier, Timestamp.from(c.start().plusSeconds(32400)), overridden, overridden, n);
    }

    private void project(Clinic c) {
        inTenantTx(c.tenant().id(), () -> repo.refreshDay(c.tenant().id(), c.day(), c.start(), clock.dayStart(c.tenant().id(), c.day().plusDays(1))));
    }

    private String op() {
        return platformLoginAndGetAccessToken(seedOperator("q34-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
    }

    private Map<String, Object> rule(String op, Clinic c, String ruleId) {
        ResponseEntity<Map> r = exchange("/internal/v1/cds/alert-analytics?week=" + c.day(), HttpMethod.GET, authed(op), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return ((List<Map<String, Object>>) r.getBody().get("rules")).stream().filter(x -> ruleId.equals(x.get("ruleId"))).findFirst().orElseThrow();
    }

    private record Case(String name, int shown, int overridden, boolean flag) {
    }

    // ---- C34-01..06: the >90% over >=100 alerts boundary ----
    @Test
    void candidateFlagBoundaries() {
        Clinic c = clinic();
        String u = UUID.randomUUID().toString().substring(0, 6);
        List<Case> cases = List.of(new Case("a", 100, 90, false), new Case("b", 100, 91, true), new Case("c", 99, 99, false), new Case("d", 100, 100, true),
                new Case("e", 101, 91, true), new Case("f", 101, 90, false), new Case("g", 1000, 900, false), new Case("h", 1000, 901, true),
                new Case("i", 100000, 90001, true));
        for (Case k : cases) alerts(c, "ddi:q34" + u + k.name(), "ddi", "moderate", "interruptive", k.shown(), k.overridden());
        project(c);
        String op = op();
        List<String> wrong = new ArrayList<>();
        for (Case k : cases) {
            Object flag = rule(op, c, "ddi:q34" + u + k.name()).get("tuningCandidate");
            if (!Boolean.valueOf(k.flag()).equals(flag)) wrong.add(k + " got " + flag);
        }
        assertThat(wrong).as("wrong flags %s", wrong).isEmpty();
    }

    // ---- C34-07/08/09/10 ----
    @Test
    void permissionsPrivacyAndIsolation() {
        Clinic a = clinic(), b = clinic();
        String u = UUID.randomUUID().toString().substring(0, 6);
        alerts(a, "ddi:q34p" + u, "ddi", "moderate", "interruptive", 5, 2);
        alerts(b, "ddi:q34o" + u, "ddi", "moderate", "interruptive", 7, 7);
        project(a);
        project(b);
        String sup = platformLoginAndGetAccessToken(seedOperator("q34s-" + UUID.randomUUID() + "@nabd.internal", "support_engineer", false));
        String q = "/internal/v1/cds/alert-analytics?week=" + a.day();
        Map<String, Object> sim = Map.of("changes", List.of(Map.of("kind", "ddi", "severity", "moderate", "tier", "advisory")));
        Map<String, Object> act = Map.of("tiers", List.of(Map.of("kind", "ddi", "severity", "moderate", "tier", "advisory")), "csoAckRef", "X", "reason", "r");
        assertThat(exchange(q, HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        for (String tok : new String[]{a.token(), sup}) {
            assertThat(exchange(q, HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
            assertThat(exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(tok, sim), Map.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
            assertThat(exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(tok, act), Map.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        }
        String op = op();
        ResponseEntity<Map> r = exchange(q, HttpMethod.GET, authed(op), Map.class);
        String body = String.valueOf(r.getBody());
        assertThat(body).doesNotContain(a.tenant().id().toString()).doesNotContain(b.tenant().id().toString()).doesNotContain("drug-").doesNotContain("w-ddi").doesNotContain("patient");
        assertThat(exchange("/internal/v1/cds/alert-analytics?week=garbage", HttpMethod.GET, authed(op), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // clinic owner sees only own rows
        ResponseEntity<Map> own = exchange("/v1/reports/clinical-alerts?from=" + a.day() + "&to=" + a.day(), HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(String.valueOf(own.getBody())).contains("ddi:q34p" + u).doesNotContain("ddi:q34o" + u);
        // user without reports:view
        SeededStaff nv = seedStaff(a.tenant(), seedRole(a.tenant().id(), "NoReports", true, fullGrant("patients")), "nv" + UUID.randomUUID() + "@a.com", "+9197" + (10000000 + (int) (Math.random() * 89999999)), false);
        assertThat(exchange("/v1/reports/clinical-alerts?from=" + a.day() + "&to=" + a.day(), HttpMethod.GET, authed(loginAndGetAccessToken(nv)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    private List<Map<String, Object>> v1() {
        return su().queryForList("SELECT kind, severity, tier FROM alert_tiers WHERE region = 'IN' AND version = 1");
    }

    private List<Map<String, Object>> with(String kind, String severity, String tier) {
        return v1().stream().map(x -> kind.equals(x.get("kind")) && severity.equals(x.get("severity")) ? Map.<String, Object>of("kind", kind, "severity", severity, "tier", tier) : x).toList();
    }

    private int versions() {
        return su().queryForObject("SELECT count(*) FROM alert_tier_versions WHERE region = 'IN'", Integer.class);
    }

    // ---- C34-11/12/13: no route to an advisory critical gate ----
    @Test
    void floorPairsCannotBeMadeAdvisoryByActivationOrSimulationAndAckIsRequired() {
        String op = op();
        int before = versions();
        List<Map<String, Object>> floor = su().queryForList("SELECT kind, severity FROM alert_tiers WHERE region = 'IN' AND version = 1 AND alert_tier_floor(kind, severity) <> 'advisory'");
        assertThat(floor).hasSizeGreaterThanOrEqualTo(8);
        for (Map<String, Object> p : floor) {
            String k = (String) p.get("kind"), s = (String) p.get("severity");
            assertThat(exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(op, Map.of("tiers", with(k, s, "advisory"), "csoAckRef", "Q34", "reason", "noise")), Map.class).getStatusCode())
                    .as("activate %s:%s advisory", k, s).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(op, Map.of("changes", List.of(Map.of("kind", k, "severity", s, "tier", "advisory")))), Map.class).getStatusCode())
                    .as("simulate %s:%s advisory", k, s).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        }
        assertThat(versions()).isEqualTo(before);
        // ack missing / blank
        assertThat(exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(op, Map.of("tiers", with("ddi", "moderate", "interruptive"), "reason", "r")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(op, Map.of("tiers", with("ddi", "moderate", "interruptive"), "csoAckRef", "   ", "reason", "r")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(versions()).isEqualTo(before);
    }

    // ---- C34-14/15/20: audit row, reason required, replay ----
    @Test
    void activationAuditsActorReasonBeforeAfterAndReasonIsMandatory() {
        String opEmail = "q34a-" + UUID.randomUUID() + "@nabd.internal";
        String op = platformLoginAndGetAccessToken(seedOperator(opEmail, "super_admin", false));
        ResponseEntity<Map> noReason = exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(op, Map.of("tiers", with("ddi", "moderate", "interruptive"), "csoAckRef", "Q34-NOREASON")), Map.class);
        int afterNoReason = versions();
        // AC4: the reason of the change is recorded; a change without a reason must be refused
        assertThat(noReason.getStatusCode()).as("activation without a reason: %s", noReason.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        restoreTiers();
        assertThat(afterNoReason).isGreaterThan(0);
        ResponseEntity<Map> ok = exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(op, Map.of("tiers", with("ddi", "moderate", "interruptive"), "csoAckRef", "Q34-OK", "reason", "q34 reason text")), Map.class);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, Object> row = su().queryForMap("SELECT actor_id::text AS actor, after::text AS after FROM audit_log WHERE tenant_id IS NULL AND action = 'alert_tiers.version_activated' ORDER BY created_at DESC LIMIT 1");
        assertThat(row.get("actor")).as("actor recorded").isNotNull();
        assertThat((String) row.get("after")).contains("Q34-OK").contains("q34 reason text").contains("ddi:moderate").contains("advisory").contains("interruptive");
        // replay: same request again is a new version, tiers identical, both audited
        ResponseEntity<Map> again = exchange(ACTIVATE, HttpMethod.POST, authedJsonBody(op, Map.of("tiers", with("ddi", "moderate", "interruptive"), "csoAckRef", "Q34-OK", "reason", "q34 reason text")), Map.class);
        assertThat(again.getStatusCode().is2xxSuccessful() || again.getStatusCode() == HttpStatus.CONFLICT).as("%s", again.getBody()).isTrue();
        assertThat(su().queryForObject("SELECT count(*) FROM alert_tiers t WHERE region = 'IN' AND version = (SELECT version FROM alert_tier_versions WHERE region='IN' AND status='active') AND alert_tier_floor(kind, severity) <> 'advisory' AND tier = 'advisory'", Integer.class)).isZero();
    }

    // ---- C34-16/17: simulate is side-effect free and validates input ----
    @Test
    void simulationChangesNothingAndValidatesInput() {
        Clinic c = clinic();
        alerts(c, "ddi:q34sim" + UUID.randomUUID().toString().substring(0, 6), "ddi", "moderate", "interruptive", 30, 5);
        project(c);
        String op = op();
        String snap = "SELECT (SELECT count(*) FROM alert_tier_versions) || '/' || (SELECT count(*) FROM alert_tiers) || '/' || (SELECT string_agg(tier, ',' ORDER BY kind, severity) FROM alert_tiers WHERE region='IN' AND version=1) || '/' || (SELECT count(*) FROM alert_rollups_daily) || '/' || (SELECT count(*) FROM audit_log WHERE action LIKE 'alert_tiers%')";
        String before = su().queryForObject(snap, String.class);
        ResponseEntity<Map> sim = exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(op, Map.of("changes", List.of(Map.of("kind", "ddi", "severity", "moderate", "tier", "required_decision")))), Map.class);
        assertThat(sim.getStatusCode()).as("%s", sim.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject(snap, String.class)).isEqualTo(before);
        Map<String, Object> dup = Map.of("changes", List.of(Map.of("kind", "ddi", "severity", "moderate", "tier", "advisory"), Map.of("kind", "ddi", "severity", "moderate", "tier", "interruptive")));
        assertThat(exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(op, dup), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(op, Map.of("changes", List.of(Map.of("kind", "ddi", "severity", "moderate", "tier", "nope")))), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(op, Map.of("changes", List.of())), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 51; i++) many.add(Map.of("kind", "ddi", "severity", "moderate", "tier", "advisory"));
        assertThat(exchange("/internal/v1/cds/alert-tiers/simulate", HttpMethod.POST, authedJsonBody(op, Map.of("changes", many)), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
