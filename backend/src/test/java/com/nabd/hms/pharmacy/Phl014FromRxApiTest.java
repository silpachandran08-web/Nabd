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

/** PHL-014 one action: POST /v1/pharmacy/dispenses/from-rx bills the signed e-Rx as prescribed (exact qty, FEFO, catalogue price) and keeps every gate. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl014FromRxApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private static final String URL = "/v1/pharmacy/dispenses/from-rx";

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9198" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "fr" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-014 test")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return new Ctx(tenant, staff, token);
    }

    private UUID item(Ctx c, String name, String schedule) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", !"OTC".equals(schedule), "price", 10.00,
                "taxRatePercent", 12, "scheduleClass", schedule, "inHouse", true, "hsnCode", "3004", "packSize", 10)), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receive(Ctx c, UUID item, int qty, int expiresInDays) {
        return inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("F" + SEQ.incrementAndGet(), LocalDate.now().plusDays(expiresInDays),
                new BigDecimal("12.00"), new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    /** Signs the {name, qty} lines ("1 tab BD x 5 days"), claims the entry and returns its id. */
    private String rx(Ctx c, Object[]... lines) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Fr Patient " + SEQ.incrementAndGet(), "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.staff().id().toString())),
                Map.class).getBody().get("id");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object[] l : lines) {
            items.add(Map.of("drugName", l[0], "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", l[1], "quantityUnit", "tablets"));
        }
        assertThat(exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/counselling", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(c, entry);
        return entry;
    }

    /** PHL-017: the pharmacist's verification of the lines the proposal can fill (the gate the one-click does not skip). */
    private void verify(Ctx c, String entry) {
        List<Map<String, Object>> lines = (List<Map<String, Object>>) exchange("/v1/pharmacy/dispenses/proposal?worklistEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class)
                .getBody().get("lines");
        List<Map<String, Object>> checked = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            if (l.get("itemId") != null && Boolean.TRUE.equals(l.get("inStock"))) checked.add(Map.of("lineRef", l.get("prescriptionItemId"), "itemId", l.get("itemId")));
        }
        if (checked.isEmpty()) return;
        Map alerts = exchange("/v1/pharmacy/worklist/" + entry + "/verification/check", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lines", checked)), Map.class).getBody();
        java.util.Set<Object> needing = new java.util.HashSet<>();
        for (Object a : (List) alerts.get("alerts")) {
            if (Boolean.TRUE.equals(((Map) a).get("requiresDecision"))) needing.add(((Map) a).get("lineRef"));
        }
        List<Map<String, Object>> decisions = new ArrayList<>();
        for (Map<String, Object> l : checked) {
            decisions.add(needing.contains(l.get("lineRef")) ? Map.of("lineRef", l.get("lineRef"), "itemId", l.get("itemId"), "decision", "override", "reason", "test override")
                    : Map.of("lineRef", l.get("lineRef"), "itemId", l.get("itemId"), "decision", "ok"));
        }
        ResponseEntity<Map> v = exchange("/v1/pharmacy/worklist/" + entry + "/verification", HttpMethod.POST,
                authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(), Map.of("lineDecisions", decisions)), Map.class);
        assertThat(v.getStatusCode()).as("verification %s", v.getBody()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> fromRx(Ctx c, String key, String entry, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("worklistEntryId", entry));
        body.putAll(extra);
        return exchange(URL, HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
    }

    /** A signed line is immutable: change it past the guard on one connection (as Phl015PartialBalanceApiTest does). */
    private void forceLine(String sql, Object... args) {
        su().execute((java.sql.Connection con) -> {
            try (java.sql.Statement st = con.createStatement()) {
                st.execute("SET session_replication_role = replica");
                st.executeUpdate(String.format(sql.replace("?", "'%s'"), args));
                st.execute("SET session_replication_role = DEFAULT");
            }
            return null;
        });
    }

    private int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    @Test
    void oneClickBillsTheExactPrescribedQuantityFefoAndLeavesUnfillableLinesOpen() {
        Ctx c = ctx();
        UUID a = item(c, "Fr alpha", "OTC"), expiredOnly = item(c, "Fr beta", "OTC");
        UUID soon = receive(c, a, 3, 100), later = receive(c, a, 20, 300);
        UUID old = receive(c, expiredOnly, 20, 30);
        su().update("UPDATE stock_batches SET expiry_date = current_date - 5 WHERE id = ?", old); // only expired stock: never offered
        String entry = rx(c, new Object[]{"Fr alpha", 7}, new Object[]{"Fr beta", 10}, new Object[]{"Fr unknown brand", 10});

        ResponseEntity<Map> r = fromRx(c, UUID.randomUUID().toString(), entry, Map.of());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("status", "partially_dispensed").containsEntry("replayed", false);
        assertThat((List) r.getBody().get("skippedPrescriptionItemIds")).hasSize(2);
        UUID invoice = UUID.fromString((String) r.getBody().get("invoiceId"));

        // exact prescribed quantity (7, not a 10-tablet pack), FEFO (soonest batch first), catalogue price and tax from the server
        assertThat(count("SELECT sum(quantity)::int FROM invoice_line_items WHERE invoice_id = ?", invoice)).isEqualTo(7);
        assertThat(su().queryForList("SELECT unit_price::numeric(10,2)::text || '/' || tax_rate_percent::int FROM invoice_line_items WHERE invoice_id = ?", String.class, invoice))
                .containsExactly("10.00/12");
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", soon)).isZero();
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", later)).isEqualTo(16);
        assertThat(su().queryForObject("SELECT status FROM pharmacy_worklist_entries WHERE id = ?::uuid", String.class, entry)).isEqualTo("partially_dispensed");
    }

    @Test
    void repeatingTheClickCreatesNothingTwice() {
        Ctx c = ctx();
        UUID a = item(c, "Fr idem", "OTC");
        receive(c, a, 30, 200);
        String entry = rx(c, new Object[]{"Fr idem", 10});
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> one = fromRx(c, key, entry, Map.of());
        ResponseEntity<Map> sameKey = fromRx(c, key, entry, Map.of());
        ResponseEntity<Map> newKey = fromRx(c, UUID.randomUUID().toString(), entry, Map.of());
        assertThat(one.getStatusCode()).as("%s", one.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(sameKey.getBody().get("dispenseId")).isEqualTo(one.getBody().get("dispenseId"));
        assertThat(newKey.getStatusCode()).as("%s", newKey.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(newKey.getBody()).containsEntry("dispenseId", one.getBody().get("dispenseId")).containsEntry("replayed", true);
        assertThat(newKey.getBody().get("invoiceNumber")).isNotNull().isEqualTo(one.getBody().get("invoiceNumber"));
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'dispense'", c.t())).isEqualTo(1);
        assertThat(count("SELECT stock_qty FROM charge_catalogue WHERE id = ?", a)).isEqualTo(20);
    }

    @Test
    void nothingFillableIs400AndAnUnclaimedEntryIs409AndNothingIsWritten() {
        Ctx c = ctx();
        item(c, "Fr nobody stocks this", "OTC"); // mapped, but no stock at all
        String entry = rx(c, new Object[]{"Fr nobody stocks this", 10});
        ResponseEntity<Map> none = fromRx(c, UUID.randomUUID().toString(), entry, Map.of());
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();

        Ctx d = ctx();
        UUID a = item(d, "Fr unclaimed", "OTC");
        receive(d, a, 30, 200);
        String e2 = rx(d, new Object[]{"Fr unclaimed", 10});
        su().update("UPDATE pharmacy_worklist_entries SET status = 'new', claimed_by = NULL, claimed_at = NULL WHERE id = ?::uuid", e2);
        assertThat(fromRx(d, UUID.randomUUID().toString(), e2, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", d.t())).isZero();
    }

    @Test
    void aControlledDrugStillNeedsTheScheduleAckAndAWitnessAndTheShelfIsUntouchedWithoutThem() {
        Ctx c = ctx();
        UUID ndps = item(c, "Fr ndps", "IN_NDPS");
        UUID batch = receive(c, ndps, 10, 300);
        String entry = rx(c, new Object[]{"Fr ndps", 2});
        ResponseEntity<Map> bare = fromRx(c, UUID.randomUUID().toString(), entry, Map.of());
        assertThat(bare.getStatusCode().is2xxSuccessful()).as("%s", bare.getBody()).isFalse();
        ResponseEntity<Map> noWitness = fromRx(c, UUID.randomUUID().toString(), entry, Map.of("scheduleAckReason", "Checked the prescription"));
        assertThat(noWitness.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(noWitness.getBody().toString()).contains("witness-required");
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", batch)).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();
    }

    @Test
    void anotherClinicCannotBillThisEntry() {
        Ctx c = ctx();
        UUID a = item(c, "Fr tenant", "OTC");
        receive(c, a, 30, 200);
        String entry = rx(c, new Object[]{"Fr tenant", 10});
        assertThat(fromRx(ctx(), UUID.randomUUID().toString(), entry, Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();
    }

    /** B1: the sig is unreadable (no frequency) and the line has 2 refills: one click must not bill qty x 3. */
    @Test
    void anUnreadableSigWithRefillsIsNeverBilledAsTheWholeRefillAllowance() {
        Ctx c = ctx();
        UUID a = item(c, "Fr refill", "OTC");
        UUID batch = receive(c, a, 100, 300);
        String entry = rx(c, new Object[]{"Fr refill", 30});
        forceLine("UPDATE prescription_items SET refills_allowed = 2, frequency = 'as directed', dosage = 'as needed', duration = NULL WHERE tenant_id = ?", c.t());
        ResponseEntity<Map> r = fromRx(c, UUID.randomUUID().toString(), entry, Map.of());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST); // nothing fillable: left for the pharmacist
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", batch)).isEqualTo(100);
    }

    /** B1: a readable sig that needs more than the prescribed quantity of one fill (2 x 4 x 5 = 40 > 12) is capped at the prescribed 12, never 40. */
    @Test
    void aSigAboveThePrescribedQuantityIsCappedNotOverDispensed() {
        Ctx c = ctx();
        UUID a = item(c, "Fr big sig", "OTC"), b = item(c, "Fr ok sig", "OTC");
        receive(c, a, 100, 300);
        receive(c, b, 100, 300);
        String entry = rx(c, new Object[]{"Fr big sig", 12}, new Object[]{"Fr ok sig", 10});
        forceLine("UPDATE prescription_items SET frequency = 'QID', dosage = '2 tab' WHERE tenant_id = ? AND drug_name = 'Fr big sig'", c.t()); // 2 x 4 x 5 = 40 > 12
        ResponseEntity<Map> r = fromRx(c, UUID.randomUUID().toString(), entry, Map.of());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(count("SELECT sum(quantity)::int FROM invoice_line_items WHERE invoice_id = ?::uuid", (String) r.getBody().get("invoiceId"))).isEqualTo(22); // 12 + 10
    }

    /** M2: a cancelled or expired entry is 409 even with a prior partial bill (which used to replay as 201). */
    @Test
    void aCancelledOrExpiredEntryIsRefusedBeforeAnyReplay() {
        Ctx c = ctx();
        UUID a = item(c, "Fr cancel", "OTC");
        receive(c, a, 100, 300);
        String entry = rx(c, new Object[]{"Fr cancel", 10}, new Object[]{"Fr cancel unknown", 10});
        assertThat(fromRx(c, UUID.randomUUID().toString(), entry, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED); // partial bill
        su().update("UPDATE pharmacy_worklist_entries SET status = 'cancelled' WHERE id = ?::uuid", entry);
        assertThat(fromRx(c, UUID.randomUUID().toString(), entry, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        su().update("UPDATE pharmacy_worklist_entries SET status = 'expired' WHERE id = ?::uuid", entry);
        assertThat(fromRx(c, UUID.randomUUID().toString(), entry, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isEqualTo(1);
    }

    /** RC7-D2: one-click refuses more than one scheduled line (Schedule H/H1/X/NDPS) so one reason never acknowledges multiple scheduled medicines. */
    @Test
    void rc7d2_moreThanOneScheduledLineRefusesOneClickAndLeavesShelfUntouched() {
        Ctx c = ctx();
        UUID h1a = item(c, "Fr H1 one", "IN_H1"), h1b = item(c, "Fr H1 two", "IN_H1");
        UUID batchA = receive(c, h1a, 20, 300), batchB = receive(c, h1b, 20, 300);
        String twoH1 = rx(c, new Object[]{"Fr H1 one", 5}, new Object[]{"Fr H1 two", 5});
        ResponseEntity<Map> refusedH1 = fromRx(c, UUID.randomUUID().toString(), twoH1, Map.of("scheduleAckReason", "Verified both"));
        assertThat(refusedH1.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(refusedH1.getBody().get("type"))).endsWith("multiple-scheduled-lines");
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", batchA)).isEqualTo(20);
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", batchB)).isEqualTo(20);

        UUID h = item(c, "Fr H one", "IN_H"), otc = item(c, "Fr OTC ok", "OTC");
        receive(c, h, 20, 300);
        receive(c, otc, 20, 300);
        String mixedTwoScheduled = rx(c, new Object[]{"Fr H one", 5}, new Object[]{"Fr H1 one", 5});
        assertThat(fromRx(c, UUID.randomUUID().toString(), mixedTwoScheduled, Map.of("scheduleAckReason", "Verified")).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // One scheduled line + one OTC line is still allowed in one click
        String oneScheduledPlusOtc = rx(c, new Object[]{"Fr H one", 5}, new Object[]{"Fr OTC ok", 5});
        assertThat(fromRx(c, UUID.randomUUID().toString(), oneScheduledPlusOtc, Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
    }
}
