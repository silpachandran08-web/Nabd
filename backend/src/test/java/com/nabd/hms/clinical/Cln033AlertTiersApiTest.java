package com.nabd.hms.clinical;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

/**
 * CLN-033: alert tiers (only severe alerts interrupt), the one-warning decision endpoint, rx_alert_events, the CSO's
 * tier version switch, and the safety floor.
 *
 * TEST DATA ONLY: every product, ingredient and interaction pair is SYNTHETIC (ids t33- / in-t33-, knowledge base
 * SYNTHETIC-TEST-KB); severities and texts are placeholders, not clinical content. Deleted again after each test, and the
 * region's alert tiers go back to the seeded version 1.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln033AlertTiersApiTest extends ApiTestBase {

    private static final String LOAD = "/internal/v1/drug-master/interaction-imports";
    private static final String TIERS = "/internal/v1/clinical/alert-tiers/IN/versions";
    private static final String KB_LABEL = "SYNTHETIC-TEST-KB 2026-10";
    private static final String HEADER = "{\"kb\":\"SYNTHETIC-TEST-KB\",\"month\":\"2026-10\",\"region\":\"IN\",\"kind\":\"interactions\","
            + "\"duplicateIngredientSeverity\":\"moderate\"}";
    private static final AtomicInteger SEQ = new AtomicInteger(3300);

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
        dir = Files.createTempDirectory("tier-feeds");
        Object target = AopProxyUtils.getSingletonTarget(importService) != null ? AopProxyUtils.getSingletonTarget(importService) : importService;
        ReflectionTestUtils.setField(target, "feedDir", dir.toRealPath());
        clean();
        JdbcTemplate su = su();
        su.update("INSERT INTO drug_classes (id, name) VALUES ('t33-plain', 'T33 unmarked class')");
        for (String[] p : new String[][]{{"a", "Ca"}, {"b", "Cb"}, {"c", "Ma"}, {"d", "Mb"}, {"e", "Oa"}, {"f", "Ob"}, {"g", "Pa"}, {"h", "Pb"}}) {
            su.update("INSERT INTO ingredients (id, name, class_ids) VALUES (?, ?, '{}'::text[])", "t33-" + p[0], "t33 " + p[1]);
            su.update("INSERT INTO drug_master (id, region, kb_id, brand, strength, form, status, version) VALUES (?,'IN',?,?,'5 mg','tablet','active',1)",
                    "in-t33-" + p[0], "in-t33-" + p[0], p[1] + "-T33");
            su.update("INSERT INTO drug_ingredients (drug_id, ingredient_id, amount, unit) VALUES (?, ?, 5, 'mg')", "in-t33-" + p[0], "t33-" + p[0]);
        }
        operator = platformLoginAndGetAccessToken(seedOperator("kb33-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
    }

    @AfterEach
    void clean() {
        JdbcTemplate su = su();
        su.update("DELETE FROM drug_interaction_versions");
        su.update("DELETE FROM drug_ingredients WHERE drug_id LIKE 'in-t33-%'");
        su.update("DELETE FROM drug_master WHERE id LIKE 'in-t33-%'");
        su.update("DELETE FROM ingredients WHERE id LIKE 't33-%'");
        su.update("DELETE FROM drug_classes WHERE id LIKE 't33-%'");
        su.update("DELETE FROM alert_tier_versions WHERE version > 1"); // cascades to alert_tiers
        su.update("UPDATE alert_tier_versions SET status = 'active' WHERE version = 1");
    }

    private static String pair(String a, String b, String severity) {
        return "{\"type\":\"interaction\",\"a\":\"t33-" + a + "\",\"b\":\"t33-" + b + "\",\"severity\":\"" + severity + "\","
                + "\"mechanism\":\"TEST DATA mechanism text\",\"management\":\"TEST DATA management text\",\"sourceRef\":\"TEST-REF-33\"}";
    }

    /** a+b contraindicated, c+d major, e+f moderate. */
    private void activeKb() throws Exception {
        List<String> lines = new ArrayList<>(List.of(HEADER, pair("a", "b", "contraindicated"), pair("c", "d", "major"), pair("e", "f", "moderate")));
        Files.write(dir.resolve("kb.jsonl"), lines);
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
        SeededStaff doc = seedStaff(tenant, seedFullAccessRole(tenant.id()), "c33-" + n + "@a.com", "+9198033" + String.format("%05d", n), false);
        return new Clinic(tenant, doc, loginAndGetAccessToken(doc));
    }

    private String visit(Clinic c) {
        int n = SEQ.incrementAndGet();
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", "T33 Patient " + n, "phone", "+9199933" + String.format("%05d", n), "dob", String.valueOf(1940 + n % 60) + "-0" + (1 + n % 9) + "-1" + (n % 10), "gender", "male")), Map.class);
        assertThat(p.getStatusCode()).as(String.valueOf(p.getBody())).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> q = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", p.getBody().get("id"), "doctorId", c.doctor().id().toString())), Map.class);
        assertThat(q.getStatusCode()).as(String.valueOf(q.getBody())).isEqualTo(HttpStatus.CREATED);
        return (String) q.getBody().get("id");
    }

    private static Map<String, Object> line(String generic, String drugId) {
        return new HashMap<>(Map.of("drugName", generic, "drugId", drugId, "duration", "5 days"));
    }

    private ResponseEntity<Map> save(Clinic c, String entry, List<Map<String, Object>> items) {
        return exchange("/v1/clinical/prescriptions/" + entry, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
    }

    private ResponseEntity<Map> sign(Clinic c, String entry) {
        return exchange("/v1/clinical/prescriptions/" + entry + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
    }

    private ResponseEntity<Map> get(String token, String entry) {
        return exchange("/v1/clinical/prescriptions/" + entry, HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> decide(String token, String entry, Object itemId, String warningKey, String reason) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> body = new HashMap<>(Map.of("warningKey", warningKey, "reasonCode", reason));
        return exchange("/v1/clinical/prescriptions/" + entry + "/items/" + itemId + "/decisions", HttpMethod.POST,
                new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> tiersVersion(String token, String ack, List<Map<String, String>> rows) {
        Map<String, Object> body = new HashMap<>(Map.of("tiers", rows, "reason", "test activation"));
        if (ack != null) {
            body.put("csoAckRef", ack);
        }
        return exchange(TIERS, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private static List<Map> items(ResponseEntity<Map> rx) {
        return (List<Map>) rx.getBody().get("items");
    }

    private static Map ddi(ResponseEntity<Map> rx, int item) {
        List<Map> w = ((List<Map>) items(rx).get(item).get("warnings")).stream().filter(x -> "ddi".equals(x.get("kind"))).toList();
        assertThat(w).hasSize(1);
        return w.get(0);
    }

    private static String type(ResponseEntity<Map> r) {
        return r.getBody() == null ? "" : String.valueOf(r.getBody().get("type"));
    }

    private List<Map<String, Object>> events(Clinic c, String eventType) {
        return inTenantTx(c.tenant().id(), () -> jdbc.queryForList("SELECT payload::text AS p FROM outbox_events WHERE event_type = ? ORDER BY id", eventType))
                .stream().map(r -> { try { return (Map<String, Object>) objectMapper.readValue((String) r.get("p"), Map.class); } catch (Exception e) { throw new IllegalStateException(e); } }).toList();
    }

    // ── AC1 + AC4: contraindicated interrupts, decision needs a reason, stored with its provenance ──

    @Test
    void ac1ac4_aContraindictedPairIsInterruptiveSignWaitsForAReasonAndTheDecisionIsStoredWithItsRule() throws Exception {
        activeKb();
        Clinic c = clinic();
        String entry = visit(c);
        ResponseEntity<Map> saved = save(c, entry, List.of(line("Ca", "in-t33-a"), line("Cb", "in-t33-b")));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map w = ddi(saved, 1);
        assertThat(w).containsEntry("severity", "contraindicated").containsEntry("tier", "interruptive").containsEntry("resolved", false)
                .containsEntry("source", KB_LABEL).containsEntry("mechanism", "TEST DATA mechanism text");
        assertThat(w.get("matched")).isNotNull();
        assertThat((List) w.get("reasonOptions")).isNotEmpty();

        // dismissing the modal without a reason is nothing the server sees: the line stays unresolved and sign stays blocked
        assertThat(get(c.token(), entry).getBody().get("unresolvedWarnings")).isEqualTo(1);
        ResponseEntity<Map> refused = sign(c, entry);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(refused)).contains("warning-unresolved");

        Object itemId = items(saved).get(1).get("id");
        String key = (String) w.get("warningKey");
        ResponseEntity<Map> wrong = decide(c.token(), entry, itemId, key, "documentation_confirmed");
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(wrong)).endsWith("REASON_NOT_ALLOWED");
        assertThat(get(c.token(), entry).getBody().get("unresolvedWarnings")).isEqualTo(1);

        ResponseEntity<Map> ok = decide(c.token(), entry, itemId, key, "monitored_combination");
        assertThat(ok.getStatusCode()).as(String.valueOf(ok.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("warningKey", key).containsEntry("resolved", true);
        ResponseEntity<Map> after = get(c.token(), entry);
        assertThat(after.getBody().get("unresolvedWarnings")).isEqualTo(0);
        Map decision = (Map) ddi(after, 1).get("decision");
        assertThat(decision).containsEntry("reasonCode", "monitored_combination");
        assertThat(sign(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);

        // AC4: the stored decision carries rule, tier, versions, reason and clinician; the event row exists
        String stored = inTenantTx(c.tenant().id(), () -> jdbc.queryForObject(
                "SELECT overrides::text FROM prescription_items i JOIN prescriptions p ON p.id = i.prescription_id WHERE p.queue_entry_id = ? AND i.overrides::text LIKE '%monitored_combination%'",
                String.class, UUID.fromString(entry)));
        assertThat(stored).contains("\"tier\"", "interruptive", "ruleId", "ddi:", "kbVersion", KB_LABEL, "dictionaryVersion", c.doctor().id().toString());
        Map<String, Object> row = inTenantTx(c.tenant().id(), () -> jdbc.queryForMap(
                "SELECT rule_id, tier, decision, reason_code, decided_by, kb_version, dictionary_version FROM rx_alert_events WHERE kind = 'ddi'"));
        assertThat(row).containsEntry("tier", "interruptive").containsEntry("decision", "overridden").containsEntry("reason_code", "monitored_combination")
                .containsEntry("decided_by", c.doctor().id()).containsEntry("kb_version", KB_LABEL);
        assertThat((String) row.get("rule_id")).startsWith("ddi:");
        assertThat(row.get("dictionary_version")).isNotNull();
        List<Map<String, Object>> published = events(c, "clinical.rx_alert.decided.v1");
        assertThat(published).anySatisfy(e -> assertThat(e).containsEntry("tier", "interruptive").containsEntry("decision", "overridden")
                .containsEntry("reasonCode", "monitored_combination").containsEntry("tenantId", c.tenant().id().toString()));

        // another clinic cannot see the row (FORCE RLS)
        Clinic other = clinic();
        assertThat(inTenantTx(other.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM rx_alert_events", Integer.class))).isZero();
        // a signed prescription is no longer open to decisions
        assertThat(decide(c.token(), entry, itemId, key, "monitored_combination").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ── AC2: moderate shows inline and needs nothing ──

    @Test
    void ac2_aModeratePairIsAdvisoryNeedsNoReasonAndIsRecordedAsIgnoredAtSign() throws Exception {
        activeKb();
        Clinic c = clinic();
        String entry = visit(c);
        ResponseEntity<Map> saved = save(c, entry, List.of(line("Oa", "in-t33-e"), line("Ob", "in-t33-f")));
        Map w = ddi(saved, 1);
        assertThat(w).containsEntry("severity", "moderate").containsEntry("tier", "advisory").containsEntry("requiresDecision", false).containsEntry("resolved", true);
        assertThat((List) w.get("reasonOptions")).isEmpty();
        assertThat(saved.getBody().get("unresolvedWarnings")).isEqualTo(0);
        // an advisory warning takes no reason
        assertThat(decide(c.token(), entry, items(saved).get(1).get("id"), (String) w.get("warningKey"), "monitoring_arranged").getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(sign(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForList("SELECT DISTINCT decision FROM rx_alert_events WHERE tier = 'advisory'", String.class)))
                .containsExactly("ignored_advisory");
    }

    // ── AC3: the CSO moves 'major ddi' to required-decision; new warnings follow, old decisions stay valid ──

    @Test
    void ac3_aNewActiveVersionIsFollowedByNewWarningsAndOldDecisionsStayValid() throws Exception {
        activeKb();
        Clinic c = clinic();
        String old = visit(c);
        ResponseEntity<Map> saved = save(c, old, List.of(line("Ma", "in-t33-c"), line("Mb", "in-t33-d")));
        assertThat(ddi(saved, 1)).containsEntry("tier", "interruptive");
        assertThat(decide(c.token(), old, items(saved).get(1).get("id"), (String) ddi(saved, 1).get("warningKey"), "dose_adjusted").getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> tiers = exchange("/v1/clinical/alert-tiers", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(tiers.getBody().get("version")).isEqualTo(1);
        assertThat(((Map) tiers.getBody().get("reasons")).get("ddi")).isNotNull();
        assertThat((List<Map>) tiers.getBody().get("tiers")).anySatisfy(t -> assertThat(t).containsEntry("kind", "ddi").containsEntry("severity", "major").containsEntry("tier", "interruptive"));

        assertThat(tiersVersion(operator, null, List.of(Map.of("kind", "ddi", "severity", "major", "tier", "required_decision"))).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> below = tiersVersion(operator, "TEST-CSO-33", List.of(Map.of("kind", "ddi", "severity", "major", "tier", "advisory")));
        assertThat(below.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(below)).endsWith("TIER_BELOW_FLOOR");
        assertThat(tiersVersion(operator, "TEST-CSO-33", List.of(Map.of("kind", "ddi", "severity", "major", "tier", "required_decision"))).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        assertThat(exchange("/v1/clinical/alert-tiers", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("version")).isEqualTo(2);
        String fresh = visit(c);
        ResponseEntity<Map> second = save(c, fresh, List.of(line("Ma", "in-t33-c"), line("Mb", "in-t33-d")));
        assertThat(ddi(second, 1)).containsEntry("tier", "required_decision").containsEntry("requiresDecision", true).containsEntry("resolved", false);
        assertThat(sign(c, fresh).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // the decision made under version 1 still resolves its warning
        assertThat(get(c.token(), old).getBody().get("unresolvedWarnings")).isEqualTo(0);
        assertThat(sign(c, old).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── safety: no tier row, or no active version, behaves as today ──

    @Test
    void withNoActiveTierVersionTheBuiltInRulesApplyAndAContraindictedPairStillBlocksSigning() throws Exception {
        activeKb();
        su().update("UPDATE alert_tier_versions SET status = 'superseded'");
        Clinic c = clinic();
        String entry = visit(c);
        ResponseEntity<Map> saved = save(c, entry, List.of(line("Ca", "in-t33-a"), line("Cb", "in-t33-b")));
        assertThat(ddi(saved, 1)).containsEntry("requiresDecision", true).containsEntry("resolved", false);
        assertThat(sign(c, entry).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange("/v1/clinical/alert-tiers", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── only the visit's doctor (or an approver) records a decision ──

    @Test
    void aNurseWithClinicalEditCannotRecordADecision() throws Exception {
        activeKb();
        Clinic c = clinic();
        UUID nurseRole = seedRole(c.tenant().id(), "T33Nurse", false, new ModuleGrant("clinical", true, true, true, false, false, false, false));
        int n = SEQ.incrementAndGet();
        String nurse = loginAndGetAccessToken(seedStaff(c.tenant(), nurseRole, "n33-" + n + "@a.com", "+9198133" + String.format("%05d", n), false));
        String entry = visit(c);
        ResponseEntity<Map> saved = save(c, entry, List.of(line("Ca", "in-t33-a"), line("Cb", "in-t33-b")));
        ResponseEntity<Map> r = decide(nurse, entry, items(saved).get(1).get("id"), (String) ddi(saved, 1).get("warningKey"), "dose_adjusted");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(type(r)).endsWith("not-prescriber");
        assertThat(get(c.token(), entry).getBody().get("unresolvedWarnings")).isEqualTo(1);
    }

    // ── AC5: twenty typical GP prescriptions fire at most one interruptive alert ──

    @Test
    void ac5_twentyTypicalGpPrescriptionsFireAtMostOneInterruptiveAlert() throws Exception {
        activeKb();
        Clinic c = clinic();
        int interruptive = 0;
        for (int i = 0; i < 20; i++) {
            // paracetamol-like and antibiotic-like lines; every fourth one carries the moderate pair, which is inline only
            List<Map<String, Object>> lines = i % 4 == 0 ? List.of(line("Oa", "in-t33-e"), line("Ob", "in-t33-f"), line("Pa", "in-t33-g"))
                    : List.of(line("Pa", "in-t33-g"), line("Pb", "in-t33-h"));
            ResponseEntity<Map> saved = save(c, visit(c), lines);
            assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
            for (Map item : items(saved)) {
                interruptive += ((List<Map>) item.get("warnings")).stream().filter(w -> "interruptive".equals(w.get("tier"))).count();
            }
        }
        assertThat(interruptive).isLessThanOrEqualTo(1);
    }
}
