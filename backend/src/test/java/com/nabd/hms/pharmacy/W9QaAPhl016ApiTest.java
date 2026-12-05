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

import static org.assertj.core.api.Assertions.assertThat;

/** W9 QA-A PHL-016 adversarial probes: no_substitution bypass, consent, controlled, isolation, replay. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W9QaAPhl016ApiTest extends ApiTestBase {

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
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "qa16" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "W9QaA")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    /** A drug master product (region IN) of one ingredient; schedule flags optional. */
    private String product(String ingredient, String strength, String form, String... schedule) {
        String id = "qa16-" + SEQ.incrementAndGet();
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
        return signAndClaim(c, drugId, noSubstitution, true);
    }

    private String[] signAndClaim(Clinic c, String drugId, boolean noSubstitution, boolean coded) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Meera Nair", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        Map<String, Object> line = new HashMap<>(Map.of("drugName", "Brand " + drugId, "dosage", "1 tab", "frequency", "BD", "duration", "5 days",
                "quantity", 10, "quantityUnit", "tablets"));
        if (coded) line.put("drugId", drugId);
        if (noSubstitution) line.put("noSubstitution", true);
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(line))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((Map) ((List) saved.getBody().get("items")).get(0)).get("noSubstitution")).isEqualTo(noSubstitution);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new String[]{(String) ((Map) ((List) saved.getBody().get("items")).get(0)).get("id"), entry};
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


    private int dispenses(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM dispenses WHERE tenant_id = ?", Integer.class, c.t());
    }

    private static final Map<String, Object> CONSENT = Map.of("consent", true, "reason", "Brand out of stock");

    @Test
    void p1_happyPathAuditsTheSubstitution() {
        Clinic c = clinic();
        String brand = product("qa-a1", "10 mg", "tablet"), generic = product("qa-a1", "10 mg", "tablet");
        UUID brandItem = item(c, "Brand Q1", brand, "OTC", 0), genericItem = item(c, "Generic Q1", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);
        ResponseEntity<Map> ok = dispense(c, rx[1], rx[0], genericItem, CONSENT);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        String audit = su().queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.dispensed' ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(audit).contains("substitutions").contains(genericItem.toString()).contains(brandItem.toString());
        assertThat(su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?", Integer.class, genericItem)).isEqualTo(15);
    }

    @Test
    void p2_noSubstitutionCannotBeBypassedWithOrWithoutTheSubstitutionBlock_nothingDispensed() {
        Clinic c = clinic();
        String brand = product("qa-a2", "20 mg", "capsule"), generic = product("qa-a2", "20 mg", "capsule");
        item(c, "Brand Q2", brand, "OTC", 0);
        UUID genericItem = item(c, "Generic Q2", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, true);
        assertThat(dispense(c, rx[1], rx[0], genericItem, CONSENT).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dispense(c, rx[1], rx[0], genericItem, null).getStatusCode()).as("no block at all").isEqualTo(HttpStatus.CONFLICT);
        assertThat(dispenses(c)).isZero();
        assertThat(su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?", Integer.class, genericItem)).isEqualTo(25);
    }

    /** Signs a two-line Rx: line 0 coded to the product, line 1 free text (no drug master id) with noSubstitution set; claims the entry. */
    private String[] signMixed(Clinic c, String drugId) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Meera Nair", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        Map<String, Object> coded = new HashMap<>(Map.of("drugName", "Brand " + drugId, "drugId", drugId, "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", 10, "quantityUnit", "tablets"));
        Map<String, Object> free = new HashMap<>(Map.of("drugName", "Brand Free Text " + SEQ.get(), "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", 10, "quantityUnit", "tablets", "noSubstitution", true));
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(coded, free))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> items = (List<Map>) saved.getBody().get("items");
        return new String[]{(String) items.get(0).get("id"), (String) items.get(1).get("id"), entry};
    }

    @Test
    void p3_freeTextLineMarkedNoSubstitution_anotherItemIsNotDispensed() {
        Clinic c = clinic();
        String brand = product("qa-a3", "20 mg", "capsule");
        UUID brandItem = item(c, "Brand Q3", brand, "OTC", 30);
        UUID otherDrug = item(c, "Some other drug Q3", product("qa-a3x", "20 mg", "capsule"), "OTC", 25);
        String[] rx = signMixed(c, brand);
        Map<String, Object> l0 = Map.of("prescriptionItemId", rx[0], "itemId", brandItem.toString(), "qty", 10);
        Map<String, Object> l1 = Map.of("prescriptionItemId", rx[1], "itemId", otherDrug.toString(), "qty", 10);
        ResponseEntity<Map> r = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", rx[2], "lines", List.of(l0, l1))), Map.class);
        assertThat(r.getStatusCode()).as("free-text line flagged no_substitution filled with an arbitrary item, no consent: %s", r.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dispenses(c)).isZero();
    }

    @Test
    void p4_controlledNeverSubstitutedEvenWhenConsentIsSent() {
        Clinic c = clinic();
        String brand = product("qa-a4", "50 mg", "capsule", "H1"), generic = product("qa-a4", "50 mg", "capsule");
        item(c, "Brand Q4", brand, "IN_H1", 0);
        UUID plainGeneric = item(c, "Generic Q4", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);
        assertThat(dispense(c, rx[1], rx[0], plainGeneric, CONSENT).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // an uncontrolled brand substituted by a controlled-class item of the same ingredient
        String b2 = product("qa-a4b", "50 mg", "capsule"), ctl = product("qa-a4b", "50 mg", "capsule", "H1");
        item(c, "Brand Q4b", b2, "OTC", 0);
        UUID ctlItem = item(c, "Ctl Q4b", ctl, "IN_H1", 25);
        String[] rx2 = signAndClaim(c, b2, false);
        assertThat(dispense(c, rx2[1], rx2[0], ctlItem, CONSENT).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dispenses(c)).isZero();
    }

    @Test
    void p5_consentReasonValidation_andSubstitutionBlockOnPlainLine() {
        Clinic c = clinic();
        String brand = product("qa-a5", "5 mg", "tablet"), generic = product("qa-a5", "5 mg", "tablet");
        UUID brandItem = item(c, "Brand Q5", brand, "OTC", 30), genericItem = item(c, "Generic Q5", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);
        assertThat(dispense(c, rx[1], rx[0], genericItem, Map.of("consent", true, "reason", "x".repeat(201))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispense(c, rx[1], rx[0], genericItem, Map.of("reason", "r")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispense(c, rx[1], rx[0], brandItem, CONSENT).getStatusCode()).as("consent flag on the prescribed item").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispenses(c)).isZero();
        assertThat(dispense(c, rx[1], rx[0], brandItem, null).getStatusCode()).as("the prescribed brand in stock needs no consent").isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT count(*) FROM dispense_lines WHERE tenant_id = ? AND substitution_consent IS NOT NULL", Integer.class, c.t())).isZero();
    }

    @Test
    void p6_signedLineCannotHaveItsNoSubstitutionFlagChanged() {
        Clinic c = clinic();
        String brand = product("qa-a6", "5 mg", "tablet");
        item(c, "Brand Q6", brand, "OTC", 0);
        String[] rx = signAndClaim(c, brand, true);
        String qe = su().queryForObject("SELECT queue_entry_id::text FROM pharmacy_worklist_entries WHERE id = ?::uuid", String.class, rx[1]);
        Map<String, Object> line = new HashMap<>(Map.of("drugName", "Brand " + brand, "drugId", brand, "dosage", "1 tab", "frequency", "BD", "duration", "5 days",
                "quantity", 10, "quantityUnit", "tablets", "noSubstitution", false));
        ResponseEntity<Map> r = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(line))), Map.class);
        assertThat(r.getStatusCode().is4xxClientError()).as("edit of a signed Rx: %s", r.getBody()).isTrue();
        assertThat(su().queryForObject("SELECT no_substitution FROM prescription_items WHERE id = ?::uuid", Boolean.class, rx[0])).isTrue();
    }

    @Test
    void p7_permissionAbsentIs403_hybridIs409() {
        Clinic c = clinic();
        String brand = product("qa-a7", "5 mg", "tablet");
        UUID brandItem = item(c, "Brand Q7", brand, "OTC", 0);
        UUID viewRole = seedRole(c.t(), "Pharm view", false, new com.nabd.hms.common.ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String view = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "qa16v" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(exchange("/v1/pharmacy/items/" + brandItem + "/equivalents", HttpMethod.GET, authed(view), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBody(view, Map.of("worklistEntryId", UUID.randomUUID().toString(), "lines", List.of(Map.of("prescriptionItemId", UUID.randomUUID().toString(), "itemId", brandItem.toString(), "qty", 1)))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void p8_crossTenantAndUnknownIds() {
        Clinic a = clinic(), b = clinic();
        String brand = product("qa-a8", "5 mg", "tablet"), generic = product("qa-a8", "5 mg", "tablet");
        item(a, "Brand Q8", brand, "OTC", 0);
        UUID otherTenantGeneric = item(b, "Generic Q8 other", generic, "OTC", 25);
        assertThat(exchange("/v1/pharmacy/items/" + UUID.randomUUID() + "/equivalents", HttpMethod.GET, authed(a.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        String[] rx = signAndClaim(a, brand, false);
        ResponseEntity<Map> r = dispense(a, rx[1], rx[0], otherTenantGeneric, CONSENT);
        assertThat(r.getStatusCode().is4xxClientError()).as("%s", r.getBody()).isTrue();
        assertThat(dispense(a, rx[1], rx[0], UUID.randomUUID(), CONSENT).getStatusCode().is4xxClientError()).isTrue();
        assertThat(dispense(b, rx[1], rx[0], otherTenantGeneric, CONSENT).getStatusCode().is4xxClientError()).as("other tenant uses A's worklist entry").isTrue();
        assertThat(dispenses(a) + dispenses(b)).isZero();
        assertThat(su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?", Integer.class, otherTenantGeneric)).isEqualTo(25);
    }

    @Test
    void p9_replayWithSameIdempotencyKeyDispensesOnce() {
        Clinic c = clinic();
        String brand = product("qa-a9", "5 mg", "tablet"), generic = product("qa-a9", "5 mg", "tablet");
        item(c, "Brand Q9", brand, "OTC", 0);
        UUID genericItem = item(c, "Generic Q9", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);
        String key = UUID.randomUUID().toString();
        Map<String, Object> line = Map.of("prescriptionItemId", rx[0], "itemId", genericItem.toString(), "qty", 10, "substitution", CONSENT);
        Map<String, Object> body = Map.of("worklistEntryId", rx[1], "lines", List.of(line));
        ResponseEntity<Map> first = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> second = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode().is5xxServerError()).isFalse();
        assertThat(dispenses(c)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?", Integer.class, genericItem)).isEqualTo(15);
        // a new key on the dispensed entry is refused, not double-dispensed
        assertThat(dispense(c, rx[1], rx[0], genericItem, CONSENT).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dispenses(c)).isEqualTo(1);
    }
}
