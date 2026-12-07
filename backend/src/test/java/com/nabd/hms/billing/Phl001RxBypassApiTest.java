package com.nabd.hms.billing;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.Hazard;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-001 (hazard H-04) regression: an Rx-only drug is Rx by its schedule class or linked drug too (not only is_rx), and a package may not carry one. */
@Hazard("H-04")
class Phl001RxBypassApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000));

    private record Ctx(SeededTenant tenant, String token) {
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "p1b" + SEQ.incrementAndGet() + "@a.com", "+9197" + String.format("%08d", SEQ.incrementAndGet()), false);
        String token = loginAndGetAccessToken(staff);
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "Test setup")), Map.class);
        return new Ctx(tenant, token);
    }

    /** An item the clinic flagged as not prescription-only. */
    private Map<?, ?> otcItem(Ctx c) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Bypass item " + UUID.randomUUID(),
                "isRx", false, "hsnCode", "3004", "price", 10.00, "taxRatePercent", 0, "stockQty", 20)), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("item %s", r.getBody()).isTrue();
        return r.getBody();
    }

    /** The data drift the gate must survive: is_rx false while the class or drug link says prescription-only. */
    private void forceFlag(Ctx c, Object itemId, String scheduleClass, String drugId) {
        su().update("UPDATE charge_catalogue SET is_rx = false, drug_id = ? WHERE tenant_id = ? AND id = ?", drugId, c.tenant().id(), UUID.fromString((String) itemId));
        su().update("UPDATE pharmacy_item_profiles SET schedule_class = ? WHERE tenant_id = ? AND item_id = ?", scheduleClass, c.tenant().id(), UUID.fromString((String) itemId));
    }

    private ResponseEntity<Map> otc(Ctx c, Object code) {
        return exchange("/v1/billing/otc-checkout", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("lineItems", List.of(Map.of("chargeCode", code, "quantity", 1)))), Map.class);
    }

    private static void assertRxRequired(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat((String) r.getBody().get("type")).endsWith("/rx-required");
    }

    private int invoices(Ctx c) {
        return su().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ?", Integer.class, c.tenant().id());
    }

    @Test
    void scheduleClassThatNeedsAnRxBlocksTheCounterEvenWhenIsRxIsFalse() {
        Ctx c = ctx();
        Map<?, ?> item = otcItem(c);
        forceFlag(c, item.get("id"), "IN_H", null);

        assertRxRequired(otc(c, item.get("code")));
        assertThat(invoices(c)).isZero();
    }

    @Test
    void linkedDrugWithAnRxScheduleBlocksTheCounterEvenWhenIsRxAndClassSayOtc() {
        Ctx c = ctx();
        String drugId = "p1-h-" + UUID.randomUUID();
        su().update("INSERT INTO drug_master (id, region, kb_id, brand, schedule, status, version) VALUES (?, 'IN', ?, ?, ?::text[], 'active', 1)",
                drugId, drugId, "Phl001 synthetic " + drugId, "{H}");
        Map<?, ?> item = otcItem(c);
        forceFlag(c, item.get("id"), "OTC", drugId);

        assertRxRequired(otc(c, item.get("code")));
        assertThat(invoices(c)).isZero();
    }

    @Test
    void trulyOtcItemStillSellsWithoutAPrescription() {
        Ctx c = ctx();
        Map<?, ?> item = otcItem(c);

        assertThat(otc(c, item.get("code")).getStatusCode().is2xxSuccessful()).isTrue();
    }

    private String head(Ctx c, Map<?, ?> item) {
        return ((List<Map<String, Object>>) exchange("/v1/packages/charge-heads", HttpMethod.GET, authed(c.token()), List.class).getBody()).stream()
                .filter(h -> item.get("code").equals(h.get("code"))).findFirst().orElseThrow().get("id").toString();
    }

    private ResponseEntity<Map> createPackage(Ctx c, String head) {
        return exchange("/v1/packages", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Rx bundle", "packageType", "combination",
                "speciality", "Dermatology", "description", "d", "price", 100.00, "taxInclusive", false, "validityDays", 90, "validityStarts", "purchase_date",
                "graceDays", 7, "items", List.of(Map.of("itemType", "take_home_product", "name", "Rx cream", "quantity", 1, "unitListPrice", 100.00,
                        "taxRatePercent", 0, "chargeCatalogueId", head)))), Map.class);
    }

    @Test
    void packageContainingAnRxOnlyItemCannotBeSoldAndIsAudited() {
        Ctx c = ctx();
        Map<?, ?> item = otcItem(c);
        String head = head(c, item);
        ResponseEntity<Map> pkg = createPackage(c, head); // authored while the item is still OTC; it turns Rx afterwards (data drift)
        assertThat(pkg.getStatusCode()).as("package %s", pkg.getBody()).isEqualTo(HttpStatus.CREATED);
        forceFlag(c, item.get("id"), "IN_H", null);
        String packageId = (String) pkg.getBody().get("id");
        exchange("/v1/packages/" + packageId + "/activate", HttpMethod.POST, authed(c.token()), Map.class);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Package Patient", "phone",
                "+9198" + String.format("%08d", SEQ.incrementAndGet()), "dob", "1991-02-03", "gender", "female")), Map.class).getBody().get("id");

        ResponseEntity<Map> sale = exchange("/v1/packages/sell", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("patientId", patient, "packageId", packageId, "paymentMethod", "upi")), Map.class);

        assertRxRequired(sale);
        assertThat(invoices(c)).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.rx_gate_blocked'", Integer.class,
                c.tenant().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.rx_gate_blocked' AND ip_address IS NOT NULL",
                Integer.class, c.tenant().id())).as("the refusal row carries the request IP").isEqualTo(1);
    }

    @Test
    void anRxOnlyItemCannotBeAuthoredIntoAPackageOnCreateOrUpdate() {
        Ctx c = ctx();
        Map<?, ?> rx = otcItem(c);
        forceFlag(c, rx.get("id"), "IN_H", null);
        assertRxRequired(createPackage(c, head(c, rx)));

        Map<?, ?> otc = otcItem(c);
        ResponseEntity<Map> ok = createPackage(c, head(c, otc));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> put = exchange("/v1/packages/" + ok.getBody().get("id"), HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("name", "Rx bundle",
                "packageType", "combination", "speciality", "Dermatology", "description", "d", "price", 100.00, "taxInclusive", false, "validityDays", 90,
                "validityStarts", "purchase_date", "graceDays", 7, "items", List.of(Map.of("itemType", "take_home_product", "name", "Rx cream", "quantity", 1,
                        "unitListPrice", 100.00, "taxRatePercent", 0, "chargeCatalogueId", head(c, rx))))), Map.class);
        assertRxRequired(put);
    }

    @Test
    void anInactiveRxByClassItemIsRefusedNotBilledAsFreeText() {
        Ctx c = ctx();
        Map<?, ?> item = otcItem(c);
        forceFlag(c, item.get("id"), "IN_H", null);
        su().update("UPDATE charge_catalogue SET active = false, stock_qty = NULL WHERE tenant_id = ? AND id = ?", c.tenant().id(), UUID.fromString((String) item.get("id")));

        ResponseEntity<Map> r = otc(c, item.get("code"));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) r.getBody().get("type")).endsWith("/item-inactive");
        assertThat(invoices(c)).isZero();
    }
}
