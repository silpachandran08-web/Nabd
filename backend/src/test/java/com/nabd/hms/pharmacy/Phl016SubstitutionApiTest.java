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

/** PHL-016: substitute an equivalent stocked generic with consent, unless the prescriber forbade it; never a controlled class; In-house only. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl016SubstitutionApiTest extends ApiTestBase {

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
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p16" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-016 test")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    /** A drug master product (region IN) of one ingredient; schedule flags optional. */
    private String product(String ingredient, String strength, String form, String... schedule) {
        String id = "p16-" + SEQ.incrementAndGet();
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
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Meera Nair", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        Map<String, Object> line = new HashMap<>(Map.of("drugName", "Brand " + drugId, "drugId", drugId, "dosage", "1 tab", "frequency", "BD", "duration", "5 days",
                "quantity", 10, "quantityUnit", "tablets"));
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

    @Test
    void shortBrandOffersTheStockedEquivalentOnlyAndEquivalenceNeedsSameStrengthAndForm() {
        Clinic c = clinic();
        String brand = product("p16-atorva", "10 mg", "tablet"), generic = product("p16-atorva", "10 mg", "tablet");
        String otherStrength = product("p16-atorva", "20 mg", "tablet"), otherForm = product("p16-atorva", "10 mg", "capsule");
        UUID brandItem = item(c, "Brand A", brand, "OTC", 0);
        UUID genericItem = item(c, "Generic A", generic, "OTC", 25);
        item(c, "Strong A", otherStrength, "OTC", 25);
        item(c, "Capsule A", otherForm, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);

        Map line = proposalLine(c, rx[1]);
        assertThat(line.get("inStock")).isEqualTo(false);
        assertThat(line.get("noSubstitution")).isEqualTo(false);
        List<Map> subs = (List<Map>) line.get("substitutes");
        assertThat(subs).hasSize(1);
        assertThat(subs.get(0)).containsEntry("itemId", genericItem.toString()).containsEntry("name", "Generic A").containsEntry("onHand", 25);

        ResponseEntity<List> eq = exchange("/v1/pharmacy/items/" + brandItem + "/equivalents", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(eq.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(eq.getBody()).hasSize(1);
        assertThat(((List<Map>) exchange("/v1/pharmacy/items/" + brandItem + "/equivalents?drugMasterId=" + generic, HttpMethod.GET, authed(c.token()), List.class).getBody())
                .get(0)).containsEntry("itemId", genericItem.toString());
    }

    @Test
    void substitutionNeedsConsentAndReasonAndIsRecordedOnTheDispenseLine() {
        Clinic c = clinic();
        String brand = product("p16-metf", "500 mg", "tablet"), generic = product("p16-metf", "500 mg", "tablet");
        UUID brandItem = item(c, "Brand M", brand, "OTC", 0), genericItem = item(c, "Generic M", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);

        assertThat(String.valueOf(dispense(c, rx[1], rx[0], genericItem, null).getBody().get("type"))).endsWith("substitution-consent-required");
        assertThat(dispense(c, rx[1], rx[0], genericItem, Map.of("consent", false, "reason", "out of stock")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dispense(c, rx[1], rx[0], genericItem, Map.of("consent", true, "reason", " ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<Map> ok = dispense(c, rx[1], rx[0], genericItem, Map.of("consent", true, "reason", "Brand out of stock"));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        Map row = su().queryForMap("SELECT item_id, substituted_from_item_id, substitution_reason, substitution_consent FROM dispense_lines WHERE dispense_id = ?::uuid", ok.getBody().get("dispenseId"));
        assertThat(row).containsEntry("item_id", genericItem).containsEntry("substituted_from_item_id", brandItem)
                .containsEntry("substitution_reason", "Brand out of stock").containsEntry("substitution_consent", true);
        assertThat(su().queryForObject("SELECT charge_name FROM invoice_line_items WHERE invoice_id = ?::uuid LIMIT 1", String.class, ok.getBody().get("invoiceId")))
                .contains("Generic M");
        Map view = exchange("/v1/pharmacy/dispenses/" + ok.getBody().get("dispenseId"), HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(((Map) ((List) view.get("lines")).get(0))).containsEntry("substitutionConsent", true).containsEntry("substitutedFromItemId", brandItem.toString());
    }

    @Test
    void aNonEquivalentItemIsRefused() {
        Clinic c = clinic();
        String brand = product("p16-amlo", "5 mg", "tablet"), strong = product("p16-amlo", "10 mg", "tablet");
        item(c, "Brand L", brand, "OTC", 0);
        UUID strongItem = item(c, "Strong L", strong, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);
        ResponseEntity<Map> r = dispense(c, rx[1], rx[0], strongItem, Map.of("consent", true, "reason", "Brand out of stock"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody().get("type"))).endsWith("not-equivalent");
    }

    @Test
    void aLineMarkedNoSubstitutionOffersNoSubstituteAndRefusesOne() {
        Clinic c = clinic();
        String brand = product("p16-omep", "20 mg", "capsule"), generic = product("p16-omep", "20 mg", "capsule");
        item(c, "Brand O", brand, "OTC", 0);
        UUID genericItem = item(c, "Generic O", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, true);
        Map line = proposalLine(c, rx[1]);
        assertThat(line.get("noSubstitution")).isEqualTo(true);
        assertThat((List) line.get("substitutes")).isEmpty();
        ResponseEntity<Map> r = dispense(c, rx[1], rx[0], genericItem, Map.of("consent", true, "reason", "Brand out of stock"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody().get("type"))).endsWith("substitution-not-allowed");
    }

    @Test
    void controlledClassIsNeverOfferedOrAccepted() {
        Clinic c = clinic();
        String brand = product("p16-trama", "50 mg", "capsule", "H1"), generic = product("p16-trama", "50 mg", "capsule");
        UUID brandItem = item(c, "Brand T", brand, "IN_H1", 0);
        UUID genericItem = item(c, "Generic T", generic, "OTC", 25);
        String[] rx = signAndClaim(c, brand, false);
        assertThat((List) proposalLine(c, rx[1]).get("substitutes")).isEmpty();
        assertThat((List) exchange("/v1/pharmacy/items/" + brandItem + "/equivalents", HttpMethod.GET, authed(c.token()), List.class).getBody()).isEmpty();
        assertThat(dispense(c, rx[1], rx[0], genericItem, Map.of("consent", true, "reason", "Brand out of stock")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // a controlled-class candidate is not offered for an ordinary product either
        String plain = product("p16-trama2", "50 mg", "capsule"), ctl = product("p16-trama2", "50 mg", "capsule");
        UUID plainItem = item(c, "Plain T2", plain, "OTC", 0);
        item(c, "Controlled T2", ctl, "IN_H1", 25);
        assertThat((List) exchange("/v1/pharmacy/items/" + plainItem + "/equivalents", HttpMethod.GET, authed(c.token()), List.class).getBody()).isEmpty();
    }

    @Test
    void hybridTenantsDoNotGetSubstitution() {
        Clinic c = clinic();
        String brand = product("p16-cetz", "10 mg", "tablet");
        UUID brandItem = item(c, "Brand C", brand, "OTC", 0);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "hybrid", "reason", "PHL-016 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/items/" + brandItem + "/equivalents", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void anotherTenantsItemsAreNeverEquivalents() {
        Clinic a = clinic(), b = clinic();
        String brand = product("p16-lora", "10 mg", "tablet"), generic = product("p16-lora", "10 mg", "tablet");
        UUID brandItem = item(a, "Brand R", brand, "OTC", 0);
        item(b, "Generic R other tenant", generic, "OTC", 25);
        assertThat((List) exchange("/v1/pharmacy/items/" + brandItem + "/equivalents", HttpMethod.GET, authed(a.token()), List.class).getBody()).isEmpty();
        assertThat(exchange("/v1/pharmacy/items/" + brandItem + "/equivalents", HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
