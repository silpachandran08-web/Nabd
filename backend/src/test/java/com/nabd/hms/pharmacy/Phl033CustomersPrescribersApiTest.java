package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PHL-033: the standalone pharmacy's light customer list (name and phone only, notice shown, basis recorded, last five purchases,
 * phone masked) and the directory of local prescribers (built from paper prescriptions, deduplicated by registration number, editable).
 * Names, numbers and items are test fixtures, not clinical content.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl033CustomersPrescribersApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000));
    private static final String BASE = "/v1/pharmacy";

    private record Clinic(SeededTenant tenant, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9198" + String.format("%08d", SEQ.incrementAndGet());
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String token = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "c33" + SEQ.incrementAndGet() + "@a.test", phone(), false));
        assertThat(exchange(BASE + "/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "PHL-033 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(t, token);
    }

    private ResponseEntity<Map> create(Clinic c, String name, String phone, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "phone", phone, "consentBasis", "consent", "noticeShown", true));
        body.putAll(extra);
        return exchange(BASE + "/customers", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private ResponseEntity<List> lookup(String token, String q) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return exchange(BASE + "/customers?q=" + q, HttpMethod.GET, new HttpEntity<>(h), List.class);
    }

    private ResponseEntity<List> directory(String token, String q) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return exchange(BASE + "/prescribers" + (q == null ? "" : "?q=" + q), HttpMethod.GET, new HttpEntity<>(h), List.class);
    }

    private String itemCode(Clinic c) {
        ResponseEntity<Map> r = exchange(BASE + "/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Fixture item " + SEQ.incrementAndGet(),
                "isRx", false, "price", 10.00, "taxRatePercent", 0, "stockQty", 100)), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("item %s", r.getBody()).isTrue();
        return (String) r.getBody().get("code");
    }

    private ResponseEntity<Map> sell(Clinic c, String code, Object customerId) {
        Map<String, Object> body = new HashMap<>(Map.of("lineItems", List.of(Map.of("chargeCode", code, "quantity", 1))));
        if (customerId != null) body.put("customerId", customerId);
        return exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private ResponseEntity<Map> paperRx(Clinic c, String doctor, String regNo) {
        return exchange(BASE + "/paper-prescriptions", HttpMethod.POST, authedJsonBody(c.token(), Map.of("prescriberName", doctor, "prescriberRegNo", regNo,
                "rxDate", LocalDate.now().toString(), "lines", List.of(Map.of("drugText", "Fixture drug", "qty", 2)))), Map.class);
    }

    @Test
    void aNewCustomerNeedsOnlyNameAndPhoneAndTheNoticeAndBasisAreRecorded() {
        Clinic c = clinic();
        String ph = phone();
        ResponseEntity<Map> r = create(c, "Asha Fixture", ph, Map.of());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        Map cust = (Map) r.getBody().get("customer");
        assertThat(r.getBody().get("created")).isEqualTo(true);
        assertThat(cust.get("name")).isEqualTo("Asha Fixture");
        assertThat((String) cust.get("phoneMasked")).endsWith(ph.substring(ph.length() - 4)).doesNotContain(ph.substring(3, 8));
        assertThat(cust.get("hasAddress")).isEqualTo(false);
        UUID id = UUID.fromString((String) cust.get("patientId"));
        Map<String, Object> row = su().queryForMap("SELECT registration_source, customer_consent_basis, dob_year_only, address FROM patients WHERE id = ?", id);
        assertThat(row.get("registration_source")).isEqualTo("pharmacy_customer");
        assertThat(row.get("customer_consent_basis")).isEqualTo("consent");
        assertThat(row.get("address")).isNull();
        Map<String, Object> consent = su().queryForMap("SELECT consent_type, capture_channel, evidence->>'noticeShown' AS shown, evidence->>'basis' AS basis FROM consents WHERE patient_id = ?", id);
        assertThat(consent.get("consent_type")).isEqualTo("data_processing");
        assertThat(consent.get("capture_channel")).isEqualTo("in_person");
        assertThat(consent.get("shown")).isEqualTo("true");
        assertThat(consent.get("basis")).isEqualTo("consent");
    }

    @Test
    void theNoticeBasisAndPhoneAreEnforcedAndTheSamePhoneAndNameIsNotListedTwice() {
        Clinic c = clinic();
        String ph = phone();
        assertThat(create(c, "No Notice", ph, Map.of("noticeShown", false)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, "Bad Basis", ph, Map.of("consentBasis", "marketing")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, "Bad Phone", "12", Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create(c, " ", ph, Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(su().queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ?", Integer.class, c.t())).as("refused requests wrote nothing").isZero();
        Map first = create(c, "Ravi Fixture", ph, Map.of("consentBasis", "contract")).getBody();
        ResponseEntity<Map> again = create(c, "ravi  fixture", ph, Map.of());
        assertThat(again.getBody().get("created")).isEqualTo(false);
        assertThat(((Map) again.getBody().get("customer")).get("patientId")).isEqualTo(((Map) first.get("customer")).get("patientId"));
        assertThat(su().queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(1);
    }

    @Test
    void aReturningCustomerIsFoundByPhoneOrNameWithTheLastFivePurchasesNewestFirst() {
        Clinic c = clinic();
        String ph = phone();
        Map cust = (Map) create(c, "Meena Fixture", ph, Map.of()).getBody().get("customer");
        String code = itemCode(c);
        for (int i = 0; i < 6; i++) assertThat(sell(c, code, cust.get("patientId")).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(sell(c, code, null).getStatusCode().is2xxSuccessful()).as("an anonymous sale is not on anyone's list").isTrue();
        lookup(c.token(), ph.substring(3, 9)); // warm
        long t0 = System.nanoTime();
        List<Map> byPhone = lookup(c.token(), ph.substring(3, 11)).getBody();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(byPhone).hasSize(1);
        Map hit = byPhone.get(0);
        assertThat(hit.get("name")).isEqualTo("Meena Fixture");
        List<Map> purchases = (List<Map>) hit.get("lastPurchases");
        assertThat(purchases).hasSize(5);
        assertThat(purchases.stream().map(p -> (String) p.get("purchasedAt")).toList()).isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat((List<String>) purchases.get(0).get("items")).hasSize(1);
        assertThat(ms).as("phone lookup latency (ms)").isLessThan(300);
        assertThat(lookup(c.token(), "meena").getBody()).hasSize(1);
        assertThat(lookup(c.token(), "me").getBody()).as("two letters scan nothing").isEmpty();
        assertThat(lookup(c.token(), "12").getBody()).isEmpty();
        assertThat(lookup(c.token(), "").getBody()).isEmpty();
        assertThat(su().queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND resource_type = 'pharmacy_customer_list'", Integer.class, c.t()))
                .as("the lookup is recorded as a patient-data read").isGreaterThan(0);
    }

    @Test
    void theAddressIsAddedLaterForAnH1SaleAndAnotherClinicsCustomerIsNeverReachable() {
        Clinic a = clinic();
        Clinic b = clinic();
        String ph = phone();
        Map cust = (Map) create(a, "Kiran Fixture", ph, Map.of()).getBody().get("customer");
        Object id = cust.get("patientId");
        ResponseEntity<Map> set = exchange(BASE + "/customers/" + id + "/address", HttpMethod.PATCH, authedJsonBody(a.token(), Map.of("address", "12 Fixture Lane")), Map.class);
        assertThat(set.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(set.getBody().get("hasAddress")).isEqualTo(true);
        assertThat(exchange(BASE + "/customers/" + id + "/address", HttpMethod.PATCH, authedJsonBody(a.token(), Map.of("address", " ")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(BASE + "/customers/" + id + "/address", HttpMethod.PATCH, authedJsonBody(b.token(), Map.of("address", "Elsewhere")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su().queryForObject("SELECT address FROM patients WHERE id = ?::uuid", String.class, id)).isEqualTo("12 Fixture Lane");
        assertThat(lookup(b.token(), ph.substring(3, 11)).getBody()).as("B cannot find A's customer").isEmpty();
        assertThat(sell(b, itemCode(b), id).getStatusCode()).as("B cannot bill a sale to A's customer").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su().queryForObject("SELECT count(*) FROM invoices WHERE tenant_id = ?", Integer.class, b.t())).isZero();
    }

    @Test
    void threePaperPrescriptionsFromOneDoctorGiveOneDirectoryEntryThatAutocompletesAndCanBeEdited() {
        Clinic c = clinic();
        Clinic other = clinic();
        for (String reg : new String[]{"R-4471", "r-4471", " R-4471 "}) {
            assertThat(paperRx(c, "Dr X Fixture", reg).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        assertThat(paperRx(c, "Dr Y Fixture", "R-9000").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map> all = directory(c.token(), null).getBody();
        assertThat(all).hasSize(2);
        List<Map> hits = directory(c.token(), "Dr X").getBody();
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).get("regNo")).isEqualTo("R-4471");
        assertThat(hits.get(0).get("seenCount")).isEqualTo(3);
        assertThat(directory(c.token(), "r-44").getBody()).hasSize(1);
        assertThat(directory(c.token(), "%").getBody()).as("a wildcard is text, not a pattern").isEmpty();
        assertThat(directory(other.token(), "dr").getBody()).as("another clinic has its own directory").isEmpty();

        Object id = hits.get(0).get("id");
        Map<String, Object> patch = Map.of("name", "Dr Xavier Fixture", "clinicName", "Fixture Clinic", "council", "Fixture Council", "phone", "+911234567890");
        ResponseEntity<Map> p = exchange(BASE + "/prescribers/" + id, HttpMethod.PATCH, authedJsonBody(c.token(), patch), Map.class);
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(p.getBody().get("name")).isEqualTo("Dr Xavier Fixture");
        assertThat(p.getBody().get("regNo")).isEqualTo("R-4471");
        ResponseEntity<Map> partial = exchange(BASE + "/prescribers/" + id, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("phone", "")), Map.class);
        assertThat(partial.getBody().get("phone")).as("a blank clears it").isNull();
        assertThat(partial.getBody().get("clinicName")).as("a field left out is kept").isEqualTo("Fixture Clinic");
        assertThat(paperRx(c, "Dr X Fixture", "R-4471").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map after = directory(c.token(), "r-4471").getBody().isEmpty() ? null : (Map) directory(c.token(), "r-4471").getBody().get(0);
        assertThat(after.get("name")).as("a later paper Rx does not undo an edit").isEqualTo("Dr Xavier Fixture");
        assertThat(after.get("seenCount")).isEqualTo(4);
        assertThat(exchange(BASE + "/prescribers/" + id, HttpMethod.PATCH, authedJsonBody(other.token(), Map.of("name", "Hijack")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(BASE + "/prescribers/" + id, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("name", "  ")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void bothListsNeedThePharmacyDispenseGrant() {
        Clinic c = clinic();
        UUID role = seedRole(c.t(), "Viewer", false, new ModuleGrant("pharmacy", true, true, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(c.tenant(), role, "v33" + SEQ.incrementAndGet() + "@a.test", phone(), false));
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(viewer);
        assertThat(exchange(BASE + "/customers?q=abcdef", HttpMethod.GET, new HttpEntity<>(h), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(BASE + "/prescribers", HttpMethod.GET, new HttpEntity<>(h), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(create(new Clinic(c.tenant(), viewer), "No Grant", phone(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
