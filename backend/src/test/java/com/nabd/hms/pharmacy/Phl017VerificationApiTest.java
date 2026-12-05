package com.nabd.hms.pharmacy;

import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-017: the pharmacist's verification is a hard server-side gate before an in-house dispense; overrides need a reason; a refused line reaches the prescriber. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl017VerificationApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 400_000);

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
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

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p17" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-017 test")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    /** A drug master product (region IN) of one ingredient; schedule flags optional. */
    private String product(String ingredient, String strength, String form, String... schedule) {
        String id = "p17-" + SEQ.incrementAndGet();
        su().update("INSERT INTO ingredients (id, name) VALUES (?, ?) ON CONFLICT DO NOTHING", ingredient, ingredient);
        su().update("INSERT INTO drug_master (id, region, kb_id, brand, strength, form, schedule, status, version) VALUES (?, 'IN', ?, ?, ?, ?, ?::text[], 'active', 1)",
                id, id, "Brand " + id, strength, form, "{" + String.join(",", schedule) + "}");
        su().update("INSERT INTO drug_ingredients (drug_id, ingredient_id, amount, unit) VALUES (?, ?, 500, 'mg')", id, ingredient);
        return id;
    }

    private UUID item(Clinic c, String name, String drugId, String scheduleClass, int onHand) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", false, "price", 10.00,
                "taxRatePercent", 12, "scheduleClass", scheduleClass, "inHouse", true, "hsnCode", "3004")), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        su().update("UPDATE charge_catalogue SET drug_id = ? WHERE id = ?", drugId, id);
        if (onHand > 0) {
            inTenantTx(c.t(), () -> stock.receiveBatch(id, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(300),
                    new BigDecimal("12.00"), new BigDecimal("7.50"), onHand, null, null, null), c.staff().id(), "GRN").batchId());
        }
        return id;
    }

    /** Signs a one-line Rx for the coded product; returns {rxItemId, entryId} with the entry claimed. */
    private String[] signAndClaim(Clinic c, String drugId, boolean noSubstitution) {
        return signAndClaim(c, drugId, "Brand " + drugId);
    }

    private String[] signAndClaim(Clinic c, String drugId, String drugName) {
        boolean noSubstitution = false;
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Meera Nair", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        Map<String, Object> line = new HashMap<>(Map.of("drugName", drugName, "drugId", drugId, "dosage", "1 tab", "frequency", "BD", "duration", "5 days",
                "quantity", 10, "quantityUnit", "tablets"));
        if (noSubstitution) line.put("noSubstitution", true);
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(line))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((Map) ((List) saved.getBody().get("items")).get(0)).get("noSubstitution")).isEqualTo(noSubstitution);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new String[]{(String) ((Map) ((List) saved.getBody().get("items")).get(0)).get("id"), entry, patient};
    }

    private Map proposalLine(Clinic c, String entry) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/dispenses/proposal?worklistEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (Map) ((List) r.getBody().get("lines")).get(0);
    }

    private ResponseEntity<Map> dispense(Clinic c, String entry, String rxItem, UUID item, Object substitution) {
        Map<String, Object> line = new HashMap<>(Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", 10));
        if (substitution != null) line.put("substitution", substitution);
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(line))), Map.class);
    }


    private void allergy(Clinic c, String patient) {
        assertThat(exchange("/v1/clinical/patients/" + patient + "/allergies", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("substance", "Penicillin", "severity", "severe", "reaction", "anaphylaxis")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private ResponseEntity<Map> verify(Clinic c, String entry, String rxItem, UUID item, String decision, String reason) {
        Map<String, Object> d = new HashMap<>(Map.of("lineRef", rxItem, "decision", decision));
        if (item != null) d.put("itemId", item.toString());
        if (reason != null) d.put("reason", reason);
        return exchange("/v1/pharmacy/worklist/" + entry + "/verification", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineDecisions", List.of(d))), Map.class);
    }

    private ResponseEntity<Map> dispense(Clinic c, String entry, String rxItem, UUID item, int qty) {
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", qty)))), Map.class);
    }

    private static String slug(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    @Test
    void dispenseIsRefusedUntilVerifiedThenAllergyIsAnOverrideWithAReasonAndTheRecordShowsWhoAndWhen() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String amox = product("p17-amoxi", "500 mg", "capsule");
        UUID item = item(c, "Amoxicillin 500 mg", amox, "OTC", 40);
        String[] rx = signAndClaim(c, amox, "Amoxicillin 500 mg");
        allergy(c, rx[2]); // recorded after the doctor signed: only the pharmacist's check can still catch it

        ResponseEntity<Map> none = dispense(c, rx[1], rx[0], item, 5);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(none)).endsWith("verification-required");

        ResponseEntity<Map> check = exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification/check", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("lines", List.of(Map.of("lineRef", rx[0], "itemId", item.toString())))), Map.class);
        assertThat(check.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map alert = (Map) ((List) check.getBody().get("alerts")).get(0);
        assertThat(alert).containsEntry("kind", "allergy").containsEntry("severity", "severe").containsEntry("requiresDecision", true).containsEntry("lineRef", rx[0]);
        assertThat(su().queryForObject("SELECT count(*) FROM dispense_verifications WHERE tenant_id = ?", Integer.class, c.t())).isZero(); // check writes nothing

        ResponseEntity<Map> okOnAlert = verify(c, rx[1], rx[0], item, "ok", null);
        assertThat(okOnAlert.getStatusCode().value()).isEqualTo(422);
        assertThat(slug(okOnAlert)).endsWith("override-reason-required");
        ResponseEntity<Map> noReason = verify(c, rx[1], rx[0], item, "override", " ");
        assertThat(noReason.getStatusCode().value()).isEqualTo(422);
        assertThat(slug(noReason)).endsWith("override-reason-required");
        assertThat(dispense(c, rx[1], rx[0], item, 5).getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // failed attempts verified nothing

        ResponseEntity<Map> v = verify(c, rx[1], rx[0], item, "override", "Patient tolerated amoxicillin before; prescriber informed");
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(v.getBody().get("verifiedAt")).isNotNull();
        assertThat(((List<Map>) v.getBody().get("alerts"))).anyMatch(a -> "allergy".equals(a.get("kind")));

        ResponseEntity<Map> d = dispense(c, rx[1], rx[0], item, 5);
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        Map view = exchange("/v1/pharmacy/dispenses/" + d.getBody().get("dispenseId"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(view.get("verifiedBy")).isEqualTo(c.staff().id().toString());
        assertThat(view.get("verifiedAt")).isNotNull();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.verification.override'", Integer.class, c.t())).isEqualTo(1);
        Map row = su().queryForMap("SELECT decision, reason, alert_code FROM dispense_verification_decisions WHERE tenant_id = ?", c.t());
        assertThat(row).containsEntry("decision", "override");
        assertThat(String.valueOf(row.get("alert_code"))).startsWith("allergy:severe");

        // single use: the verification went with the first dispense, the rest of the prescription needs a new one
        ResponseEntity<Map> second = dispense(c, rx[1], rx[0], item, 5);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(second)).endsWith("verification-required");
    }

    @Test
    void aVerificationOfOneItemDoesNotCoverAnother() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("p17-para", "500 mg", "tablet");
        UUID itemA = item(c, "Paracetamol A", p, "OTC", 40), itemB = item(c, "Paracetamol B", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol A");
        assertThat(verify(c, rx[1], rx[0], itemA, "ok", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = dispense(c, rx[1], rx[0], itemB, 5);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).endsWith("verification-required");
        assertThat(dispense(c, rx[1], rx[0], itemA, 5).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void anAlertThatAppearsAfterVerificationBlocksTheDispense() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String amox = product("p17-amoxs", "500 mg", "capsule");
        UUID item = item(c, "Amoxicillin 250 mg", amox, "OTC", 40);
        String[] rx = signAndClaim(c, amox, "Amoxicillin 250 mg");
        assertThat(verify(c, rx[1], rx[0], item, "ok", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        allergy(c, rx[2]);
        ResponseEntity<Map> r = dispense(c, rx[1], rx[0], item, 5);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).endsWith("verification-stale");
    }

    @Test
    void aRefusedLineCannotBeDispensedAndTheReasonReachesThePrescriberInApp() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String amox = product("p17-amoxr", "500 mg", "capsule");
        UUID item = item(c, "Amoxicillin 125 mg", amox, "OTC", 40);
        String[] rx = signAndClaim(c, amox, "Amoxicillin 125 mg");
        allergy(c, rx[2]);
        ResponseEntity<Map> noReason = verify(c, rx[1], rx[0], null, "refuse", null);
        assertThat(noReason.getStatusCode().value()).isEqualTo(422);
        assertThat(verify(c, rx[1], rx[0], null, "refuse", "Severe penicillin allergy on file").getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> r = dispense(c, rx[1], rx[0], item, 5);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).endsWith("line-refused");

        ResponseEntity<List> mine = exchange("/v1/pharmacy/verification/refusals", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(mine.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map>) mine.getBody()).hasSize(1);
        assertThat(((List<Map>) mine.getBody()).get(0)).containsEntry("lineRef", rx[0]).containsEntry("reason", "Severe penicillin allergy on file")
                .containsEntry("prescriptionId", su().queryForObject("SELECT prescription_id::text FROM pharmacy_worklist_entries WHERE id = ?::uuid", String.class, rx[1]));
        String payload = su().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.verification.line_refused.v1'", String.class, c.t());
        assertThat(payload).contains("prescriberId").contains("reasonCode").doesNotContain("penicillin allergy");
    }

    @Test
    void verificationNeedsThePermissionAndInHouseModeAndStaysInItsTenant() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("p17-perm", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol P", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol P");
        UUID viewRole = seedRole(c.t(), "Pharm view", false, new com.nabd.hms.common.ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String view = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "p17v" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification", HttpMethod.POST, authedJsonBody(view, Map.of("lineDecisions",
                List.of(Map.of("lineRef", rx[0], "itemId", item.toString(), "decision", "ok")))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        Clinic other = clinic();
        assertThat(exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification", HttpMethod.POST, authedJsonBody(other.token(), Map.of("lineDecisions",
                List.of(Map.of("lineRef", rx[0], "itemId", item.toString(), "decision", "ok")))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "hybrid", "reason", "PHL-017 test")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineDecisions",
                List.of(Map.of("lineRef", rx[0], "itemId", item.toString(), "decision", "ok")))), Map.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.CONFLICT, HttpStatus.NOT_FOUND);
    }
}
