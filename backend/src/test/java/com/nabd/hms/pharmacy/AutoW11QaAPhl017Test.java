package com.nabd.hms.pharmacy;

import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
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

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A (wave 11): PHL-017 adversarial cases around the verification gate. See reports/auto-w11-qa-a-testcases.md (P17-xx). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW11QaAPhl017Test extends ApiTestBase {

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
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "q17" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-017 test")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    /** A drug master product (region IN) of one ingredient; schedule flags optional. */
    private String product(String ingredient, String strength, String form, String... schedule) {
        String id = "q17-" + SEQ.incrementAndGet();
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


    private ResponseEntity<Map> verifyKeyed(Clinic c, String entry, String key, Object body) {
        return exchange("/v1/pharmacy/worklist/" + entry + "/verification", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
    }

    private ResponseEntity<Map> dispenseKeyed(Clinic c, String entry, String rxItem, UUID item, int qty, String key, String ack) {
        Map<String, Object> line = new HashMap<>(Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", qty));
        if (ack != null) line.put("scheduleAckReason", ack);
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key,
                Map.of("worklistEntryId", entry, "lines", List.of(line))), Map.class);
    }

    private int count(String sql, Object... a) {
        return su().queryForObject(sql, Integer.class, a);
    }

    private Map line(String rx, UUID item, String decision, String reason) {
        Map<String, Object> d = new HashMap<>(Map.of("lineRef", rx, "decision", decision));
        if (item != null) d.put("itemId", item.toString());
        if (reason != null) d.put("reason", reason);
        return d;
    }

    private ResponseEntity<Map> verifyBody(Clinic c, String entry, List<Map> lines) {
        return exchange("/v1/pharmacy/worklist/" + entry + "/verification", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineDecisions", lines)), Map.class);
    }

    @Test
    void p1701_p1716_happyPathRecordsWhoAndWhenAndTheSameUserMayVerifyAndDispense() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-para", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q1", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol Q1");
        assertThat(verify(c, rx[1], rx[0], item, "ok", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> d = dispense(c, rx[1], rx[0], item, 5);
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        Map view = exchange("/v1/pharmacy/dispenses/" + d.getBody().get("dispenseId"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(view.get("verifiedBy")).isEqualTo(c.staff().id().toString());
        assertThat(view.get("verifiedAt")).isNotNull();
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.verification.recorded'", c.t())).isEqualTo(1);
        // P17-14: the entry is now (partially) dispensed; a verification of a fully dispensed entry is refused
        ResponseEntity<Map> rest = dispense(c, rx[1], rx[0], item, 5);
        assertThat(rest.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void p1702_p1703_malformedVerificationsAreFourHundredsNeverFiveHundreds() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-bad", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q2", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol Q2");
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], item, "maybe", null))).getStatusCode().value()).as("unknown decision").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], item, "ok", null), line(rx[0], item, "ok", null))).getStatusCode().value()).as("duplicate line").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], null, "ok", null))).getStatusCode().value()).as("ok without item").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of(line(UUID.randomUUID().toString(), item, "ok", null))).getStatusCode().value()).as("foreign line").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], UUID.randomUUID(), "ok", null))).getStatusCode().value()).as("unknown item").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of()).getStatusCode().value()).as("empty").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], item, "override", "x".repeat(501)))).getStatusCode().value()).as("reason 501").isEqualTo(400);
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], null, "refuse", "   "))).getStatusCode().value()).as("blank refuse reason").isEqualTo(422);
        assertThat(count("SELECT count(*) FROM dispense_verifications WHERE tenant_id = ?", c.t())).as("nothing recorded").isZero();
        // boundary: reason of exactly 500 chars on a refuse is accepted
        assertThat(verifyBody(c, rx[1], List.of(line(rx[0], null, "refuse", "r".repeat(500)))).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void p1704_penicillinAllergyWarnsForACephalosporinItem() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String cef = product("q17-cefalexin", "500 mg", "capsule");
        UUID item = item(c, "Cefalexin 500 mg", cef, "OTC", 40);
        String[] rx = signAndClaim(c, cef, "Cefalexin 500 mg");
        allergy(c, rx[2]);
        ResponseEntity<Map> chk = exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification/check", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("lines", List.of(Map.of("lineRef", rx[0], "itemId", item.toString())))), Map.class);
        assertThat((List<Map>) chk.getBody().get("alerts")).as("cross-reactivity alert").anyMatch(a -> "allergy".equals(a.get("kind")) && Boolean.TRUE.equals(a.get("requiresDecision")));
    }

    @Test
    void p1705_anItemNotLinkedToTheDrugMasterStillGetsTheAllergyCheck() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String amox = product("q17-amoxu", "500 mg", "capsule");
        item(c, "Amoxicillin Q17 stocked", amox, "OTC", 40); // the stocked, linked item that makes the worklist entry
        UUID unmapped = item(c, "Mox 500 capsule", null, "OTC", 40); // a brand name the dictionary does not know, no drug master link
        String[] rx = signAndClaim(c, amox, "Amoxicillin 500 mg"); // the doctor prescribed amoxicillin (coded)
        allergy(c, rx[2]);
        ResponseEntity<Map> chk = exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification/check", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("lines", List.of(Map.of("lineRef", rx[0], "itemId", unmapped.toString())))), Map.class);
        assertThat(chk.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> alerts = (List<Map>) chk.getBody().get("alerts");
        ResponseEntity<Map> v = verify(c, rx[1], rx[0], unmapped, "ok", null);
        ResponseEntity<Map> d = v.getStatusCode() == HttpStatus.OK ? dispense(c, rx[1], rx[0], unmapped, 5) : null;
        System.out.println("QA-P17-05 alerts=" + alerts + " verifyStatus=" + v.getStatusCode() + " dispenseStatus=" + (d == null ? "n/a" : d.getStatusCode() + " " + d.getBody()));
        assertThat(alerts).as("penicillin-allergic patient, amoxicillin line, unmapped brand item: pharmacist must be alerted").anyMatch(a -> "allergy".equals(a.get("kind")));
    }

    @Test
    void p1706_p1707_replaysDoNotDoubleRecordOrDoubleDispense() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-rep", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q6", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol Q6");
        String key = UUID.randomUUID().toString();
        Map body = Map.of("lineDecisions", List.of(line(rx[0], item, "ok", null)));
        ResponseEntity<Map> a = verifyKeyed(c, rx[1], key, body);
        ResponseEntity<Map> b = verifyKeyed(c, rx[1], key, body);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(b.getBody().get("verificationId")).isEqualTo(a.getBody().get("verificationId"));
        assertThat(count("SELECT count(*) FROM dispense_verifications WHERE tenant_id = ?", c.t())).isEqualTo(1);
        String dk = UUID.randomUUID().toString();
        ResponseEntity<Map> d1 = dispenseKeyed(c, rx[1], rx[0], item, 5, dk, null);
        ResponseEntity<Map> d2 = dispenseKeyed(c, rx[1], rx[0], item, 5, dk, null);
        assertThat(d1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(d2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(d2.getBody().get("dispenseId")).isEqualTo(d1.getBody().get("dispenseId"));
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'dispense'", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isEqualTo(1);
    }

    @Test
    void p1708_quantityAboveThePrescribedIsRefusedEvenWhenVerified() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-qty", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q8", p, "OTC", 100);
        String[] rx = signAndClaim(c, p, "Paracetamol Q8");
        assertThat(verify(c, rx[1], rx[0], item, "ok", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = dispense(c, rx[1], rx[0], item, 11);
        assertThat(r.getStatusCode().is4xxClientError()).as("%s %s", r.getStatusCode(), r.getBody()).isTrue();
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isZero();
        // the refused attempt must not have used the verification up
        assertThat(dispense(c, rx[1], rx[0], item, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void p1709_aControlledScheduleLineStillNeedsItsOwnAcknowledgementAfterVerification() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-h1", "500 mg", "tablet");
        UUID item = item(c, "Antibiotic H1 Q9", p, "IN_H1", 40);
        String[] rx = signAndClaim(c, p, "Antibiotic H1 Q9");
        ResponseEntity<Map> v = verify(c, rx[1], rx[0], item, "ok", null);
        if (v.getStatusCode().value() == 422) { // the controlled-substance alert needs a decision
            v = verify(c, rx[1], rx[0], item, "override", "controlled schedule line checked against the prescription");
        }
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> bare = dispenseKeyed(c, rx[1], rx[0], item, 5, UUID.randomUUID().toString(), null);
        assertThat(bare.getStatusCode().is4xxClientError()).as("no schedule ack: %s %s", bare.getStatusCode(), bare.getBody()).isTrue();
        assertThat(String.valueOf(bare.getBody())).contains("schedule-ack-required");
        assertThat(dispenseKeyed(c, rx[1], rx[0], item, 5, UUID.randomUUID().toString(), "Second confirmation: dose and duration checked").getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void p1710_aRefusedLineCanBeClearedByALaterVerificationOfTheSameLine_probe() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String amox = product("q17-amoxrf", "500 mg", "capsule");
        UUID item = item(c, "Amoxicillin 500 mg Q10", amox, "OTC", 40);
        String[] rx = signAndClaim(c, amox, "Amoxicillin 500 mg Q10");
        allergy(c, rx[2]);
        assertThat(verify(c, rx[1], rx[0], null, "refuse", "Severe penicillin allergy").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> second = verify(c, rx[1], rx[0], item, "override", "second look, tolerated before");
        ResponseEntity<Map> d = second.getStatusCode() == HttpStatus.OK ? dispense(c, rx[1], rx[0], item, 5) : null;
        System.out.println("QA-P17-10 secondVerify=" + second.getStatusCode() + " dispense=" + (d == null ? "n/a" : d.getStatusCode()) + " refusalRows="
                + count("SELECT count(*) FROM dispense_verification_decisions WHERE tenant_id = ? AND decision = 'refuse'", c.t())
                + " outboxRefusals=" + count("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.verification.line_refused.v1'", c.t()));
        // Expectation (safety): the refusal row must remain as evidence whatever happens next.
        assertThat(count("SELECT count(*) FROM dispense_verification_decisions WHERE tenant_id = ? AND decision = 'refuse'", c.t())).isEqualTo(1);
    }

    @Test
    void p1711_aVerificationOfOneEntryDoesNotAuthoriseAnotherEntry() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-xa", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q11", p, "OTC", 100);
        String[] a = signAndClaim(c, p, "Paracetamol Q11");
        String[] b = signAndClaim(c, p, "Paracetamol Q11");
        assertThat(verify(c, a[1], a[0], item, "ok", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = dispense(c, b[1], b[0], item, 5);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).endsWith("verification-required");
    }

    @Test
    void p1712_twoParallelDispensesOnOneVerificationYieldExactlyOneDispense() throws Exception {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-par", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q12", p, "OTC", 100);
        String[] rx = signAndClaim(c, p, "Paracetamol Q12");
        assertThat(verify(c, rx[1], rx[0], item, "ok", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<ResponseEntity<Map>>> fs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            fs.add(ex.submit(() -> {
                go.await();
                return dispenseKeyed(c, rx[1], rx[0], item, 5, UUID.randomUUID().toString(), null);
            }));
        }
        go.countDown();
        List<Integer> codes = new ArrayList<>();
        for (var f : fs) codes.add(f.get().getStatusCode().value());
        ex.shutdown();
        System.out.println("QA-P17-12 codes=" + codes);
        assertThat(codes).as("no 5xx").noneMatch(x -> x >= 500);
        assertThat(codes.stream().filter(x -> x == 201).count()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'dispense'", c.t())).isEqualTo(1);
    }

    @Test
    void p1713_permissionsAndTenantScope() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-pm", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q13", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol Q13");
        UUID viewRole = seedRole(c.t(), "Pharm view Q", false, new com.nabd.hms.common.ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String view = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "q17v" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        Map chk = Map.of("lines", List.of(Map.of("lineRef", rx[0], "itemId", item.toString())));
        assertThat(exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification/check", HttpMethod.POST, authedJsonBody(view, chk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/verification/refusals", HttpMethod.GET, authed(view), Map.class).getStatusCode()).as("no clinical:view").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification/check", HttpMethod.POST, new HttpEntity<>(chk), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        Clinic other = clinic();
        assertThat(exchange("/v1/pharmacy/worklist/" + rx[1] + "/verification/check", HttpMethod.POST, authedJsonBody(other.token(), chk), Map.class).getStatusCode()).as("cross tenant").isEqualTo(HttpStatus.NOT_FOUND);
        // a second doctor of the same clinic does not see the first doctor's refusals; a refusal in one tenant is invisible in another
        assertThat(verify(c, rx[1], rx[0], null, "refuse", "Wrong strength").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<List> mine = exchange("/v1/pharmacy/verification/refusals", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(mine.getBody()).hasSize(1);
        String doc2 = loginAndGetAccessToken(ClinicianFixture.licensed(seedStaff(c.tenant(), seedRole(c.t(), "Doc2 Q" + SEQ.incrementAndGet(), true, fullGrant("clinical"), fullGrant("patients"), fullGrant("queue"), fullGrant("pharmacy")), "q17d" + SEQ.incrementAndGet() + "@q.com", phone(), false)));
        assertThat(exchange("/v1/pharmacy/verification/refusals", HttpMethod.GET, authed(doc2), List.class).getBody()).as("other doctor").isEmpty();
        assertThat(exchange("/v1/pharmacy/verification/refusals", HttpMethod.GET, authed(other.token()), List.class).getBody()).as("other tenant").isEmpty();
    }

    @Test
    void p1715_refusalAuditAndEventCarryNoFreeTextNorPatientName() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String p = product("q17-au", "500 mg", "tablet");
        UUID item = item(c, "Paracetamol Q15", p, "OTC", 40);
        String[] rx = signAndClaim(c, p, "Paracetamol Q15");
        assertThat(verify(c, rx[1], rx[0], null, "refuse", "SECRETREASON about Meera Nair").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.verification.refused'", c.t())).isEqualTo(1);
        String audit = String.valueOf(su().queryForList("SELECT * FROM audit_log WHERE tenant_id = ? AND action LIKE 'pharmacy.verification.%'", c.t()));
        assertThat(audit).doesNotContain("SECRETREASON").doesNotContain("Meera");
        String payload = su().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.verification.line_refused.v1'", String.class, c.t());
        assertThat(payload).doesNotContain("SECRETREASON").doesNotContain("Meera");
    }

    @Test
    void p1717_checkOfTenLinesIsUnderOneSecondAtP95() {
        autoVerifyDispense = false;
        Clinic c = clinic();
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Perf Patient", "phone", phone(),
                "dob", "1970-01-01", "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        List<Map<String, Object>> lines = new ArrayList<>();
        List<UUID> items = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String p = product("q17-perf" + i, "500 mg", "tablet");
            items.add(item(c, "Perf Drug " + i, p, "OTC", 50));
            lines.add(new HashMap<>(Map.of("drugName", "Perf Drug " + i, "drugId", p, "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", 10, "quantityUnit", "tablets")));
        }
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", lines)), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        List<Map> rxItems = (List<Map>) saved.getBody().get("items");
        List<Map> chk = new ArrayList<>();
        for (int i = 0; i < 10; i++) chk.add(Map.of("lineRef", rxItems.get(i).get("id"), "itemId", items.get(i).toString()));
        List<Long> ms = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            long t0 = System.nanoTime();
            ResponseEntity<Map> r = exchange("/v1/pharmacy/worklist/" + entry + "/verification/check", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines", chk)), Map.class);
            long t = (System.nanoTime() - t0) / 1_000_000;
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
            if (i > 0) ms.add(t); // first call warms the JVM
        }
        java.util.Collections.sort(ms);
        long p95 = ms.get((int) Math.ceil(ms.size() * 0.95) - 1);
        System.out.println("QA-P17-17 check 10 lines ms sorted=" + ms + " p95=" + p95);
        assertThat(p95).as("p95 of 10-line check").isLessThan(1000);
    }
}
