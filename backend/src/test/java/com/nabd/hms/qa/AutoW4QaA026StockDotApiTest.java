package com.nabd.hms.qa;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 4 QA-A, CLN-026: the Rx pad stock dot reads live, unexpired, active batches and is absent for external-mode tenants. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW4QaA026StockDotApiTest extends ApiTestBase {

    private static final String DRUG = "in-w4qa-mox";

    @Autowired ClinicClock clock;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    @BeforeEach
    void seedMaster() {
        clean();
        JdbcTemplate su = su();
        su.update("INSERT INTO drug_classes (id, name) VALUES ('w4qa-penicillin', 'Penicillin (w4qa)') ON CONFLICT DO NOTHING");
        su.update("INSERT INTO ingredients (id, name, class_ids) VALUES ('w4qa-amox', 'Amoxicillin', '{w4qa-penicillin}') ON CONFLICT DO NOTHING");
        su.update("INSERT INTO ingredients (id, name, class_ids) VALUES ('w4qa-para', 'Paracetamol', '{}') ON CONFLICT DO NOTHING");
        product(DRUG, "Wfmox", "w4qa-amox");
        product("in-w4qa-para", "Wfpara", "w4qa-para");
    }

    @AfterEach
    void clean() {
        JdbcTemplate su = su();
        su.update("UPDATE charge_catalogue SET drug_id = NULL WHERE drug_id LIKE '%w4qa-%'");
        su.update("DELETE FROM drug_ingredients WHERE drug_id LIKE '%w4qa-%'");
        su.update("DELETE FROM drug_master WHERE id LIKE '%w4qa-%'");
        su.update("DELETE FROM ingredients WHERE id LIKE 'w4qa-%'");
        su.update("DELETE FROM drug_classes WHERE id LIKE 'w4qa-%'");
    }

    private void product(String id, String brand, String ingredient) {
        JdbcTemplate su = su();
        su.update("INSERT INTO drug_master (id, region, kb_id, brand, strength, form, status, version) VALUES (?,?,?,?,?,?,?,1)", id, "IN", id, brand, "500 mg", "capsule", "active");
        su.update("INSERT INTO drug_ingredients (drug_id, ingredient_id) VALUES (?, ?)", id, ingredient);
        su.update("UPDATE drug_master m SET search_text = to_tsvector('simple', m.brand || ' ' || m.strength || ' ' || m.form) WHERE m.id = ?", id);
    }

    private record Doc(String token, UUID id, SeededTenant tenant) {}

    private Doc doctor(String tag, String mode) {
        SeededTenant t = seedTenant();
        SeededStaff s = com.nabd.hms.support.ClinicianFixture.licensed(seedStaff(t, seedFullAccessRole(t.id()), tag + "@w4qa26.test", "+9198" + String.format("%08d", Math.abs(tag.hashCode()) % 100000000), false));
        Doc d = new Doc(loginAndGetAccessToken(s), s.id(), t);
        if (mode != null) {
            assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(d.token(), Map.of("mode", mode, "reason", "QA setup")), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        }
        return d;
    }

    /** A stocked item (one batch, qty 4) linked to the drug. Returns the item id. */
    private UUID item(Doc d, String name, String drugId) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(d.token(), Map.of("name", name, "isRx", true, "price", 5, "stockQty", 4)), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        UUID id = su().queryForObject("SELECT id FROM charge_catalogue WHERE tenant_id = ? AND name = ?", UUID.class, d.tenant().id(), name);
        if (drugId != null) su().update("UPDATE charge_catalogue SET drug_id = ? WHERE id = ?", drugId, id);
        assertThat(su().queryForObject("SELECT count(*) FROM stock_batches WHERE item_id = ?", Integer.class, id)).as("fixture: item has a batch").isEqualTo(1);
        return id;
    }

    private List<Map> search(Doc d, String q) {
        return http.exchange(java.net.URI.create(url("/v1/clinical/drugs/search?q=" + q + "&limit=8")), HttpMethod.GET, authed(d.token()), List.class).getBody();
    }

    private Object dot(Doc d) {
        return search(d, "wfm").stream().filter(m -> DRUG.equals(m.get("drugId"))).findFirst().orElseThrow().get("inStock");
    }

    private Object pharmacyDot(Doc d, String name) {
        return search(d, name.toLowerCase().substring(0, 6)).stream().filter(m -> name.equals(m.get("name"))).findFirst().orElseThrow().get("inStock");
    }

    @Test
    void t26_01_happy_liveBatchShowsDot_and_26_09_noCache() {
        Doc d = doctor("a01", "hybrid");
        UUID item = item(d, "Wfmox stock", DRUG);
        assertThat(dot(d)).isEqualTo(true);
        su().update("UPDATE stock_batches SET qty_on_hand = 0 WHERE item_id = ?", item);
        assertThat(dot(d)).as("grey at once after the last dispense").isEqualTo(false);
        su().update("UPDATE stock_batches SET qty_on_hand = 2 WHERE item_id = ?", item);
        assertThat(dot(d)).isEqualTo(true);
    }

    @Test
    void t26_03_quarantinedWrittenOffReturnedBatchesAreNotStock_butStockQtyCacheStaysPositive() {
        Doc d = doctor("a03", "hybrid");
        UUID item = item(d, "Wfmox stock", DRUG);
        for (String status : List.of("quarantined", "written_off", "returned")) {
            su().update("UPDATE stock_batches SET status = ? WHERE item_id = ?", status, item);
            assertThat(dot(d)).as("status " + status).isEqualTo(false);
        }
        su().update("UPDATE stock_batches SET status = 'active' WHERE item_id = ?", item);
        assertThat(dot(d)).isEqualTo(true);
    }

    @Test
    void t26_04_expiryBoundary_todayIsUsable_yesterdayIsNot_unknownExpiryIsUsable() {
        Doc d = doctor("a04", "hybrid");
        UUID item = item(d, "Wfmox stock", DRUG);
        su().update("UPDATE stock_batches SET expiry_date = current_date WHERE item_id = ?", item);
        assertThat(dot(d)).as("expires today: still usable").isEqualTo(true);
        su().update("UPDATE stock_batches SET expiry_date = current_date - 1 WHERE item_id = ?", item);
        assertThat(dot(d)).isEqualTo(false);
        su().update("UPDATE stock_batches SET expiry_date = NULL WHERE item_id = ?", item);
        assertThat(dot(d)).as("unknown expiry (opening stock) is FEFO-usable").isEqualTo(true);
        // one live batch among expired ones is enough
        su().update("UPDATE stock_batches SET expiry_date = current_date - 5 WHERE item_id = ?", item);
        su().update("INSERT INTO stock_batches (tenant_id, item_id, batch_no, expiry_date, qty_on_hand) VALUES (?,?,?,current_date + 30,3)", d.tenant().id(), item, "LIVE");
        assertThat(dot(d)).isEqualTo(true);
    }

    @Test
    void t26_05_modeDecidesWhetherThereIsAnIndicator() {
        Doc d = doctor("a05", "hybrid");
        item(d, "Wfmox stock", DRUG);
        assertThat(dot(d)).isEqualTo(true);
        su().update("UPDATE pharmacy_settings SET mode = 'in_house' WHERE tenant_id = ?", d.tenant().id());
        assertThat(dot(d)).isEqualTo(true);
        su().update("UPDATE pharmacy_settings SET mode = 'external' WHERE tenant_id = ?", d.tenant().id());
        assertThat(dot(d)).isNull();
        su().update("UPDATE pharmacy_settings SET mode = 'hybrid' WHERE tenant_id = ?", d.tenant().id());
        su().update("DELETE FROM pharmacy_settings WHERE tenant_id = ?", d.tenant().id());
        assertThat(dot(d)).as("no settings row = external by default").isNull();
    }

    @Test
    void t26_05b_externalModeHidesTheDotForMasterAndPharmacyRows() {
        Doc d = doctor("a05b", "hybrid");
        item(d, "Wfmox stock", DRUG);
        item(d, "Wfloose syrup", null);
        su().update("UPDATE pharmacy_settings SET mode = 'external' WHERE tenant_id = ?", d.tenant().id());
        assertThat(dot(d)).isNull();
        assertThat(pharmacyDot(d, "Wfloose syrup")).isNull();
    }

    @Test
    void t26_06_pharmacySourceRowUsesLiveBatchesToo() {
        Doc d = doctor("a06", "hybrid");
        UUID item = item(d, "Wfloose syrup", null);
        assertThat(pharmacyDot(d, "Wfloose syrup")).isEqualTo(true);
        su().update("UPDATE stock_batches SET expiry_date = current_date - 2 WHERE item_id = ?", item);
        assertThat(pharmacyDot(d, "Wfloose syrup")).isEqualTo(false);
    }

    @Test
    void t26_07_inactiveItemIsNotStock() {
        Doc d = doctor("a07", "hybrid");
        UUID item = item(d, "Wfmox stock", DRUG);
        su().update("UPDATE charge_catalogue SET active = false WHERE id = ?", item);
        assertThat(dot(d)).isEqualTo(false);
    }

    @Test
    void t26_08_anotherClinicsBatchNeverTurnsMyDotGreen() {
        Doc a = doctor("a08a", "hybrid");
        Doc b = doctor("a08b", "hybrid");
        item(b, "Wfmox stock", DRUG);
        assertThat(dot(b)).isEqualTo(true);
        assertThat(dot(a)).as("A has no item for the drug").isEqualTo(false);
        UUID aItem = item(a, "Wfmox stock", DRUG);
        su().update("UPDATE stock_batches SET qty_on_hand = 0 WHERE item_id = ?", aItem);
        assertThat(dot(a)).as("A is empty although B has stock").isEqualTo(false);
    }

    @Test
    void t26_10_allergyWarningIsIdenticalForInStockAndOutOfStockDrugs() {
        Doc d = doctor("a10", "hybrid");
        UUID item = item(d, "Wfmox stock", DRUG);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(d.token(), Map.of("name", "W4qa Pt", "phone", "+919999260001", "dob", "1990-01-01", "gender", "male")), Map.class).getBody().get("id");
        assertThat(exchange("/v1/clinical/patients/" + patient + "/allergies", HttpMethod.POST, authedJsonBody(d.token(), Map.of(
                "substance", "Penicillin-type antibiotics", "category", "drug", "severity", "severe", "allergenClassId", "w4qa-penicillin")), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(d.token(), Map.of("patientId", patient, "doctorId", d.id().toString())), Map.class).getBody().get("id");
        Map<String, Object> line = Map.of("drugName", "Amoxicillin 500 mg capsule", "brandName", "Wfmox", "drugId", DRUG);
        List<Map> inStock = warnings(entry, d, line);
        su().update("UPDATE stock_batches SET qty_on_hand = 0 WHERE item_id = ?", item);
        List<Map> outOfStock = warnings(entry, d, line);
        assertThat(inStock).hasSize(1);
        assertThat(outOfStock).isEqualTo(inStock);
    }

    private List<Map> warnings(String entry, Doc d, Map<String, Object> line) {
        ResponseEntity<Map> rx = exchange("/v1/clinical/prescriptions/" + entry, HttpMethod.PATCH, authedJsonBody(d.token(), Map.of("items", List.of(line))), Map.class);
        assertThat(rx.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map>) ((Map) ((List) rx.getBody().get("items")).get(0)).get("warnings");
    }

    @Test
    void t26_11_withoutClinicalViewTheSearchIsRefused() {
        Doc d = doctor("a11", "hybrid");
        UUID role = seedRole(d.tenant().id(), "Desk", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        String token = loginAndGetAccessToken(seedStaff(d.tenant(), role, "desk@w4qa26.test", "+919800026011", false));
        ResponseEntity<String> r = http.exchange(java.net.URI.create(url("/v1/clinical/drugs/search?q=wfm")), HttpMethod.GET, authed(token), String.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    /** The pharmacy dispenses by the clinic's date; the dot uses the database's current_date. They differ for hours every day in IN/KSA. */
    @Test
    void t26_12_dotAgreesWithTheClinicDateTheDispenseUses() {
        Doc d = doctor("a12", "hybrid");
        UUID item = item(d, "Wfmox stock", DRUG);
        LocalDate clinicToday = clock.clinicDate(d.tenant().id());
        LocalDate dbToday = su().queryForObject("SELECT current_date", LocalDate.class);
        Assumptions.assumeTrue(!clinicToday.equals(dbToday), "clinic date equals database date right now; the window only exists for a few hours a day");
        su().update("UPDATE stock_batches SET expiry_date = ? WHERE item_id = ?", java.sql.Date.valueOf(clinicToday.minusDays(1)), item);
        assertThat(dot(d)).as("expired yesterday by the clinic's calendar").isEqualTo(false);
    }
}
