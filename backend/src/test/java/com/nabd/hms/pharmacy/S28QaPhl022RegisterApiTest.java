package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PHL-022 QA (independent): edge and negative cases the engineer's Phl022ControlledRegisterApiTest does not cover.
 * Tests named "PHL-022-Dn open" are open defects, disabled with the reason; the rest pass and pin what holds. Names are fixtures.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@org.springframework.test.context.TestPropertySource(properties = "app.pharmacy.register-export-cap=8")
class S28QaPhl022RegisterApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private static final String REG = "/v1/pharmacy/registers/IN_H1";

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;
    @Autowired
    private ControlledRegisterService registers;

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    private static int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    private Ctx ctx(String mode) {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "q22" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "QA setup")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return new Ctx(tenant, staff, token);
    }

    private Ctx ctx() {
        return ctx("hybrid");
    }

    /** [id, code] of a stocked item of the schedule class (50 units in one batch). */
    private String[] item(Ctx c, String name, String scheduleClass) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", !"OTC".equals(scheduleClass), "hsnCode", "3004",
                "price", 10.00, "taxRatePercent", 0, "stockQty", 50, "scheduleClass", scheduleClass)), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("item %s", r.getBody()).isTrue();
        return new String[]{(String) r.getBody().get("id"), (String) r.getBody().get("code")};
    }

    private String[] h1(Ctx c, String name) {
        return item(c, name, "IN_H1");
    }

    /** Paper Rx with one line per item id; returns the paper Rx line ids in order. */
    private List<String> paperRx(Ctx c, String patientName, String... itemIds) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (String id : itemIds) lines.add(Map.of("itemId", id, "qty", 10));
        Map<String, Object> body = new HashMap<>(Map.of("prescriberName", "Dr Qa Prescriber", "prescriberRegNo", "QREG-" + SEQ.incrementAndGet(), "rxDate", today().toString(),
                "lines", lines, "duplicateCopyRetained", false));
        if (patientName != null) body.put("patientName", patientName);
        ResponseEntity<Map> rx = exchange("/v1/pharmacy/paper-prescriptions", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(rx.getStatusCode()).as("paper rx %s", rx.getBody()).isEqualTo(HttpStatus.CREATED);
        List<String> out = new ArrayList<>();
        for (Object o : (List<?>) rx.getBody().get("lines")) out.add((String) ((Map<?, ?>) o).get("paperRxLineId"));
        return out;
    }

    private static Map<String, Object> saleLine(String code, int qty, String paperRxLineId) {
        Map<String, Object> l = new HashMap<>(Map.of("chargeCode", code, "quantity", qty));
        if (paperRxLineId != null) {
            l.put("paperRxLineId", paperRxLineId);
            l.put("scheduleAckReason", "Checked the prescription");
        }
        return l;
    }

    private ResponseEntity<Map> sale(Ctx c, Map<String, Object>... lines) {
        return exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineItems", Arrays.asList(lines))), Map.class);
    }

    /** One H1 unit sold against a fresh paper Rx; returns the invoice id. */
    private String sellH1(Ctx c, String[] item, String patientName) {
        ResponseEntity<Map> s = sale(c, saleLine(item[1], 1, paperRx(c, patientName, item[0]).get(0)));
        assertThat(s.getStatusCode()).as("sale %s", s.getBody()).isEqualTo(HttpStatus.OK);
        return (String) s.getBody().get("id");
    }

    private List<Map<String, Object>> entries(String token) {
        ResponseEntity<Map> r = exchange(REG + "?from=" + today().minusDays(1) + "&to=" + today(), HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("entries");
    }

    private ResponseEntity<Map> correct(String token, String type, Object entryId, String field, String value) {
        return exchange("/v1/pharmacy/registers/" + type + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(token, "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("correctsEntryId", entryId.toString(), "field", field, "newValue", value, "reason", "QA correction")), Map.class);
    }

    private ResponseEntity<byte[]> export(String token, String q) {
        return exchange(REG + "/export" + q, HttpMethod.GET, authed(token), byte[].class);
    }

    private String exportCsv(String token) {
        ResponseEntity<byte[]> r = export(token, "?from=" + today() + "&to=" + today() + "&format=csv");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return new String(r.getBody(), StandardCharsets.UTF_8);
    }

    // ---- AC1 edge: which sales write an entry ---------------------------------------------------------------------------------

    @Test
    void nonH1ItemsCreateNoEntry() {
        Ctx c = ctx();
        String[] otc = item(c, "Qa Plain OTC", "OTC");
        String[] schH = item(c, "Qa Schedule H", "IN_H");
        ResponseEntity<Map> s = sale(c, saleLine(otc[1], 2, null), saleLine(schH[1], 1, paperRx(c, "Meera Nair", schH[0]).get(0)));
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.t())).isZero();
        assertThat(entries(c.token())).isEmpty();
    }

    @Test
    void aMultiLineSaleWritesOneEntryPerH1LineAndNoneForTheOthers() {
        Ctx c = ctx();
        String[] a = h1(c, "Qa Multi H1 A"), b = h1(c, "Qa Multi H1 B"), otc = item(c, "Qa Multi OTC", "OTC");
        List<String> lines = paperRx(c, "Meera Nair", a[0], b[0]);
        ResponseEntity<Map> s = sale(c, saleLine(a[1], 2, lines.get(0)), saleLine(otc[1], 1, null), saleLine(b[1], 3, lines.get(1)));
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).hasSize(2);
        assertThat(e).extracting(m -> m.get("itemId")).containsExactlyInAnyOrder(a[0], b[0]);
        assertThat(e).extracting(m -> m.get("seq")).containsExactly(1, 2);
        assertThat(e).allSatisfy(m -> assertThat(m).containsEntry("patientName", "Meera Nair").containsEntry("entryKind", "issue"));
        assertThat(e.stream().filter(m -> a[0].equals(m.get("itemId"))).findFirst().orElseThrow()).containsEntry("qty", 2);
        assertThat(e.stream().filter(m -> b[0].equals(m.get("itemId"))).findFirst().orElseThrow()).containsEntry("qty", 3);
    }

    @Test
    void aPaperRxWithoutAPatientNameStillWritesTheEntryAndExportsWithoutAnError() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Nameless H1"), null);
        Map<String, Object> e = entries(c.token()).get(0);
        assertThat(e.get("patientName")).isNull();
        assertThat(e.get("patientAddress")).isNull();
        assertThat(exportCsv(c.token())).contains("\"Qa Nameless H1\"");
        assertThat(export(c.token(), "?from=" + today() + "&to=" + today() + "&format=pdf").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ---- AC1: Nabd e-Rx path (PHL-014 dispense), address captured / not captured, batch legs ---------------------------------

    private String visit(Ctx c, String patientName, String address) {
        Map<String, Object> p = new HashMap<>(Map.of("name", patientName, "phone", phone(), "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female"));
        if (address != null) p.put("address", address);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), p), Map.class).getBody().get("id");
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.staff().id().toString())), Map.class)
                .getBody().get("id");
    }

    private String signRx(Ctx c, String qe, String drug, int qty) {
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", drug, "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", qty, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        return (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
    }

    private ResponseEntity<Map> eRxDispense(Ctx c, UUID item, String patientName, String address, int rxQty, int dispenseQty) {
        String qe = visit(c, patientName, address);
        String rxItem = signRx(c, qe, "Qa Erx H1", rxQty);
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> line = new HashMap<>();
        line.put("prescriptionItemId", rxItem);
        line.put("itemId", item.toString());
        line.put("qty", dispenseQty);
        line.put("scheduleAckReason", "Checked the prescription");
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(line))), Map.class);
    }

    private UUID inHouseH1(Ctx c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", true, "price", 10.00, "taxRatePercent", 12,
                "scheduleClass", "IN_H1", "inHouse", true, "hsnCode", "3004")), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receive(Ctx c, UUID item, int qty, int expiresInDays) {
        return inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("QB" + SEQ.incrementAndGet(), LocalDate.now().plusDays(expiresInDays),
                new BigDecimal("12.00"), new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    @Test
    void anERxH1DispenseWritesTheSignerAndRegistrationNoAndThePatientAddress() {
        Ctx c = ctx("in_house");
        UUID item = inHouseH1(c, "Qa Erx H1");
        receive(c, item, 30, 200);
        ResponseEntity<Map> d = eRxDispense(c, item, "Sunita Rao", "7 Park Street, Kochi", 10, 10);
        assertThat(d.getStatusCode()).as("dispense %s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).hasSize(1);
        assertThat(e.get(0)).containsEntry("patientName", "Sunita Rao").containsEntry("patientAddress", "7 Park Street, Kochi").containsEntry("qty", 10)
                .containsEntry("prescriberName", su().queryForObject("SELECT name FROM staff WHERE id = ?", String.class, c.staff().id()));
        assertThat((String) e.get(0).get("prescriberRegNo")).isNotBlank();
        assertThat((String) e.get(0).get("rxRef")).isNotBlank();
    }

    @Test
    void anERxH1DispenseForAPatientWithNoAddressStillWritesTheEntry() {
        Ctx c = ctx("in_house");
        UUID item = inHouseH1(c, "Qa Erx H1");
        receive(c, item, 30, 200);
        assertThat(eRxDispense(c, item, "Noaddress Patient", null, 10, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> e = entries(c.token()).get(0);
        assertThat(e).containsEntry("patientName", "Noaddress Patient");
        assertThat(e.get("patientAddress")).isNull();
        assertThat(exportCsv(c.token())).contains("\"Noaddress Patient\",\"\"");
    }

    @Test
    void aDispenseThatSpansTwoBatchesWritesOneEntryPerBatchLegSummingToTheQuantity() {
        Ctx c = ctx("in_house");
        UUID item = inHouseH1(c, "Qa Erx H1");
        receive(c, item, 6, 100);
        receive(c, item, 20, 300);
        assertThat(eRxDispense(c, item, "Span Patient", null, 10, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).hasSize(2);
        assertThat(e).extracting(m -> m.get("qty")).containsExactly(6, 4);
        assertThat(e.stream().map(m -> m.get("batchId")).distinct().count()).isEqualTo(2);
    }

    // ---- permissions / auth -------------------------------------------------------------------------------------------------

    @Test
    void registerEndpointsNeedPharmacyRegisterAndAnAuthenticatedCaller() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Perm H1"), "Meera Nair");
        UUID entry = UUID.fromString((String) entries(c.token()).get(0).get("id"));
        String q = "?from=" + today() + "&to=" + today();
        // queue-only role and a view-only pharmacy role carry no pharmacy:register
        UUID queueRole = seedRole(c.t(), "Queue only " + SEQ.incrementAndGet(), false, new ModuleGrant("queue", true, true, true, false, false, false, false));
        UUID viewRole = seedRole(c.t(), "Pharmacy view " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        for (UUID role : List.of(queueRole, viewRole)) {
            String tok = loginAndGetAccessToken(seedStaff(c.tenant(), role, "q22r" + SEQ.incrementAndGet() + "@a.com", phone(), false));
            assertThat(exchange(REG + q, HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(export(tok, q + "&format=csv").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(correct(tok, "IN_H1", entry, "qty", "2").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange(REG + q, HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange(REG + "/export" + q, HttpMethod.GET, null, byte[].class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange(REG + "/corrections", HttpMethod.POST, jsonBodyNoAuth(Map.of("correctsEntryId", entry.toString(), "field", "qty", "newValue", "2", "reason", "x")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.t())).isEqualTo(1);
    }

    private org.springframework.http.HttpEntity<Object> jsonBodyNoAuth(Object body) {
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        h.add("Idempotency-Key", UUID.randomUUID().toString());
        return new org.springframework.http.HttpEntity<>(body, h);
    }

    // ---- tenant isolation ---------------------------------------------------------------------------------------------------

    @Test
    void anotherClinicCannotListExportOrCorrectAndTheWrongRegisterTypeIs404() {
        Ctx a = ctx(), b = ctx();
        sellH1(a, h1(a, "Qa Iso H1 A"), "Meera Nair");
        String id = (String) entries(a.token()).get(0).get("id");
        assertThat(entries(b.token())).isEmpty();
        String csvB = exportCsv(b.token());
        assertThat(csvB.strip().lines().count()).as("only the header row").isEqualTo(1);
        assertThat(csvB).doesNotContain("Meera").doesNotContain("Qa Iso H1 A");
        assertThat(correct(b.token(), "IN_H1", id, "qty", "2").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(correct(a.token(), "IN_X", id, "qty", "2").getStatusCode()).as("IN_H1 entry through the IN_X register").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", a.t())).isEqualTo(1);
    }

    @Test
    void theAppRoleCannotUpdateOrDeleteARowEvenInsideItsOwnTenant() throws Exception {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa AppRole H1"), "Meera Nair");
        UUID id = UUID.fromString((String) entries(c.token()).get(0).get("id"));
        for (String sql : List.of("UPDATE controlled_register_entries SET qty = 9 WHERE id = '" + id + "'", "DELETE FROM controlled_register_entries WHERE id = '" + id + "'")) {
            try (Connection con = dataSourceFor(APP_ROLE, APP_ROLE_PW).getConnection(); Statement st = con.createStatement()) {
                con.setAutoCommit(false);
                st.execute("SELECT set_config('app.tenant_id', '" + c.t() + "', true), set_config('app.visible_tenant_ids', '" + c.t() + "', true)");
                assertThatThrownBy(() -> st.execute(sql)).as(sql).hasMessageMatching("(?s).*(append-only|permission denied).*");
                con.rollback();
            }
        }
        assertThat(count("SELECT qty FROM controlled_register_entries WHERE id = ?", id)).isEqualTo(1);
    }

    @Test
    void theAppRoleCannotWriteARowForAnotherTenant() throws Exception {
        Ctx a = ctx(), b = ctx();
        sellH1(a, h1(a, "Qa Cross H1"), "Meera Nair");
        try (Connection con = dataSourceFor(APP_ROLE, APP_ROLE_PW).getConnection(); Statement st = con.createStatement()) {
            con.setAutoCommit(false);
            st.execute("SELECT set_config('app.tenant_id', '" + b.t() + "', true), set_config('app.visible_tenant_ids', '" + b.t() + "', true)");
            String itemId = su().queryForObject("SELECT item_id::text FROM controlled_register_entries WHERE tenant_id = ?", String.class, a.t());
            assertThatThrownBy(() -> st.execute("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, recorded_by, recorded_at, entry_date, retain_until) " +
                    "VALUES (gen_random_uuid(), '" + a.t() + "', 'IN_H1', 77, 'issue', '" + itemId + "', 1, '" + a.staff().id() + "', now(), current_date, current_date + 1000)"))
                    .hasMessageMatching("(?s).*(row-level security|permission denied|0 rows|violates).*");
            con.rollback();
        }
    }

    // ---- corrections --------------------------------------------------------------------------------------------------------

    @Test
    void aCorrectionOfACorrectionIsAcceptedAndKeepsTheChain() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Chain H1"), "Meera Nair");
        Map<String, Object> o = entries(c.token()).get(0);
        ResponseEntity<Map> c1 = correct(c.token(), "IN_H1", o.get("id"), "patient_address", "1 First Road");
        ResponseEntity<Map> c2 = correct(c.token(), "IN_H1", c1.getBody().get("id"), "patient_name", "Meera K Nair");
        assertThat(c2.getStatusCode()).as("%s", c2.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(c2.getBody()).containsEntry("correctsEntryId", c1.getBody().get("id")).containsEntry("correctsSeq", 2).containsEntry("seq", 3)
                .containsEntry("patientName", "Meera K Nair").containsEntry("patientAddress", "1 First Road");
        assertThat(entries(c.token())).hasSize(3);
    }

    @Test
    void aReplayedCorrectionWithTheSameKeyWritesOneEntryAndReturnsTheSameRow() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Replay H1"), "Meera Nair");
        Object id = entries(c.token()).get(0).get("id");
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("correctsEntryId", id.toString(), "field", "qty", "newValue", "2", "reason", "Replay");
        ResponseEntity<Map> r1 = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> r2 = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getBody()).containsEntry("id", r1.getBody().get("id"));
        assertThat(entries(c.token())).hasSize(2);
    }

    @Test
    void PHL_022_D1_open_secondCorrectionOfTheSameOriginalKeepsTheFirstCorrection() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Lost Fix H1"), "Meera Nair");
        Map<String, Object> o = entries(c.token()).get(0);
        assertThat(correct(c.token(), "IN_H1", o.get("id"), "patient_name", "Meera K Nair").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> second = correct(c.token(), "IN_H1", o.get("id"), "patient_address", "2 Second Road");
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody()).containsEntry("patientName", "Meera K Nair").containsEntry("patientAddress", "2 Second Road");
    }

    @Test
    void invalidCorrectionsAreRefusedWithA4xxAndWriteNothing() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Invalid H1"), "Meera Nair");
        Object id = entries(c.token()).get(0).get("id");
        for (String bad : List.of("0", "-3", "abc", "99999999999", "1.5")) {
            assertThat(correct(c.token(), "IN_H1", id, "qty", bad).getStatusCode()).as("qty=%s", bad).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        }
        assertThat(correct(c.token(), "IN_H1", id, "patient_name", "   ").getStatusCode().is4xxClientError()).isTrue();
        assertThat(correct(c.token(), "IN_H1", id, "patient_name", "x".repeat(501)).getStatusCode().is4xxClientError()).isTrue();
        assertThat(correct(c.token(), "IN_H1", id, "retain_until", "2020-01-01").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(correct(c.token(), "IN_H1", id, "recorded_by", "x").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<Map> noReason = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("correctsEntryId", id.toString(), "field", "qty", "newValue", "2", "reason", " ")), Map.class);
        assertThat(noReason.getStatusCode().is4xxClientError()).isTrue();
        org.springframework.http.HttpHeaders raw = new org.springframework.http.HttpHeaders(); // authedJsonBody adds a key itself
        raw.setBearerAuth(c.token());
        raw.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        ResponseEntity<Map> noKey = exchange(REG + "/corrections", HttpMethod.POST, new org.springframework.http.HttpEntity<>(
                Map.of("correctsEntryId", id.toString(), "field", "qty", "newValue", "2", "reason", "No idempotency key"), raw), Map.class);
        assertThat(noKey.getStatusCode()).as("%s", noKey.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> noEntry = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("field", "qty", "newValue", "2", "reason", "No entry id")), Map.class);
        assertThat(noEntry.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(entries(c.token())).hasSize(1);
    }

    // ---- events, audit, PHI ------------------------------------------------------------------------------------------------

    @Test
    void theEntryEventAndTheCorrectionAuditCarryNoPatientNameOrAddress() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Phi H1"), "Zainab Qureshi");
        Map<String, Object> o = entries(c.token()).get(0);
        ResponseEntity<Map> fix = correct(c.token(), "IN_H1", o.get("id"), "patient_address", "99 Secret Lane, Hyderabad");
        assertThat(fix.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        List<String> ev = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.register.entry_recorded.v1'", String.class, c.t());
        assertThat(ev).hasSize(2);
        for (String p : ev) {
            assertThat(p).doesNotContain("Zainab").doesNotContain("Qureshi").doesNotContain("Secret Lane").doesNotContain("Hyderabad");
            assertThat(p).contains("registerType").contains("entryId").contains("tenantId");
        }
        List<String> audit = su().queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_corrected'",
                String.class, c.t());
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0)).doesNotContain("Secret Lane").doesNotContain("Hyderabad").doesNotContain("Zainab");
        assertThat(su().queryForObject("SELECT actor_id::text FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_corrected'", String.class, c.t()))
                .isEqualTo(c.staff().id().toString());
    }

    @Test
    void PHL_022_D3_registerReadsAndExportsAreAuditedWithoutPatientData() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Audit H1"), "Meera Nair");
        entries(c.token());
        exportCsv(c.token());
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_read'", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_exported'", c.t())).isEqualTo(1);
        String after = su().queryForObject("SELECT string_agg(after::text, ' ') FROM audit_log WHERE tenant_id = ? AND action LIKE 'pharmacy.register_%'", String.class, c.t());
        assertThat(after).contains("\"rows\": 1").contains("\"format\": \"csv\"").doesNotContain("Meera").doesNotContain("Qa Audit");
        // a refused export (too large, bad format) leaves no export row
        assertThat(export(c.token(), "?format=zip").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_exported'", c.t())).isEqualTo(1);
    }

    @Test
    void anExportOverTheRowCapIsRefusedWith422AndNothingIsAudited() {
        Ctx c = ctx();
        String[] item = h1(c, "Qa Cap H1");
        for (int i = 0; i < 9; i++) sellH1(c, item, "Meera Nair");
        ResponseEntity<byte[]> r = export(c.token(), "?from=" + today() + "&to=" + today() + "&format=csv");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(new String(r.getBody(), StandardCharsets.UTF_8)).contains("EXPORT_TOO_LARGE");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_exported'", c.t())).isZero();
        // the page read is not capped
        assertThat(entries(c.token())).hasSize(9);
    }

    @Test
    void theRetentionJobDeletesOnlyEntriesPastRetainUntilAndAuditsTheCount() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Retention H1"), "Meera Nair");
        UUID live = UUID.fromString((String) entries(c.token()).get(0).get("id"));
        UUID old = UUID.randomUUID();
        UUID keepsOriginal = UUID.randomUUID();
        UUID youngCorrection = UUID.randomUUID();
        String base = "INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, recorded_by, recorded_at, entry_date, retain_until%s) " +
                "SELECT ?, tenant_id, 'IN_H1', ?, '%s', item_id, 1, recorded_by, now() - interval '4 years', current_date - 1500, current_date - %d%s FROM controlled_register_entries WHERE id = ?";
        su().update(String.format(base, "", "issue", 400, ""), old, 901, live);
        su().update(String.format(base, "", "issue", 400, ""), keepsOriginal, 902, live);
        // a correction still inside its retention keeps the expired original it refers to (the foreign key and the audit trail)
        su().update(String.format(base, ", corrects_entry_id", "correction", -10, ", '" + keepsOriginal + "'"), youngCorrection, 903, live);
        assertThat(registersJob().runOnce()).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id = ?", old)).isZero();
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id IN (?, ?, ?)", live, keepsOriginal, youngCorrection)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_purged'", c.t())).isEqualTo(1);
        registersJob().runOnce(); // nothing more of this clinic's to delete: no second audit row, and the purge flag did not leak into the next transaction
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_purged'", c.t())).isEqualTo(1);
        assertThatThrownBy(() -> su().update("DELETE FROM controlled_register_entries WHERE id = ?", youngCorrection)).hasMessageContaining("append-only");
    }

    @Autowired
    private ControlledRegisterRetentionJob retentionJob;

    private ControlledRegisterRetentionJob registersJob() {
        return retentionJob;
    }

    // ---- export validation, CSV injection, PDF scripts ---------------------------------------------------------------------

    @Test
    void exportAndListValidateTheirParametersWithout500() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Range H1"), "Meera Nair");
        String t = today().toString();
        assertThat(export(c.token(), "?from=" + today().plusDays(1) + "&to=" + t + "&format=csv").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(export(c.token(), "?from=2026-13-45&to=" + t + "&format=csv").getStatusCode().is4xxClientError()).isTrue();
        assertThat(export(c.token(), "?from=abc&to=" + t).getStatusCode().is4xxClientError()).isTrue();
        assertThat(export(c.token(), "?from=" + t + "&to=" + t + "&format=docx").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(REG + "?limit=0", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange(REG + "?limit=501", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange(REG + "?cursor=%25%25bad", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // defaults: no dates = last 30 days
        assertThat(export(c.token(), "?format=csv").getStatusCode()).isEqualTo(HttpStatus.OK);
        // a huge range answers (the data is the only limit) and does not fail
        ResponseEntity<byte[]> wide = export(c.token(), "?from=0001-01-01&to=9999-12-31&format=csv");
        assertThat(wide.getStatusCode()).as("huge range").isIn(HttpStatus.OK, HttpStatus.BAD_REQUEST);
        assertThat(new String(export(c.token(), "?from=" + t + "&to=" + t + "&format=csv").getBody(), StandardCharsets.UTF_8)).contains("Qa Range H1");
    }

    @Test
    void csvCellsThatAFormulaEngineWouldRunAreNeutralisedAndQuotesAndCommasSurvive() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Csv H1"), "Meera Nair");
        Object id = entries(c.token()).get(0).get("id");
        Object r1 = correct(c.token(), "IN_H1", id, "patient_name", "=HYPERLINK(\"http://evil\",\"x\")").getBody().get("id");
        Object r2 = correct(c.token(), "IN_H1", r1, "patient_address", "+1 Main St, \"Annex\"").getBody().get("id");
        Object r3 = correct(c.token(), "IN_H1", r2, "prescriber_name", "@SUM(1+1)").getBody().get("id");
        correct(c.token(), "IN_H1", r3, "prescriber_reg_no", "-2+3");
        String csv = exportCsv(c.token());
        String last = csv.strip().lines().reduce((x, y) -> y).orElseThrow();
        assertThat(last).contains("\"'=HYPERLINK(\"\"http://evil\"\",\"\"x\"\")\"").contains("\"'+1 Main St, \"\"Annex\"\"\"").contains("\"'@SUM(1+1)\"").contains("\"'-2+3\"");
    }

    @Test
    void pdfExportOfArabicAndHindiNamesAndPdfSyntaxCharactersAnswers200() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Pdf H1"), "Meera Nair");
        Object id = entries(c.token()).get(0).get("id");
        Object r1 = correct(c.token(), "IN_H1", id, "patient_name", "محمد أحمد").getBody().get("id");
        Object r2 = correct(c.token(), "IN_H1", r1, "patient_address", "सुनीता शर्मा, 12 (Lake) \\ Road").getBody().get("id");
        correct(c.token(), "IN_H1", r2, "prescriber_name", "Dr O'Brien (Jr) \\) \u00e9");
        ResponseEntity<byte[]> pdf = export(c.token(), "?from=" + today() + "&to=" + today() + "&format=pdf");
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(pdf.getBody(), StandardCharsets.ISO_8859_1);
        assertThat(text).startsWith("%PDF").contains("%%EOF");
        assertThat(pdf.getHeaders().getFirst("Content-Type")).startsWith("application/pdf");
        assertThat(exportCsv(c.token())).contains("محمد أحمد").contains("सुनीता शर्मा"); // the CSV keeps the real names
    }

    @Test
    @Disabled("PHL-022-D2 open: the inspector PDF prints every non-Latin-1 character as '?', so an Arabic or Hindi patient or prescriber name is unreadable in the statutory copy (CSV is fine)")
    void PHL_022_D2_open_pdfKeepsNonLatinPatientNames() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Pdf Script H1"), "Meera Nair");
        correct(c.token(), "IN_H1", entries(c.token()).get(0).get("id"), "patient_name", "محمد أحمد");
        String text = new String(export(c.token(), "?from=" + today() + "&to=" + today() + "&format=pdf").getBody(), StandardCharsets.ISO_8859_1);
        assertThat(text).doesNotContain("????");
    }

    // ---- AC4: void / return of an H1 invoice -------------------------------------------------------------------------------

    @Test
    void aReturnOfAnH1LineIsRefusedAndTheRegisterIsUnchanged() {
        Ctx c = ctx();
        String invoice = sellH1(c, h1(c, "Qa Return H1"), "Meera Nair");
        Map<?, ?> inv = exchange("/v1/billing/invoices/" + invoice, HttpMethod.GET, authed(c.token()), Map.class).getBody();
        String lineId = (String) ((Map<?, ?>) ((List<?>) inv.get("lineItems")).get(0)).get("id");
        ResponseEntity<Map> r = exchange("/v1/pharmacy/returns", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("invoiceId", invoice, "lines", List.of(Map.of("invoiceLineId", lineId, "qty", 1, "condition", "sealed")))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(entries(c.token())).hasSize(1);
    }

    @Test
    void PHL_022_D4_open_voidOfAnH1InvoiceLeavesAReferencingEntryInTheRegister() {
        Ctx c = ctx();
        String invoice = sellH1(c, h1(c, "Qa Void H1"), "Meera Nair");
        ResponseEntity<Map> v = exchange("/v1/billing/invoices/" + invoice + "/void", HttpMethod.POST, authedJsonBody(c.token(), Map.of("reason", "Wrong patient")), Map.class);
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).hasSize(2);
        assertThat(e.get(1)).containsEntry("correctsEntryId", e.get(0).get("id")).containsEntry("entryKind", "void");
    }

    // ---- gapless numbering under load; idempotent writer ------------------------------------------------------------------

    @Test
    void concurrentH1SalesGetDistinctGaplessSequenceNumbers() throws Exception {
        Ctx c = ctx();
        String[] item = h1(c, "Qa Race H1");
        int n = 5;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Callable<String>> jobs = new ArrayList<>();
            for (int i = 0; i < n; i++) jobs.add(() -> sellH1(c, item, "Racer"));
            for (Future<String> f : pool.invokeAll(jobs)) assertThat(f.get()).isNotBlank();
        } finally {
            pool.shutdown();
        }
        List<Integer> seqs = su().queryForList("SELECT seq::int FROM controlled_register_entries WHERE tenant_id = ? ORDER BY seq", Integer.class, c.t());
        assertThat(seqs).containsExactly(1, 2, 3, 4, 5);
        assertThat(count("SELECT last_seq::int FROM controlled_register_counters WHERE tenant_id = ? AND register_type = 'IN_H1'", c.t())).isEqualTo(5);
    }

    @Test
    void writingTheIssuesOfAnInvoiceTwiceDoesNotDuplicateEntries() {
        Ctx c = ctx();
        String invoice = sellH1(c, h1(c, "Qa Twice H1"), "Meera Nair");
        inTenantTx(c.t(), () -> {
            registers.recordIssues(UUID.fromString(invoice), c.staff().id());
            registers.recordIssues(UUID.fromString(invoice), c.staff().id());
        });
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT last_seq::int FROM controlled_register_counters WHERE tenant_id = ?", c.t())).isEqualTo(1);
    }

    // ---- AC5: retention ----------------------------------------------------------------------------------------------------

    @Test
    void retainUntilIsEntryDatePlusThreeCalendarYearsAlsoFor29February() {
        assertThat(su().queryForObject("SELECT (DATE '2028-02-29' + INTERVAL '3 years')::date", java.sql.Date.class).toLocalDate())
                .isEqualTo(LocalDate.of(2028, 2, 29).plusYears(3)).isEqualTo(LocalDate.of(2031, 2, 28));
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Retain H1"), "Meera Nair");
        Map<String, Object> e = entries(c.token()).get(0);
        assertThat(LocalDate.parse((String) e.get("retainUntil"))).isEqualTo(LocalDate.parse((String) e.get("entryDate")).plusYears(3));
    }

    @Test
    void purgeFlagCannotDeleteARowThatIsStillInRetentionNorAnUpdateEvenPastIt() {
        Ctx c = ctx();
        sellH1(c, h1(c, "Qa Purge H1"), "Meera Nair");
        UUID id = UUID.fromString((String) entries(c.token()).get(0).get("id"));
        UUID old = UUID.randomUUID();
        su().update("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, recorded_by, recorded_at, entry_date, retain_until) " +
                "SELECT ?, tenant_id, 'IN_H1', 901, 'issue', item_id, 1, recorded_by, now() - interval '4 years', current_date - 1500, current_date - 400 " +
                "FROM controlled_register_entries WHERE id = ?", old, id);
        su().execute((Connection con) -> {
            con.setAutoCommit(false);
            try (Statement s = con.createStatement()) {
                s.execute("SELECT set_config('app.register_purge', 'on', true)");
                assertThatThrownBy(() -> s.execute("UPDATE controlled_register_entries SET qty = 5 WHERE id = '" + old + "'")).hasMessageContaining("append-only");
            } finally {
                con.rollback();
            }
            return null;
        });
        // retain_until = today is not yet "past": the boundary day keeps the row
        UUID boundary = UUID.randomUUID();
        su().update("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, recorded_by, recorded_at, entry_date, retain_until) " +
                "SELECT ?, tenant_id, 'IN_H1', 902, 'issue', item_id, 1, recorded_by, now(), current_date - 1095, current_date FROM controlled_register_entries WHERE id = ?", boundary, id);
        su().execute((Connection con) -> {
            con.setAutoCommit(false);
            try (Statement s = con.createStatement()) {
                s.execute("SELECT set_config('app.register_purge', 'on', true)");
                assertThatThrownBy(() -> s.execute("DELETE FROM controlled_register_entries WHERE id = '" + boundary + "'")).hasMessageContaining("append-only");
            } finally {
                con.rollback();
            }
            return null;
        });
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id IN (?, ?)", old, boundary)).isEqualTo(2);
    }
}
