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

/** PHL-022 (rev-code-4): a "dispense anyway" shortfall on a Schedule H1 drug still writes the statutory register row. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl022ShortfallRegisterApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private static final String REG = "/v1/pharmacy/registers/IN_H1";

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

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

    private String[] h1(Ctx c, String name, int stockQty) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", true, "hsnCode", "3004",
                "price", 10.00, "taxRatePercent", 0, "stockQty", stockQty, "scheduleClass", "IN_H1")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("item %s", r.getBody()).isTrue();
        return new String[]{(String) r.getBody().get("id"), (String) r.getBody().get("code")};
    }

    private ResponseEntity<Map> sellShort(Ctx c, String[] item, int qty) {
        Map<String, Object> l = saleLine(item[1], qty, paperRx(c, "Meera Nair", item[0]).get(0));
        l.put("shortfallReason", "Shelf count not updated");
        return sale(c, l);
    }

    @Test
    void dispenseAnywayAtZeroStockWritesTheFullH1RowAndVoidReversesIt() {
        Ctx c = ctx();
        String[] d = h1(c, "Sf H1 zero", 0);
        ResponseEntity<Map> s = sellShort(c, d, 2);
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND item_id = ?::uuid AND kind = 'dispense'", c.t(), d[0])).isZero();
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).hasSize(1);
        assertThat(e.get(0)).containsEntry("itemId", d[0]).containsEntry("qty", 2).containsEntry("entryKind", "issue")
                .containsEntry("patientName", "Meera Nair").containsEntry("prescriberName", "Dr Qa Prescriber");
        assertThat(e.get(0).get("prescriberRegNo")).isNotNull();
        assertThat(e.get(0).get("batchNo")).isNull();

        ResponseEntity<Map> v = exchange("/v1/billing/invoices/" + s.getBody().get("id") + "/void", HttpMethod.POST,
                authedJsonBody(c.token(), Map.of("reason", "test void")), Map.class);
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(entries(c.token())).extracting(m -> m.get("entryKind")).containsExactly("issue", "void");
    }

    @Test
    void partialShortfallWritesOneRowForTheStockLegAndOneForTheShortfall() {
        Ctx c = ctx();
        String[] d = h1(c, "Sf H1 part", 1);
        assertThat(sellShort(c, d, 3).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).extracting(m -> m.get("qty")).containsExactlyInAnyOrder(1, 2);
        assertThat(e).allSatisfy(m -> assertThat(m).containsEntry("patientName", "Meera Nair").containsEntry("entryKind", "issue"));
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.t())).isEqualTo(2);
    }

    /** Opus gate #1: two H1 lines of the same drug on one invoice (two Rx, two prescribers): each shortfall row carries its own line's Rx. */
    @Test
    void twoRxForTheSameH1DrugOnOneInvoiceEachShortfallRowKeepsItsOwnRx() {
        Ctx c = ctx();
        String[] d = h1(c, "Sf H1 two rx", 0);
        List<String> rxA = paperRx(c, "Patient Alpha", d[0]);
        List<String> rxB = paperRx(c, "Patient Bravo", d[0]);
        Map<String, Object> a = saleLine(d[1], 1, rxA.get(0));
        a.put("shortfallReason", "Shelf count not updated");
        Map<String, Object> b = saleLine(d[1], 2, rxB.get(0));
        b.put("shortfallReason", "Shelf count not updated");
        assertThat(sale(c, a, b).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> e = entries(c.token());
        assertThat(e).hasSize(2);
        Map<Object, Object> nameByQty = new HashMap<>();
        e.forEach(m -> nameByQty.put(m.get("qty"), m.get("patientName")));
        assertThat(nameByQty).containsEntry(1, "Patient Alpha").containsEntry(2, "Patient Bravo");
    }
}
