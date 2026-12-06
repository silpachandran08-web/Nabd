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

/** PHL-014: one action dispenses an e-Rx into a pre-filled bill with FEFO batches (AC1-AC5; AC6 tax lines are asserted for India here). */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl014DispenseApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);

    @Autowired
    private StockCommands stock;
    @Autowired
    private OutboxDispatcher dispatcher;

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p14" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-014 test")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    private UUID item(Clinic c, String name, Integer packSize) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 10.00, "taxRatePercent", 12, "scheduleClass", "OTC",
                "inHouse", true, "hsnCode", "3004"));
        if (packSize != null) body.put("packSize", packSize);
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receive(Clinic c, UUID item, int qty, int expiresInDays) {
        return inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(expiresInDays),
                new BigDecimal("12.00"), new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    private String visit(Clinic c, String patientName) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", patientName, "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
    }

    /** Signs "1 tab BD x 5 days" lines {name, qty}; returns the prescription item ids in order. */
    private List<String> sign(Clinic c, String qe, Object[]... lines) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object[] l : lines) {
            items.add(Map.of("drugName", l[0], "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", l[1], "quantityUnit", "tablets"));
        }
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<String> ids = new ArrayList<>();
        for (Object o : (List<?>) saved.getBody().get("items")) ids.add((String) ((Map<?, ?>) o).get("id"));
        for (int i = 0; i < 5; i++) dispatcher.poll(); // clinical.rx.signed.v1 -> the worklist entry
        return ids;
    }

    private String entryId(Clinic c) {
        return su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
    }

    private void claim(Clinic c, String entry) {
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> proposal(Clinic c, String entry) {
        return exchange("/v1/pharmacy/dispenses/proposal?worklistEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
    }

    private static Map<String, Object> line(String rxItem, Object item, int qty) {
        Map<String, Object> m = new HashMap<>();
        m.put("prescriptionItemId", rxItem);
        m.put("itemId", item.toString());
        m.put("qty", qty);
        return m;
    }

    private ResponseEntity<Map> dispense(Clinic c, String key, String entry, List<Map<String, Object>> lines) {
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST,
                authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, Map.of("worklistEntryId", entry, "lines", lines)), Map.class);
    }

    private int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    // ---------------- AC1 + AC3 + AC5 + AC6(IN): a 4-line Rx, pre-filled, committed as one dispense ----------------

    @Test
    void aFourLineRxIsPrefilledAndDispensedIntoOneInvoiceWithBatchesStockAndHistory() {
        Clinic c = clinic();
        UUID a = item(c, "Pf alpha", 10), b = item(c, "Pf beta", null), d = item(c, "Pf gamma", null), e = item(c, "Pf delta", null);
        UUID soon = receive(c, a, 6, 100), later = receive(c, a, 20, 300); // FEFO: the 10 tablets span both batches, soonest first
        receive(c, b, 20, 200);
        receive(c, d, 20, 200);
        receive(c, e, 20, 200);
        String qe = visit(c, "Meera Nair");
        List<String> rx = sign(c, qe, new Object[]{"Pf alpha", 10}, new Object[]{"Pf beta", 10}, new Object[]{"Pf gamma", 10}, new Object[]{"Pf delta", 10});
        String entry = entryId(c);
        claim(c, entry);

        ResponseEntity<Map> p = proposal(c, entry);
        assertThat(p.getStatusCode()).as("%s", p.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> pl = (List<Map<String, Object>>) p.getBody().get("lines");
        assertThat(pl).hasSize(4).allSatisfy(l -> assertThat(l).containsEntry("inStock", true));
        Map<String, Object> first = pl.get(0); // AC3: "1 tab BD x 5 days" is 10 tablets = one 10-tablet strip
        assertThat(first).containsEntry("proposedQty", 10).containsEntry("packSize", 10).containsEntry("itemId", a.toString());
        List<Map<String, Object>> batches = (List<Map<String, Object>>) first.get("batches");
        assertThat(batches).extracting(x -> x.get("batchId")).containsExactly(soon.toString(), later.toString());
        assertThat(batches).extracting(x -> x.get("qty")).containsExactly(6, 4);

        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < 4; i++) lines.add(line(rx.get(i), pl.get(i).get("itemId"), (Integer) pl.get(i).get("proposedQty")));
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> done = dispense(c, key, entry, lines);
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(done.getBody()).containsEntry("status", "dispensed");
        assertThat(done.getBody().get("invoiceNumber")).isNotNull();
        UUID dispenseId = UUID.fromString((String) done.getBody().get("dispenseId")), invoiceId = UUID.fromString((String) done.getBody().get("invoiceId"));

        // one invoice, four lines, tax and HSN on each (AC6, India); one movement per batch leg; dispense lines carry the batches
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(su().queryForList("SELECT sac_hsn || '/' || tax_rate_percent::int AS x FROM invoice_line_items WHERE invoice_id = ?", String.class, invoiceId))
                .hasSize(4).allMatch("3004/12"::equals);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND invoice_id = ? AND kind = 'dispense'", c.t(), invoiceId)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM dispense_lines WHERE tenant_id = ? AND dispense_id = ? AND batch_id IS NOT NULL", c.t(), dispenseId)).isEqualTo(5);
        assertThat(count("SELECT stock_qty FROM charge_catalogue WHERE id = ?", a)).isEqualTo(16);
        assertThat(count("SELECT remaining::int FROM rx_fill_status WHERE tenant_id = ? AND prescription_item_id = ?::uuid", c.t(), rx.get(0))).isZero();

        // AC5: the entry is dispensed, and the patient's history names the prescriber and the dispenser
        assertThat(su().queryForObject("SELECT status FROM pharmacy_worklist_entries WHERE id = ?::uuid", String.class, entry)).isEqualTo("dispensed");
        ResponseEntity<Map> got = exchange("/v1/pharmacy/dispenses/" + dispenseId, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(got.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) got.getBody().get("lines")).hasSize(5);
        String patientId = (String) got.getBody().get("patientId");
        ResponseEntity<Map> history = exchange("/v1/patients/" + patientId + "/dispenses", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(history.getStatusCode()).as("%s", history.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> hist = (List<Map<String, Object>>) history.getBody().get("items");
        assertThat(hist).hasSize(1);
        assertThat(hist.get(0)).containsEntry("prescriberId", c.staff().id().toString()).containsEntry("dispensedBy", c.staff().id().toString())
                .containsEntry("prescriberName", su().queryForObject("SELECT name FROM staff WHERE id = ?", String.class, c.staff().id()));
        assertThat(history.getBody().get("nextCursor")).isNull();
        assertThat(su().queryForObject("SELECT prescriber_reg_no FROM dispenses WHERE id = ?::uuid", String.class, dispenseId.toString())).isNotBlank(); // the prescriber's council number

        // audit row and event (ids and quantities only)
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.dispensed' AND entity_id = ?::uuid", c.t(), dispenseId.toString())).isEqualTo(1);
        List<String> ev = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.dispensed.v1'", String.class, c.t());
        assertThat(ev).hasSize(1).first().asString().contains("\"dispenseId\": \"" + dispenseId + "\"").contains("\"partial\": false").doesNotContain("Meera");

        // a nurse-less stranger clinic cannot read it (cross-tenant 404)
        Clinic other = clinic();
        assertThat(exchange("/v1/pharmacy/dispenses/" + dispenseId, HttpMethod.GET, authed(other.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---------------- AC4: a retry with the same key creates nothing twice ----------------

    @Test
    void aRetryWithTheSameIdempotencyKeyCreatesNoSecondInvoiceOrMovement() {
        Clinic c = clinic();
        UUID a = item(c, "Id alpha", null);
        receive(c, a, 30, 200);
        String qe = visit(c, "Retry Patient");
        List<String> rx = sign(c, qe, new Object[]{"Id alpha", 10});
        String entry = entryId(c);
        claim(c, entry);
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> one = dispense(c, key, entry, List.of(line(rx.get(0), a, 10)));
        ResponseEntity<Map> two = dispense(c, key, entry, List.of(line(rx.get(0), a, 10)));
        assertThat(one.getStatusCode()).as("%s", one.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(two.getBody().get("dispenseId")).isEqualTo(one.getBody().get("dispenseId"));
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'dispense'", c.t())).isEqualTo(1);
        assertThat(count("SELECT stock_qty FROM charge_catalogue WHERE id = ?", a)).isEqualTo(20);
    }

    // ---------------- AC2 + errors: choose item, not claimed, no stock, quantity used up ----------------

    @Test
    void anUnmappedLineAsksForAnItemAndTheServerRefusesAnUnresolvedLineOrAnUnclaimedEntry() {
        Clinic c = clinic();
        UUID a = item(c, "Er alpha", null);
        receive(c, a, 30, 200);
        receive(c, item(c, "Er mapped", null), 5, 200); // a mapped line the pharmacist will not dispense
        String qe = visit(c, "Errors Patient");
        List<String> rx = sign(c, qe, new Object[]{"Er alpha", 10}, new Object[]{"Er unknown brand", 10}, new Object[]{"Er mapped", 10});
        String entry = entryId(c);

        assertThat(dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10))).getStatusCode()).as("not claimed").isEqualTo(HttpStatus.CONFLICT);
        claim(c, entry);
        List<Map<String, Object>> pl = (List<Map<String, Object>>) proposal(c, entry).getBody().get("lines");
        assertThat(pl.get(1)).as("no item matches the drug: choose item").containsEntry("itemId", null).containsEntry("inStock", false);

        Map<String, Object> unresolved = new HashMap<>(Map.of("prescriptionItemId", rx.get(1)));
        ResponseEntity<Map> bad = dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10), unresolved));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();

        ResponseEntity<Map> over = dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 11)));
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(over.getBody().get("type"))).endsWith("rx-quantity-exhausted");

        // the other lines are marked not dispensed: the first is billed and the entry stays open (partially dispensed)
        Map<String, Object> skipped = new HashMap<>(Map.of("prescriptionItemId", rx.get(1), "notDispensedReason", "Brand not available"));
        Map<String, Object> skipped2 = new HashMap<>(Map.of("prescriptionItemId", rx.get(2), "notDispensedReason", "Patient has it"));
        ResponseEntity<Map> part = dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10), skipped, skipped2));
        assertThat(part.getStatusCode()).as("%s", part.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(part.getBody()).containsEntry("status", "partially_dispensed");
    }

    @Test
    void notEnoughOnTheShelfIs409InsufficientStockAndNothingIsWritten() {
        Clinic c = clinic();
        UUID a = item(c, "Sh alpha", null);
        receive(c, a, 3, 200);
        List<String> rx = sign(c, visit(c, "Short Patient"), new Object[]{"Sh alpha", 10});
        String entry = entryId(c);
        claim(c, entry);
        ResponseEntity<Map> r = dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10)));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody().get("type"))).endsWith("insufficient-stock");
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isZero();
        assertThat(count("SELECT stock_qty FROM charge_catalogue WHERE id = ?", a)).isEqualTo(3);
    }

    // ---------------- QA additions: a second key cannot re-dispense an exhausted line; another tenant cannot dispense or preview ----------------

    @Test
    void aSecondDispenseOfAnExhaustedLineWithADifferentKeyIsRefusedAndWritesNothing() {
        Clinic c = clinic();
        UUID a = item(c, "Qa alpha", null), b = item(c, "Qa beta", null);
        receive(c, a, 40, 200);
        receive(c, b, 40, 200);
        List<String> rx = sign(c, visit(c, "Twice Patient"), new Object[]{"Qa alpha", 10}, new Object[]{"Qa beta", 10});
        String entry = entryId(c);
        claim(c, entry);
        Map<String, Object> skip = new HashMap<>(Map.of("prescriptionItemId", rx.get(1), "notDispensedReason", "later"));
        assertThat(dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10), skip)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> again = dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10), skip));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(again.getBody().get("type"))).endsWith("rx-quantity-exhausted");
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispenses WHERE tenant_id = ?", c.t())).isEqualTo(1);
        assertThat(count("SELECT stock_qty FROM charge_catalogue WHERE id = ?", a)).isEqualTo(30);
    }

    @Test
    void anotherTenantCannotPreviewOrDispenseThisClinicsEntry() {
        Clinic c = clinic();
        UUID a = item(c, "Xt alpha", null);
        receive(c, a, 30, 200);
        List<String> rx = sign(c, visit(c, "Tenant Patient"), new Object[]{"Xt alpha", 10});
        String entry = entryId(c);
        claim(c, entry);
        Clinic other = clinic();
        assertThat(proposal(other, entry).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(dispense(other, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id IN (?, ?)", c.t(), other.t())).isZero();
        assertThat(count("SELECT stock_qty FROM charge_catalogue WHERE id = ?", a)).isEqualTo(30);
    }

    // ---------------- PHL-006: FEFO override on the HTTP path, expired block, mid-course ----------------

    private Map<String, Object> overrideLine(String rxItem, UUID item, int qty, UUID batch, String reason) {
        Map<String, Object> m = line(rxItem, item, qty);
        m.put("batchPicks", List.of(Map.of("batchId", batch.toString(), "qty", qty)));
        if (reason != null) m.put("fefoOverrideReason", reason);
        return m;
    }

    @Test
    void aFefoOverrideNeedsAReasonIsStoredOnTheDispenseLineAndAuditedAndAnExpiredBatchIs422() {
        Clinic c = clinic();
        UUID a = item(c, "Fo alpha", null);
        UUID soon = receive(c, a, 20, 100), later = receive(c, a, 20, 300), stale = receive(c, a, 20, 200);
        su().update("UPDATE stock_batches SET expiry_date = current_date - 5 WHERE id = ?", stale);
        List<String> rx = sign(c, visit(c, "Override Patient"), new Object[]{"Fo alpha", 10});
        String entry = entryId(c);
        claim(c, entry);

        ResponseEntity<Map> noReason = dispense(c, UUID.randomUUID().toString(), entry, List.of(overrideLine(rx.get(0), a, 10, later, null)));
        assertThat(noReason.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(noReason.getBody().get("type"))).endsWith("override-reason-required");
        ResponseEntity<Map> expired = dispense(c, UUID.randomUUID().toString(), entry, List.of(overrideLine(rx.get(0), a, 10, stale, "patient asked")));
        assertThat(expired.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(expired.getBody().get("type"))).endsWith("batch-expired");
        assertThat(count("SELECT count(*) FROM invoices WHERE tenant_id = ?", c.t())).isZero();
        assertThat(count("SELECT count(*) FROM pharmacy_stock_movements WHERE tenant_id = ? AND kind = 'dispense'", c.t())).isZero();

        ResponseEntity<Map> ok = dispense(c, UUID.randomUUID().toString(), entry, List.of(overrideLine(rx.get(0), a, 10, later, "longer-dated pack")));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID dispenseId = UUID.fromString((String) ok.getBody().get("dispenseId"));
        assertThat(su().queryForObject("SELECT batch_id FROM dispense_lines WHERE dispense_id = ?", UUID.class, dispenseId)).isEqualTo(later);
        assertThat(su().queryForObject("SELECT fefo_override_reason FROM dispense_lines WHERE dispense_id = ?", String.class, dispenseId)).isEqualTo("longer-dated pack");
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", soon)).isEqualTo(20);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.fefo_overridden'", c.t())).isEqualTo(1);
    }

    @Test
    void aBatchThatExpiresMidCourseIsFlaggedAndSkippedWhenOtherStockCoversTheLine() {
        Clinic c = clinic();
        UUID a = item(c, "Mc alpha", null), b = item(c, "Mc beta", null);
        UUID soonA = receive(c, a, 20, 3), laterA = receive(c, a, 20, 300); // a 5-day course: the 3-day batch runs out first
        UUID soonB = receive(c, b, 20, 3);
        List<String> rx = sign(c, visit(c, "Course Patient"), new Object[]{"Mc alpha", 10}, new Object[]{"Mc beta", 10});
        String entry = entryId(c);
        claim(c, entry);
        List<Map<String, Object>> pl = (List<Map<String, Object>>) proposal(c, entry).getBody().get("lines");
        List<Map<String, Object>> ba = (List<Map<String, Object>>) pl.get(0).get("batches"), bb = (List<Map<String, Object>>) pl.get(1).get("batches");
        assertThat(ba).extracting(x -> x.get("batchId")).containsExactly(laterA.toString());
        assertThat(bb).extracting(x -> x.get("batchId")).containsExactly(soonB.toString());
        assertThat(bb.get(0)).containsEntry("warning", "expires-mid-course");
        ResponseEntity<Map> done = dispense(c, UUID.randomUUID().toString(), entry, List.of(line(rx.get(0), a, 10), line(rx.get(1), b, 10)));
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", soonA)).isEqualTo(20); // billing used the same pick as the proposal
        assertThat(count("SELECT qty_on_hand FROM stock_batches WHERE id = ?", laterA)).isEqualTo(10);
    }
}
