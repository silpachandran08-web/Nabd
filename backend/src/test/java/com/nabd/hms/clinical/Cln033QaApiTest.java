package com.nabd.hms.clinical;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CLN-033 independent QA (not written by the engineer). Probes the safety floor, the decision endpoint's authz and
 * idempotency, PHI in audit and events, RLS, region and tenant isolation, and the replay metric of AC5.
 *
 * TEST DATA ONLY: every product, ingredient and pair is SYNTHETIC (ids q33- / in-q33-, knowledge base SYNTHETIC-TEST-KB).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln033QaApiTest extends ApiTestBase {

    private static final String LOAD = "/internal/v1/drug-master/interaction-imports";
    private static final String TIERS = "/internal/v1/clinical/alert-tiers/%s/versions";
    private static final String HEADER = "{\"kb\":\"SYNTHETIC-TEST-KB\",\"month\":\"2026-10\",\"region\":\"IN\",\"kind\":\"interactions\","
            + "\"duplicateIngredientSeverity\":\"moderate\"}";
    private static final AtomicInteger SEQ = new AtomicInteger(7300);

    @Autowired DrugMasterImportService importService;

    private Path dir;
    private String operator;

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    @BeforeEach
    void setUp() throws Exception {
        dir = Files.createTempDirectory("tier-qa-feeds");
        Object target = AopProxyUtils.getSingletonTarget(importService) != null ? AopProxyUtils.getSingletonTarget(importService) : importService;
        ReflectionTestUtils.setField(target, "feedDir", dir.toRealPath());
        clean();
        JdbcTemplate su = su();
        for (String[] p : new String[][]{{"a", "Qa"}, {"b", "Qb"}, {"c", "Qc"}, {"d", "Qd"}, {"e", "Qe"}, {"f", "Qf"}}) {
            su.update("INSERT INTO ingredients (id, name, class_ids) VALUES (?, ?, '{}'::text[])", "q33-" + p[0], "q33 " + p[1]);
            su.update("INSERT INTO drug_master (id, region, kb_id, brand, strength, form, status, version) VALUES (?,'IN',?,?,'5 mg','tablet','active',1)",
                    "in-q33-" + p[0], "in-q33-" + p[0], p[1] + "-Q33");
            su.update("INSERT INTO drug_ingredients (drug_id, ingredient_id, amount, unit) VALUES (?, ?, 5, 'mg')", "in-q33-" + p[0], "q33-" + p[0]);
        }
        operator = platformLoginAndGetAccessToken(seedOperator("qa33-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
    }

    @AfterEach
    void clean() {
        JdbcTemplate su = su();
        try {
            su.execute("ALTER TABLE IF EXISTS alert_tiers_qa_hidden RENAME TO alert_tiers");
        } catch (Exception ignored) {
            // not renamed
        }
        su.update("DELETE FROM drug_interaction_versions");
        su.update("DELETE FROM drug_ingredients WHERE drug_id LIKE 'in-q33-%'");
        su.update("DELETE FROM drug_master WHERE id LIKE 'in-q33-%'");
        su.update("DELETE FROM ingredients WHERE id LIKE 'q33-%'");
        su.update("DELETE FROM alert_tier_versions WHERE version > 1");
        su.update("UPDATE alert_tier_versions SET status = 'active' WHERE version = 1");
    }

    private static String pair(String a, String b, String severity) {
        return "{\"type\":\"interaction\",\"a\":\"q33-" + a + "\",\"b\":\"q33-" + b + "\",\"severity\":\"" + severity + "\","
                + "\"mechanism\":\"TEST DATA mechanism text\",\"management\":\"TEST DATA management text\",\"sourceRef\":\"TEST-REF-Q33\"}";
    }

    /** a+b contraindicated, c+d major, e+f moderate. */
    private void activeKb() throws Exception {
        Files.write(dir.resolve("kb.jsonl"), List.of(HEADER, pair("a", "b", "contraindicated"), pair("c", "d", "major"), pair("e", "f", "moderate")));
        ResponseEntity<Map> loaded = exchange(LOAD, HttpMethod.POST, authedJsonBody(operator, Map.of("feedUri", "file:kb.jsonl")), Map.class);
        assertThat(loaded.getStatusCode()).as(String.valueOf(loaded.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(exchange(LOAD + "/" + loaded.getBody().get("importId") + "/activate", HttpMethod.POST,
                authedJsonBody(operator, Map.of("csoAckRef", "TEST-CSO-ACK")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private record Clinic(SeededTenant tenant, SeededStaff doctor, String token) {
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        int n = SEQ.incrementAndGet();
        SeededStaff doc = seedStaff(tenant, seedFullAccessRole(tenant.id()), "q33-" + n + "@a.com", "+9198073" + String.format("%05d", n), false);
        return new Clinic(tenant, doc, loginAndGetAccessToken(doc));
    }

    private record Visit(String patientId, String entry, String patientName, String patientPhone) {
    }

    private Visit visit(Clinic c, String gender, String dob) {
        int n = SEQ.incrementAndGet();
        String name = "Zorblat " + letters(n) + " Quibble " + letters(n * 31);
        String phone = "+9199973" + String.format("%05d", n);
        // a distinct birth day per patient so the duplicate-patient check (name + dob) never answers 409; the year (the age) is kept
        dob = dob.substring(0, 5) + String.format("%02d-%02d", 1 + (n / 28) % 12, 1 + n % 28);
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", name, "phone", phone, "dob", dob, "gender", gender)), Map.class);
        assertThat(p.getStatusCode()).as(String.valueOf(p.getBody())).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", p.getBody().get("id"), "doctorId", c.doctor().id().toString())), Map.class);
        assertThat(q.getStatusCode()).as(String.valueOf(q.getBody())).isEqualTo(HttpStatus.CREATED);
        return new Visit((String) p.getBody().get("id"), (String) q.getBody().get("id"), name, phone);
    }

    private static String letters(int n) {
        StringBuilder b = new StringBuilder();
        for (int x = n * 7919 + 13; x > 0 || b.length() < 5; x /= 26) {
            b.append((char) ('a' + x % 26));
            if (x == 0) {
                break;
            }
        }
        return b.toString();
    }

    private static List<Map> allWarnings(ResponseEntity<Map> rx) {
        List<Map> out = new ArrayList<>();
        for (Map it : items(rx)) {
            out.addAll((List<Map>) it.get("warnings"));
        }
        return out;
    }

    private Visit visit(Clinic c) {
        return visit(c, "male", "1970-03-12");
    }

    private void allergy(Clinic c, Visit v, String substance, String severity) {
        ResponseEntity<Map> r = exchange("/v1/clinical/patients/" + v.patientId() + "/allergies", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("substance", substance, "severity", severity, "reaction", "rash")), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isIn(HttpStatus.OK, HttpStatus.CREATED);
    }

    private static Map<String, Object> line(String generic, String drugId) {
        Map<String, Object> m = new HashMap<>(Map.of("drugName", generic, "duration", "5 days"));
        if (drugId != null) {
            m.put("drugId", drugId);
        }
        return m;
    }

    private ResponseEntity<Map> save(Clinic c, Visit v, List<Map<String, Object>> items) {
        return exchange("/v1/clinical/prescriptions/" + v.entry(), HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
    }

    private ResponseEntity<Map> sign(Clinic c, Visit v) {
        return exchange("/v1/clinical/prescriptions/" + v.entry() + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
    }

    private ResponseEntity<Map> get(String token, Visit v) {
        return exchange("/v1/clinical/prescriptions/" + v.entry(), HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> decideWithKey(String token, String entry, Object itemId, Object warningKey, Object reason, String idemKey) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        if (idemKey != null) {
            h.set("Idempotency-Key", idemKey);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("warningKey", warningKey);
        body.put("reasonCode", reason);
        return exchange("/v1/clinical/prescriptions/" + entry + "/items/" + itemId + "/decisions", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> decide(String token, String entry, Object itemId, Object warningKey, Object reason) {
        return decideWithKey(token, entry, itemId, warningKey, reason, UUID.randomUUID().toString());
    }

    private ResponseEntity<Map> activate(String region, String ack, List<Map<String, String>> rows) {
        Map<String, Object> body = new HashMap<>(Map.of("tiers", rows));
        if (ack != null) {
            body.put("csoAckRef", ack);
        }
        return exchange(String.format(TIERS, region), HttpMethod.POST, authedJsonBody(operator, body), Map.class);
    }

    private static Map<String, String> row(String kind, String severity, String tier) {
        return Map.of("kind", kind, "severity", severity, "tier", tier);
    }

    private static List<Map> items(ResponseEntity<Map> rx) {
        return (List<Map>) rx.getBody().get("items");
    }

    private static List<Map> warnings(ResponseEntity<Map> rx, int item, String kind) {
        return ((List<Map>) items(rx).get(item).get("warnings")).stream().filter(x -> kind.equals(x.get("kind"))).toList();
    }

    private static String type(ResponseEntity<Map> r) {
        return r.getBody() == null ? "" : String.valueOf(r.getBody().get("type"));
    }

    private List<String> events(Clinic c, String eventType) {
        return inTenantTx(c.tenant().id(), () -> jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE event_type = ? ORDER BY id", String.class, eventType));
    }

    private int auditCount(Clinic c, String action) {
        return inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, c.tenant().id(), action));
    }

    // ── 1. SAFETY FLOOR ──────────────────────────────────────────────────────────

    @Test
    void floor_noGateThatExistsTodayCanBeMadeAdvisoryThroughTheActivationEndpoint() {
        String[][] floored = {{"allergy", "severe"}, {"pregnancy", "severe"}, {"pregnancy", "caution"}, {"controlled", "caution"},
                {"ddi", "contraindicated"}, {"ddi", "major"}, {"duplicate", "contraindicated"}, {"duplicate", "major"}};
        for (String[] f : floored) {
            ResponseEntity<Map> r = activate("IN", "QA-CSO", List.of(row(f[0], f[1], "advisory")));
            assertThat(r.getStatusCode()).as(f[0] + ":" + f[1] + " " + r.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(type(r)).endsWith("TIER_BELOW_FLOOR");
        }
        // one floored row hidden among legal ones still refuses the whole version
        assertThat(activate("IN", "QA-CSO", List.of(row("ddi", "moderate", "advisory"), row("ddi", "contraindicated", "advisory"))).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // nothing was activated by any refusal
        assertThat(su().queryForObject("SELECT count(*) FROM alert_tier_versions WHERE region = 'IN'", Integer.class)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT version FROM alert_tier_versions WHERE region = 'IN' AND status = 'active'", Integer.class)).isEqualTo(1);
    }

    @Test
    void floor_malformedActivationsAreRefusedAs4xxNeverAsVersions() {
        assertThat(activate("IN", "QA-CSO", List.of(row("ddi", "major", "bogus"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(activate("IN", "QA-CSO", List.of(row("nonsense", "major", "advisory"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(activate("IN", "QA-CSO", List.of(row("ddi", "major", "required_decision"), row("ddi", "major", "interruptive"))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(activate("IN", "QA-CSO", List.of()).getStatusCode().is4xxClientError()).isTrue();
        assertThat(activate("ZZ", "QA-CSO", List.of(row("ddi", "major", "required_decision"))).getStatusCode().is4xxClientError()).isTrue();
        assertThat(activate("IN", "   ", List.of(row("ddi", "major", "required_decision"))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(activate("IN", null, List.of(row("ddi", "major", "required_decision"))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(su().queryForObject("SELECT count(*) FROM alert_tier_versions", Integer.class)).isEqualTo(4); // the four seeded v1 only
    }

    @Test
    void floor_theDatabaseItselfRefusesAdvisoryBelowTheFloorAndOnlyOneVersionIsActive() {
        JdbcTemplate su = su();
        su.update("INSERT INTO alert_tier_versions (region, version, status, cso_ack_ref) VALUES ('IN', 90, 'superseded', 'QA')");
        for (String[] f : new String[][]{{"ddi", "contraindicated"}, {"allergy", "severe"}, {"controlled", "caution"}}) {
            assertThatThrownBy(() -> su.update("INSERT INTO alert_tiers (region, version, kind, severity, tier) VALUES ('IN', 90, ?, ?, 'advisory')", f[0], f[1]))
                    .as(f[0] + ":" + f[1]).rootCause().hasMessageContaining("alert_tiers_floor");
        }
        // a second active version of the region is impossible
        assertThatThrownBy(() -> su.update("UPDATE alert_tier_versions SET status = 'active' WHERE version = 90")).rootCause().hasMessageContaining("alert_tier_one_active");
        // the app role cannot write the reference tables at all
        assertThatThrownBy(() -> jdbc.update("INSERT INTO alert_tier_versions (region, version, status, cso_ack_ref) VALUES ('IN', 91, 'active', 'x')"))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.update("UPDATE alert_tiers SET tier = 'advisory'")).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM alert_tiers")).rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void floor_aTenantUserCannotActivateATierVersion() {
        Clinic c = clinic();
        ResponseEntity<Map> r = exchange(String.format(TIERS, "IN"), HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("csoAckRef", "X", "tiers", List.of(row("ddi", "major", "required_decision")))), Map.class);
        assertThat(r.getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        assertThat(su().queryForObject("SELECT count(*) FROM alert_tier_versions WHERE version > 1", Integer.class)).isZero();
    }

    @Test
    void floor_aVersionMissingEveryRowOrSupersededEverywhereStillBlocksContraindicatedSevereAllergyPregnancyAndControlled() throws Exception {
        activeKb();
        Clinic c = clinic();
        // v2 carries ONE unrelated row: every other (kind, severity) has no tier row
        assertThat(activate("IN", "QA-CSO", List.of(row("duplicate", "minor", "advisory"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        Visit v = visit(c, "female", "1995-01-01");
        allergy(c, v, "Penicillin", "severe");
        ResponseEntity<Map> saved = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b"),
                line("Amoxicillin-Penicillin combo", null), line("Doxycycline", null), line("Alprazolam", null)));
        assertThat(saved.getStatusCode()).as(String.valueOf(saved.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(warnings(saved, 1, "ddi")).hasSize(1);
        for (Map w : allWarnings(saved)) {
            if (List.of("ddi", "allergy", "pregnancy", "controlled").contains(w.get("kind")) && !"minor".equals(w.get("severity"))) {
                assertThat(w).as(w.get("kind") + ":" + w.get("severity")).containsEntry("requiresDecision", true).containsEntry("resolved", false);
            }
        }
        assertThat(saved.getBody().get("unresolvedWarnings")).isEqualTo(4);
        assertThat(sign(c, v).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // and with every version superseded
        su().update("UPDATE alert_tier_versions SET status = 'superseded'");
        assertThat(save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b"), line("Amoxicillin-Penicillin combo", null), line("Doxycycline", null),
                line("Alprazolam", null))).getBody().get("unresolvedWarnings")).isEqualTo(4);
        assertThat(sign(c, v).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void floor_whenTheTierTableCannotBeReadNothingIsSignedPastAContraindicatedPair() throws Exception {
        activeKb();
        Clinic c = clinic();
        Visit v = visit(c);
        ResponseEntity<Map> before = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.OK);
        su().execute("ALTER TABLE alert_tiers RENAME TO alert_tiers_qa_hidden");
        try {
            ResponseEntity<Map> saved = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
            // fail closed (an error) or the built-in rule (decision needed): never a lighter gate
            if (saved.getStatusCode().is2xxSuccessful()) {
                assertThat(warnings(saved, 1, "ddi").get(0)).containsEntry("requiresDecision", true).containsEntry("resolved", false);
            }
            ResponseEntity<Map> signed = sign(c, v);
            assertThat(signed.getStatusCode()).as(String.valueOf(signed.getBody())).isNotEqualTo(HttpStatus.OK);
        } finally {
            su().execute("ALTER TABLE alert_tiers_qa_hidden RENAME TO alert_tiers");
        }
        assertThat(get(c.token(), v).getBody().get("status")).isNotEqualTo("signed");
    }

    @Test
    void floor_otherRegionActivationDoesNotChangeTheClinicsRegionAndAStricterTierIsHonoured() throws Exception {
        activeKb();
        Clinic c = clinic();
        // SA activation: IN clinic keeps version 1 and its tiers
        assertThat(activate("SA", "QA-CSO", List.of(row("ddi", "major", "required_decision"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> tiers = exchange("/v1/clinical/alert-tiers", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(tiers.getBody().get("version")).isEqualTo(1);
        Visit v = visit(c);
        ResponseEntity<Map> saved = save(c, v, List.of(line("Qc", "in-q33-c"), line("Qd", "in-q33-d")));
        assertThat(warnings(saved, 1, "ddi").get(0)).containsEntry("tier", "interruptive");
        // IN activation making a moderate pair STRICTER (required_decision) blocks signing and takes a reason
        assertThat(activate("IN", "QA-CSO", List.of(row("ddi", "moderate", "required_decision"), row("ddi", "contraindicated", "interruptive"),
                row("ddi", "major", "interruptive"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        Visit v2 = visit(c);
        ResponseEntity<Map> s2 = save(c, v2, List.of(line("Qe", "in-q33-e"), line("Qf", "in-q33-f")));
        Map w = warnings(s2, 1, "ddi").get(0);
        assertThat(w).containsEntry("tier", "required_decision").containsEntry("requiresDecision", true).containsEntry("resolved", false);
        assertThat(sign(c, v2).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(decide(c.token(), v2.entry(), items(s2).get(1).get("id"), w.get("warningKey"), "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, v2).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** CLN-033-D1: a version that names only some pairs silently moves every other pair to the code baseline, which is
     * required_decision, never interruptive: the AC3 example (send only 'major ddi') takes the modal off a contraindicated pair. */
    @Disabled("CLN-033-D1 open: a tier version naming only some (kind, severity) rows silently moves every unnamed row to the code baseline, so a contraindicated pair drops from interruptive to required_decision")
    @Test
    void floor_aPartialVersionMustNotDemoteAnUntouchedInterruptiveTier() throws Exception {
        activeKb();
        Clinic c = clinic();
        ResponseEntity<Map> r = activate("IN", "QA-CSO", List.of(row("ddi", "major", "required_decision")));
        Visit v = visit(c);
        if (r.getStatusCode().is2xxSuccessful()) {
            ResponseEntity<Map> saved = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
            assertThat(warnings(saved, 1, "ddi").get(0)).as("contraindicated pair untouched by the CSO change").containsEntry("tier", "interruptive");
        } else {
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // refusing an incomplete set is the other safe answer
        }
    }

    // ── 2. DECISION ENDPOINT ─────────────────────────────────────────────────────

    @Test
    void decision_idempotentReplayRunsOnce_andAnotherKeyWithTheSameReasonChangesNothing() throws Exception {
        activeKb();
        Clinic c = clinic();
        Visit v = visit(c);
        ResponseEntity<Map> saved = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
        Object item = items(saved).get(1).get("id");
        Object key = warnings(saved, 1, "ddi").get(0).get("warningKey");
        String idem = UUID.randomUUID().toString();
        ResponseEntity<Map> first = decideWithKey(c.token(), v.entry(), item, key, "specialist_advice", idem);
        ResponseEntity<Map> replay = decideWithKey(c.token(), v.entry(), item, key, "specialist_advice", idem);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        // same key, other reason: refused, not applied
        ResponseEntity<Map> reused = decideWithKey(c.token(), v.entry(), item, key, "dose_adjusted", idem);
        assertThat(reused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // a fresh key with the identical decision is a no-op on the record
        assertThat(decide(c.token(), v.entry(), item, key, "specialist_advice").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(auditCount(c, "prescription.interaction_override")).isEqualTo(1);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM rx_alert_events WHERE kind = 'ddi'", Integer.class))).isEqualTo(1);
        assertThat(events(c, "clinical.rx_alert.decided.v1").stream().filter(p -> p.contains("\"overridden\"")).count()).isEqualTo(1);
        // a genuinely different reason replaces the decision: second audit row, still one analytics row, new reason
        assertThat(decide(c.token(), v.entry(), item, key, "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(auditCount(c, "prescription.interaction_override")).isEqualTo(2);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForList("SELECT reason_code FROM rx_alert_events WHERE kind = 'ddi'", String.class))).containsExactly("dose_adjusted");
        // no key at all: refused
        ResponseEntity<Map> none = decideWithKey(c.token(), v.entry(), item, key, "dose_adjusted", null);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void decision_reasonMustBelongToTheKindsList_andBadInputsAre4xxNot500() throws Exception {
        activeKb();
        Clinic c = clinic();
        Visit v = visit(c);
        ResponseEntity<Map> saved = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
        Object item = items(saved).get(1).get("id");
        Object key = warnings(saved, 1, "ddi").get(0).get("warningKey");
        for (String bad : new String[]{"prior_mild_reaction_only", "documentation_confirmed", "obstetric_consultation", "intended_combination", "nonsense", "SPECIALIST_ADVICE"}) {
            ResponseEntity<Map> r = decide(c.token(), v.entry(), item, key, bad);
            assertThat(r.getStatusCode()).as(bad).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
            assertThat(type(r)).as(bad).endsWith("REASON_NOT_ALLOWED");
        }
        assertThat(decide(c.token(), v.entry(), item, key, "").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(decide(c.token(), v.entry(), item, null, "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(decide(c.token(), v.entry(), item, "ddi:not a pair", "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(decide(c.token(), v.entry(), UUID.randomUUID(), key, "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(decide(c.token(), v.entry(), items(saved).get(0).get("id"), key, "dose_adjusted").getStatusCode()).as("the warning is on line 2, not line 1").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(decide(c.token(), UUID.randomUUID().toString(), item, key, "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(c.token(), v).getBody().get("unresolvedWarnings")).isEqualTo(1);
        assertThat(sign(c, v).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void decision_onlyThePrescriberDecides_aViewOnlyUserAndAnotherClinicAreRefused() throws Exception {
        activeKb();
        Clinic c = clinic();
        Visit v = visit(c);
        ResponseEntity<Map> saved = save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
        Object item = items(saved).get(1).get("id");
        Object key = warnings(saved, 1, "ddi").get(0).get("warningKey");
        UUID viewRole = seedRole(c.tenant().id(), "Q33View", false, new ModuleGrant("clinical", true, false, false, false, false, false, false));
        int n = SEQ.incrementAndGet();
        String viewer = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "qv33-" + n + "@a.com", "+9198173" + String.format("%05d", n), false));
        assertThat(decide(viewer, v.entry(), item, key, "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/clinical/alert-tiers", HttpMethod.GET, authed(viewer), Map.class).getStatusCode()).as("view-only may read the tiers").isEqualTo(HttpStatus.OK);
        UUID noneRole = seedRole(c.tenant().id(), "Q33None", false);
        int m = SEQ.incrementAndGet();
        String nobody = loginAndGetAccessToken(seedStaff(c.tenant(), noneRole, "qn33-" + m + "@a.com", "+9198273" + String.format("%05d", m), false));
        assertThat(exchange("/v1/clinical/alert-tiers", HttpMethod.GET, authed(nobody), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // another clinic's doctor, with the real ids of this clinic
        Clinic other = clinic();
        assertThat(decide(other.token(), v.entry(), item, key, "dose_adjusted").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(c.token(), v).getBody().get("unresolvedWarnings")).isEqualTo(1);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM rx_alert_events WHERE decision = 'overridden'", Integer.class))).isZero();
    }

    @Test
    void decision_duplicateLinesOfTheSameDrugNeedOneDecisionEach_andNeverFailWith500() {
        Clinic c = clinic();
        Visit v = visit(c);
        allergy(c, v, "Penicillin", "severe");
        ResponseEntity<Map> saved = save(c, v, List.of(line("Amoxicillin-Penicillin combo", null), line("Amoxicillin-Penicillin combo", null)));
        assertThat(saved.getStatusCode()).as(String.valueOf(saved.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody().get("unresolvedWarnings")).isEqualTo(2);
        Map w = warnings(saved, 0, "allergy").get(0);
        assertThat(w).containsEntry("tier", "interruptive");
        assertThat(decide(c.token(), v.entry(), items(saved).get(0).get("id"), w.get("warningKey"), "direct_supervision").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(c.token(), v).getBody().get("unresolvedWarnings")).isEqualTo(1);
        assertThat(sign(c, v).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(decide(c.token(), v.entry(), items(saved).get(1).get("id"), w.get("warningKey"), "direct_supervision").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, v).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── 3. AC4: stored decision, PHI, RLS ────────────────────────────────────────

    @Test
    void ac4_allergyPregnancyAndControlledDecisionsCarryRuleTierVersionsReasonAndClinician_withoutPatientData() throws Exception {
        Clinic c = clinic();
        Visit v = visit(c, "female", "1995-01-01");
        allergy(c, v, "Penicillin", "severe");
        ResponseEntity<Map> saved = save(c, v, List.of(line("Amoxicillin-Penicillin combo", null), line("Doxycycline", null), line("Alprazolam", null)));
        assertThat(saved.getBody().get("unresolvedWarnings")).isEqualTo(3);
        Map a = warnings(saved, 0, "allergy").get(0);
        Map p = warnings(saved, 1, "pregnancy").get(0);
        Map k = warnings(saved, 2, "controlled").get(0);
        assertThat(a).containsEntry("tier", "interruptive");
        assertThat(p).containsEntry("tier", "required_decision");
        assertThat(k).containsEntry("tier", "required_decision");
        assertThat(decide(c.token(), v.entry(), items(saved).get(0).get("id"), a.get("warningKey"), "direct_supervision").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(decide(c.token(), v.entry(), items(saved).get(1).get("id"), p.get("warningKey"), "obstetric_consultation").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(decide(c.token(), v.entry(), items(saved).get(2).get("id"), k.get("warningKey"), "documentation_confirmed").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sign(c, v).getStatusCode()).isEqualTo(HttpStatus.OK);

        List<Map<String, Object>> rows = inTenantTx(c.tenant().id(), () -> jdbc.queryForList(
                "SELECT rule_id, kind, severity, tier, decision, reason_code, decided_by, kb_version, dictionary_version FROM rx_alert_events ORDER BY kind"));
        assertThat(rows).hasSize(3);
        for (Map<String, Object> r : rows) {
            assertThat(r).containsEntry("decision", "overridden").containsEntry("decided_by", c.doctor().id());
            assertThat(r.get("dictionary_version")).isNotNull();
            assertThat(r.get("reason_code")).isNotNull();
            assertThat((String) r.get("rule_id")).isEqualTo(r.get("kind") + ":" + r.get("severity"));
        }
        // overrides JSON of every line
        List<String> overrides = inTenantTx(c.tenant().id(), () -> jdbc.queryForList(
                "SELECT i.overrides::text FROM prescription_items i JOIN prescriptions p ON p.id = i.prescription_id WHERE p.queue_entry_id = ? ORDER BY i.display_order", String.class, UUID.fromString(v.entry())));
        assertThat(overrides).hasSize(3).allSatisfy(o -> assertThat(o.replace("\": \"", "\":\"")).contains("\"tier\"", "\"ruleId\"", "\"dictionaryVersion\"", "\"by\":\"" + c.doctor().id() + "\"", "\"reasonCode\""));

        // no patient name or phone anywhere an audit row, an event or an analytics row is written
        String all = inTenantTx(c.tenant().id(), () -> String.join("\n",
                jdbc.queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ?", String.class, c.tenant().id()))
                + "\n" + String.join("\n", jdbc.queryForList("SELECT payload::text FROM outbox_events", String.class))
                + "\n" + String.join("\n", jdbc.queryForList("SELECT rule_id || '|' || coalesce(reason_code,'') || '|' || coalesce(kb_version,'') FROM rx_alert_events", String.class)));
        String digits = v.patientPhone().replace("+", "");
        assertThat(all).doesNotContain(v.patientName()).doesNotContain("Zorblat").doesNotContain(digits);
        // the event carries exactly the catalogue's fields and no allergen
        List<String> published = events(c, "clinical.rx_alert.decided.v1");
        assertThat(published).isNotEmpty().allSatisfy(e -> assertThat(e).doesNotContainIgnoringCase("penicillin").doesNotContain("warningKey").doesNotContain("lineKey"));
    }

    @Test
    void ac4_rxAlertEventsIsForcedRowLevelSecurityAndAnotherClinicCannotReadOrWriteIt() throws Exception {
        activeKb();
        Clinic c = clinic();
        Visit v = visit(c);
        save(c, v, List.of(line("Qa", "in-q33-a"), line("Qb", "in-q33-b")));
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM rx_alert_events", Integer.class))).isEqualTo(1);
        Map<String, Object> flags = su().queryForMap("SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname = 'rx_alert_events'");
        assertThat(flags).containsEntry("relrowsecurity", true).containsEntry("relforcerowsecurity", true);
        assertThat(su().queryForObject("SELECT count(*) FROM pg_policies WHERE tablename = 'rx_alert_events'", Integer.class)).isGreaterThanOrEqualTo(1);
        Clinic other = clinic();
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM rx_alert_events", Integer.class))).isZero();
        UUID prescription = su().queryForObject("SELECT prescription_id FROM rx_alert_events LIMIT 1", UUID.class);
        // WITH CHECK: a clinic cannot write a row for another clinic
        assertThatThrownBy(() -> inTenantTx(other.tenant().id(), () -> jdbc.update(
                "INSERT INTO rx_alert_events (tenant_id, prescription_id, line_key, warning_key, rule_id, kind, severity, tier) VALUES (?,?,'x','y','r','ddi','major','advisory')",
                c.tenant().id(), prescription))).rootCause().hasMessageContaining("row-level security");
        // and cannot update or delete another clinic's row (0 rows visible)
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.update("UPDATE rx_alert_events SET decision = 'overridden'"))).isZero();
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.update("DELETE FROM rx_alert_events"))).isZero();
        // the reference tables are the same for every clinic (no tenant column)
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM alert_tiers WHERE version = 1 AND region = 'IN'", Integer.class))).isEqualTo(14);
    }

    // ── 4. migration ─────────────────────────────────────────────────────────────

    /** CLN-033-D2: V3880 is plain CREATE FUNCTION / CREATE TABLE / INSERT, so a second apply fails (the project rule is
     * idempotent migrations, as V3870 does with IF NOT EXISTS). */
    @Disabled("CLN-033-D2 open: V3880 is not re-runnable (plain CREATE FUNCTION alert_tier_floor / CREATE TABLE / INSERT); the project rule is idempotent migrations")
    @Test
    void migration_v3880AppliesTwice() throws Exception {
        String sql = Files.readString(Path.of("../db/migrations/V3880__cln033_alert_tiers.sql"));
        try (java.sql.Connection con = superuserConnection()) {
            con.setAutoCommit(false);
            try (java.sql.Statement st = con.createStatement()) {
                st.execute(sql);
            } finally {
                con.rollback();
            }
        }
        assertThat(su().queryForObject("SELECT count(*) FROM alert_tier_versions WHERE version = 1", Integer.class)).isEqualTo(4);
    }

    // ── 5. AC5 replay with a non-vacuous negative control ────────────────────────

    @Test
    void ac5_twentyGpPrescriptionsWithRealisticWarningsFireAtMostOneInterruptive_andTheCounterSeesOneWhenItShould() throws Exception {
        activeKb();
        Clinic c = clinic();
        int interruptive = 0;
        int requiredDecision = 0;
        int advisory = 0;
        for (int i = 0; i < 20; i++) {
            boolean female = i % 3 == 0;
            Visit v = visit(c, female ? "female" : "male", female ? "1992-05-0" + (1 + i % 9) : "1980-05-0" + (1 + i % 9));
            if (i == 7) {
                allergy(c, v, "Penicillin", "severe"); // the one patient with a severe allergy receives the matching antibiotic
            }
            if (i % 5 == 1) {
                allergy(c, v, "Aspirin", "mild"); // mild allergies stay inline
            }
            List<Map<String, Object>> lines = new ArrayList<>(List.of(line("Paracetamol", null), line("Cetirizine", null)));
            if (i == 7) {
                lines.add(line("Amoxicillin-Penicillin combo", null));
            }
            if (i % 4 == 2) {
                lines.add(line("Qe", "in-q33-e"));
                lines.add(line("Qf", "in-q33-f")); // moderate pair: advisory
            }
            if (female && i % 6 == 0) {
                lines.add(line("Doxycycline", null)); // pregnancy caution: required_decision, not interruptive
            }
            ResponseEntity<Map> saved = save(c, v, lines);
            assertThat(saved.getStatusCode()).as(String.valueOf(saved.getBody())).isEqualTo(HttpStatus.OK);
            for (Map w : allWarnings(saved)) {
                switch (String.valueOf(w.get("tier"))) {
                    case "interruptive" -> interruptive++;
                    case "required_decision" -> requiredDecision++;
                    case "advisory" -> advisory++;
                    default -> throw new AssertionError("a warning without a tier: " + w);
                }
            }
        }
        assertThat(interruptive).as("interruptive alerts in 20 Rx").isEqualTo(1);
        assertThat(requiredDecision).as("the set also exercises required_decision").isGreaterThan(0);
        assertThat(advisory).as("and advisory").isGreaterThan(0);
    }
}
