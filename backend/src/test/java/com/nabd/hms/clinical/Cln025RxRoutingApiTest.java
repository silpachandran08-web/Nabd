package com.nabd.hms.clinical;

import com.nabd.hms.clinical.api.SignedRxLines;
import com.nabd.hms.common.ModuleGrant;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-025: PUT /v1/clinical/prescriptions/{queueEntryId}/routing, the stocked / outside split, and the counselling sign-off before an in-house dispense. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln025RxRoutingApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 400_000);

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;
    @Autowired
    private SignedRxLines signedLines;

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    {
        autoCounselDispense = false;
    }

    private static String phone() {
        return "+9195" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic(String mode) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p25" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        if (!"external".equals(mode)) {
            assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "CLN-025 test")), Map.class)
                    .getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        return new Clinic(tenant, staff, token);
    }

    private UUID stocked(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", false, "price", 10.00,
                "taxRatePercent", 12, "scheduleClass", "OTC", "inHouse", true)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        inTenantTx(c.t(), () -> stock.receiveBatch(id, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(400),
                new BigDecimal("12.00"), new BigDecimal("7.50"), 50, null, null, null), c.staff().id(), "GRN"));
        return id;
    }

    private String visit(Clinic c) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Route Patient", "phone", phone(),
                "dob", "1970-01-01", "gender", "female")), Map.class).getBody().get("id");
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
    }

    private List<String> sign(Clinic c, String qe, String... names) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (String n : names) items.add(Map.of("drugName", n, "dosage", "1 tab", "frequency", "BD", "quantity", 10, "quantityUnit", "tablets"));
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        List<String> ids = new ArrayList<>();
        for (Object o : (List<?>) saved.getBody().get("items")) ids.add((String) ((Map<?, ?>) o).get("id"));
        return ids;
    }

    private ResponseEntity<Map> route(String token, String qe, Map<String, Object> body) {
        return exchange("/v1/clinical/prescriptions/" + qe + "/routing", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private static String slug(ResponseEntity<Map> r) {
        String type = String.valueOf(r.getBody().get("type"));
        return type.substring(type.lastIndexOf('/') + 1);
    }

    // ---------------- AC1: external mode has no routing ----------------

    @Test
    void anExternalClinicCannotRouteAndItsRxCarriesNoSections() {
        Clinic c = clinic("external");
        String qe = visit(c);
        sign(c, qe, "Ext drug");
        ResponseEntity<Map> r = route(c.token(), qe, Map.of("choice", "clinic_pharmacy"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).isEqualTo("MODE_EXTERNAL");
        assertThat(su().queryForObject("SELECT count(*) FROM prescription_items WHERE tenant_id = ? AND dispense_here IS NOT NULL", Integer.class, c.t())).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM pharmacy_worklist_entries WHERE tenant_id = ?", Integer.class, c.t())).isZero();
    }

    // ---------------- AC2: hybrid 2 of 4 stocked ----------------

    @Test
    void aHybridRxWithTwoOfFourLinesStockedSplitsHereAndOutsideAndCheckoutSeesOnlyTheTwo() {
        Clinic c = clinic("hybrid");
        stocked(c, "Hy stocked 1");
        stocked(c, "Hy stocked 2");
        String qe = visit(c);
        List<String> ids = sign(c, qe, "Hy stocked 1", "Hy missing 1", "Hy stocked 2", "Hy missing 2");

        ResponseEntity<Map> r = route(c.token(), qe, Map.of("choice", "clinic_pharmacy"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, List<String>> sections = (Map<String, List<String>>) r.getBody().get("sections");
        assertThat(sections.get("here")).containsExactlyInAnyOrder(ids.get(0), ids.get(2));
        assertThat(sections.get("outside")).containsExactlyInAnyOrder(ids.get(1), ids.get(3));
        assertThat(r.getBody()).containsEntry("choice", "clinic_pharmacy");

        // checkout reads the signed lines through the clinical api: only the two stocked ones
        List<SignedRxLines.Line> lines = inTenantTx(c.t(), () -> signedLines.forVisit(UUID.fromString(qe)));
        assertThat(lines).extracting(l -> l.prescriptionItemId().toString()).containsExactlyInAnyOrder(ids.get(0), ids.get(2));

        // idempotent: same choice again changes and audits nothing
        assertThat(route(c.token(), qe, Map.of("choice", "clinic_pharmacy")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'prescription.routed'", Integer.class, c.t())).isEqualTo(1);
        assertThat(((Map) exchange("/v1/clinical/prescriptions/" + qe + "/routing", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("sections")).get("here"))
                .isEqualTo(sections.get("here"));
    }

    // ---------------- AC3: in-house "I will buy elsewhere" ----------------

    @Test
    void anInHousePatientChoiceIsRecordedAndTheRxLeavesTheDispensingQueue() {
        Clinic c = clinic("in_house");
        stocked(c, "Ih drug");
        String qe = visit(c);
        List<String> ids = sign(c, qe, "Ih drug");
        assertThat(su().queryForObject("SELECT count(*) FROM pharmacy_worklist_entries WHERE tenant_id = ? AND status = 'new'", Integer.class, c.t())).isEqualTo(1);

        ResponseEntity<Map> r = route(c.token(), qe, Map.of("choice", "patient_choice", "reason", "cheaper at home pharmacy"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, List<String>> sections = (Map<String, List<String>>) r.getBody().get("sections");
        assertThat(sections.get("here")).isEmpty();
        assertThat(sections.get("outside")).containsExactly(ids.get(0));
        assertThat(su().queryForObject("SELECT count(*) FROM pharmacy_worklist_entries WHERE tenant_id = ? AND status IN ('new','in_progress')", Integer.class, c.t())).isZero();
        assertThat(su().queryForObject("SELECT routing_choice FROM prescriptions WHERE tenant_id = ?", String.class, c.t())).isEqualTo("patient_choice");
        assertThat(inTenantTx(c.t(), () -> signedLines.forVisit(UUID.fromString(qe)))).isEmpty();
        // the reason is in the audit row only
        assertThat(su().queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'prescription.routed'", String.class, c.t())).hasSize(1);
        assertThat(su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'clinical.prescription.routed.v1'", String.class, c.t()))
                .hasSize(1).noneMatch(s -> s.contains("cheaper"));

        // the decision is final
        ResponseEntity<Map> back = route(c.token(), qe, Map.of("choice", "clinic_pharmacy"));
        assertThat(back.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(back)).isEqualTo("ROUTING_FINAL");
        // invalid choice, unknown visit
        assertThat(route(c.token(), qe, Map.of("choice", "shop")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(route(c.token(), UUID.randomUUID().toString(), Map.of("choice", "patient_choice")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aDraftCannotBeRoutedAndAnotherClinicCannotSeeTheRouting() {
        Clinic c = clinic("in_house");
        String qe = visit(c);
        exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", "Draft drug", "dosage", "1", "frequency", "OD", "quantity", 1, "quantityUnit", "tablets")))), Map.class);
        ResponseEntity<Map> draft = route(c.token(), qe, Map.of("choice", "patient_choice"));
        assertThat(draft.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(draft)).isEqualTo("NOT_SIGNED");

        Clinic other = clinic("in_house");
        assertThat(route(other.token(), qe, Map.of("choice", "patient_choice")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/routing", HttpMethod.GET, authed(other.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        UUID desk = seedRole(c.t(), "Desk " + SEQ.incrementAndGet(), false, new ModuleGrant("patients", true, true, false, false, false, false, false));
        String deskToken = loginAndGetAccessToken(seedStaff(c.tenant(), desk, "d25" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(route(deskToken, qe, Map.of("choice", "patient_choice")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---------------- AC5: counselling sign-off before an in-house dispense ----------------

    @Test
    void anInHouseDispenseNeedsTheCounsellingSignOffFirst() {
        Clinic c = clinic("in_house");
        UUID item = stocked(c, "Co drug");
        String qe = visit(c);
        List<String> ids = sign(c, qe, "Co drug");
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ?", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> line = Map.of("prescriptionItemId", ids.get(0), "itemId", item.toString(), "qty", 10);
        Map<String, Object> body = Map.of("worklistEntryId", entry, "lines", List.of(line));
        ResponseEntity<Map> early = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(early)).isEqualTo("counselling-required");

        for (int i = 0; i < 2; i++) { // idempotent
            assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/counselling", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.counselling_signed'", Integer.class, c.t())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT counselled_by IS NOT NULL FROM pharmacy_worklist_entries WHERE id = ?::uuid", Boolean.class, entry)).isTrue();
        ResponseEntity<Map> ok = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    // ---------------- AC1 + AC4: nothing pre-selected, and no promotional or pharmacy-suggesting text in any mode ----------------

    @Test
    void everyModesPdfIsFreeOfDiscountsAdsAndPharmacySuggestions_andExternalPreSelectsNothing() {
        for (String mode : List.of("external", "hybrid", "in_house")) {
            Clinic c = clinic(mode);
            if (!"external".equals(mode)) stocked(c, "Lint stocked " + mode);
            String qe = visit(c);
            sign(c, qe, "Lint stocked " + mode, "Lint outside " + mode);
            ResponseEntity<byte[]> pdf = exchange("/v1/clinical/prescriptions/" + qe + "/pdf", HttpMethod.GET, authed(c.token()), byte[].class);
            assertThat(pdf.getStatusCode()).as(mode).isEqualTo(HttpStatus.OK);
            String text = new String(pdf.getBody(), java.nio.charset.StandardCharsets.ISO_8859_1).toLowerCase();
            assertThat(text).as(mode).doesNotContain("discount").doesNotContain("% off").doesNotContain("coupon").doesNotContain("advert")
                    .doesNotContain("recommended pharmacy").doesNotContain("nearest pharmacy").doesNotContain("order online").doesNotContain("preferred pharmacy");
            if ("external".equals(mode)) {
                assertThat(text).doesNotContain("dispensed here").doesNotContain("buy outside");
                assertThat(su().queryForObject("SELECT count(*) FROM prescriptions WHERE tenant_id = ? AND routing_choice IS NOT NULL", Integer.class, c.t())).isZero();
                assertThat(su().queryForObject("SELECT count(*) FROM pharmacy_worklist_entries WHERE tenant_id = ?", Integer.class, c.t())).isZero();
            }
        }
    }
}
