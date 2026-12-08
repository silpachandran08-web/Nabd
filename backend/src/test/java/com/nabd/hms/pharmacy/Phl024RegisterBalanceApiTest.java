package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchAdjustment;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PHL-024: the NDPS/SFDA/MOHAP/MOPH controlled-drug register: running balance = previous + delta, a witness (not the entrant) on every row, a hash chain,
 * the nightly reconciliation that flags and never adjusts, and the per-market export templates.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl024RegisterBalanceApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(7400000);
    private static final String REG = "/v1/pharmacy/registers/IN_NDPS";

    @Autowired StockCommands stock;
    @Autowired ControlledRegisterReconcileJob job;

    private record Clinic(SeededTenant tenant, String token, UUID staffId) {
        UUID t() {
            return tenant.id();
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9194" + String.format("%08d", PHONE.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), UUID.randomUUID().toString().substring(0, 8) + "@p24.test", phone(), false);
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-024 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        su().update("UPDATE staff SET name = 'Entrant Pharmacist' WHERE id = ?", staff.id());
        return new Clinic(tenant, token, staff.id());
    }

    private SeededStaff witness(Clinic c, String name) {
        UUID role = seedRole(c.t(), name + " role " + UUID.randomUUID().toString().substring(0, 6), false, new ModuleGrant("pharmacy", true, true, true, false, true, false, false));
        SeededStaff s = seedStaff(c.tenant(), role, UUID.randomUUID().toString().substring(0, 8) + "@p24.test", phone(), false);
        su().update("UPDATE staff SET name = ? WHERE id = ?", name, s.id());
        return s;
    }

    private UUID ndpsItem(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", "Controlled ampoule " + UUID.randomUUID().toString().substring(0, 6), "isRx", true, "price", 100.00, "taxRatePercent", 12.00, "scheduleClass", "IN_NDPS")), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID batch(Clinic c, UUID item, String no, int qty) {
        return inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt(no, LocalDate.now().plusDays(400), new BigDecimal("20.00"), new BigDecimal("5.0000"), qty, "A1", null, null),
                c.staffId(), "GRN " + no).batchId());
    }

    private void adjust(Clinic c, UUID batch, int delta, UUID witnessId) {
        inTenantTx(c.t(), () -> stock.adjustBatches(List.of(new BatchAdjustment(batch, delta, "count_correction", "PHL-024 test")), c.staffId(), witnessId, "stock_take", UUID.randomUUID()));
    }

    private List<Map<String, Object>> rows(UUID batch) {
        return su().queryForList("SELECT seq, entry_kind, qty, qty_delta, running_balance, witness_staff_id, recorded_by, row_hash, prev_hash FROM controlled_register_entries " +
                "WHERE batch_id = ? ORDER BY seq", batch);
    }

    private List<Map> balances(Clinic c, String type) {
        ResponseEntity<List> r = exchange("/v1/pharmacy/registers/" + type + "/balances", HttpMethod.GET, authed(c.token()), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private static String code(ApiException e) {
        return e.typeSlug();
    }

    // ---- AC1: every movement writes balance = previous + delta and the witness -----------------------------------------------------

    @Test
    void everyMovementWritesTheRunningBalanceAndTheWitnessAndNeverTheEntrant() {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-1", 10);
        SeededStaff w = witness(c, "Second Pharmacist");

        adjust(c, b, -3, w.id());
        adjust(c, b, 5, w.id());
        adjust(c, b, -12, w.id());
        List<Map<String, Object>> rows = rows(b);
        assertThat(rows).extracting(r -> r.get("running_balance")).containsExactly(7, 12, 0); // opens at the stock's 10, then previous + delta
        assertThat(rows).extracting(r -> r.get("qty_delta")).containsExactly(-3, 5, -12);
        assertThat(rows).extracting(r -> r.get("qty")).containsExactly(3, 5, 12);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.get("witness_staff_id")).isEqualTo(w.id());
            assertThat(r.get("recorded_by")).isEqualTo(c.staffId());
            assertThat(r.get("entry_kind")).isEqualTo("adjustment");
        });

        assertThatThrownBy(() -> adjust(c, b, 1, null)).isInstanceOfSatisfying(ApiException.class, e -> assertThat(code(e)).isEqualTo("witness-required"));
        assertThatThrownBy(() -> adjust(c, b, 1, c.staffId())).as("the entrant cannot witness").isInstanceOfSatisfying(ApiException.class, e -> assertThat(code(e)).isEqualTo("witness-required"));
        assertThat(rows(b)).as("a refused movement leaves no row and no stock change").hasSize(3);
        assertThat(su().queryForObject("SELECT qty_on_hand FROM stock_batches WHERE id = ?", Integer.class, b)).isZero();
    }

    @Test
    void theTableRefusesAWitnessRegisterRowWithoutBalanceOrWitnessAndWithTheEntrantAsWitness() {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        String sql = "INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, running_balance, witness_staff_id, recorded_by, recorded_at, entry_date, retain_until) " +
                "VALUES (?, ?, 'IN_NDPS', ?, 'issue', ?, 1, ?, ?, ?, now(), current_date, current_date + 1000)";
        assertThatThrownBy(() -> su().update(sql, UUID.randomUUID(), c.t(), 9001, item, 5, null, c.staffId())).as("no witness").hasMessageContaining("balance_witness_ck");
        assertThatThrownBy(() -> su().update(sql, UUID.randomUUID(), c.t(), 9002, item, null, c.staffId(), c.staffId())).as("no balance").hasMessageContaining("balance_witness_ck");
        assertThatThrownBy(() -> su().update(sql, UUID.randomUUID(), c.t(), 9003, item, 5, c.staffId(), c.staffId())).as("entrant as witness").hasMessageContaining("witness_differs_ck");
    }

    @Test
    void runningBalanceStaysExactUnderConcurrentMovements() throws Exception {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-C", 100);
        SeededStaff w = witness(c, "Concurrent Witness");
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        List<Future<?>> done = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int delta = i % 2 == 0 ? 3 : -2;
            done.add(pool.submit(() -> adjust(c, b, delta, w.id())));
        }
        for (Future<?> f : done) {
            f.get();
        }
        pool.shutdown();
        List<Map<String, Object>> rows = rows(b);
        assertThat(rows).hasSize(n);
        int run = 100;
        for (Map<String, Object> r : rows) {
            run += (Integer) r.get("qty_delta");
            assertThat(r.get("running_balance")).as("seq %s", r.get("seq")).isEqualTo(run);
        }
        assertThat(run).isEqualTo(su().queryForObject("SELECT qty_on_hand FROM stock_batches WHERE id = ?", Integer.class, b));
        assertThat(exchange(REG + "/verify", HttpMethod.GET, authed(c.token()), Map.class).getBody()).containsEntry("intact", true);
    }

    // ---- hash chain -----------------------------------------------------------------------------------------------------------------

    @Test
    void anEditBehindTheApplicationShowsInTheHashChain() throws Exception {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-H", 10);
        SeededStaff w = witness(c, "Chain Witness");
        adjust(c, b, -1, w.id());
        adjust(c, b, -1, w.id());
        adjust(c, b, -1, w.id());
        Map verify = exchange(REG + "/verify", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(verify).containsEntry("intact", true).containsEntry("rows", 3);

        long second = ((Number) rows(b).get(1).get("seq")).longValue();
        try (java.sql.Connection k = superuserConnection(); java.sql.Statement st = k.createStatement()) { // what an insider with database access would do
            st.execute("ALTER TABLE controlled_register_entries DISABLE TRIGGER trg_controlled_register_entries_no_update");
            st.execute("UPDATE controlled_register_entries SET running_balance = 99 WHERE tenant_id = '" + c.t() + "' AND seq = " + second);
            st.execute("ALTER TABLE controlled_register_entries ENABLE TRIGGER trg_controlled_register_entries_no_update");
        }
        Map broken = exchange(REG + "/verify", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(broken).containsEntry("intact", false);
        assertThat(((Number) broken.get("brokenAtSeq")).longValue()).isEqualTo(second);
    }

    // ---- AC2: reconciliation flags, raises the event, never adjusts, and the flag stays until resolved ------------------------------

    @Test
    void theNightlyReconciliationFlagsADifferenceOnceRaisesTheEventAndNeverAdjusts() {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-R", 10);
        SeededStaff w = witness(c, "Recon Witness");
        adjust(c, b, -4, w.id());
        job.runOnce();
        assertThat(balances(c, "IN_NDPS")).singleElement().satisfies(r -> assertThat(r).containsEntry("registerBalance", 6).containsEntry("onHand", 6)
                .containsEntry("matches", true).containsEntry("batchNo", "N-R").containsEntry("flagId", null));
        assertThat(mismatchEvents(c)).isZero();

        su().update("UPDATE stock_batches SET qty_on_hand = 8 WHERE id = ?", b); // two units appear in stock that the register never saw
        job.runOnce();
        job.runOnce();
        assertThat(mismatchEvents(c)).as("one event per flag, not per night").isEqualTo(1);
        assertThat(su().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.register.balance_mismatch.v1'", String.class, c.t()))
                .contains(item.toString()).contains("IN_NDPS").doesNotContain("Controlled ampoule");
        Map flagged = balances(c, "IN_NDPS").get(0);
        assertThat(flagged).containsEntry("registerBalance", 6).containsEntry("onHand", 8).containsEntry("matches", false);
        assertThat(flagged.get("flagId")).isNotNull();
        assertThat(rows(b)).as("the register was not adjusted").hasSize(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_balance_mismatch'", Integer.class, c.t())).isEqualTo(1);

        String flagUrl = REG + "/flags/" + flagged.get("flagId") + "/resolve";
        ResponseEntity<Map> still = exchange(flagUrl, HttpMethod.POST, authedJsonBody(c.token(), Map.of("note", "looked into it")), Map.class);
        assertThat(still.getStatusCode()).as("not closed while the figures differ").isEqualTo(HttpStatus.CONFLICT);
        su().update("UPDATE stock_batches SET qty_on_hand = 6 WHERE id = ?", b); // the cause was found and the stock put right
        assertThat(exchange(flagUrl, HttpMethod.POST, authedJsonBody(c.token(), Map.of("note", "miscount at the cabinet, recounted")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(balances(c, "IN_NDPS").get(0)).containsEntry("flagId", null);
        assertThat(exchange(flagUrl, HttpMethod.POST, authedJsonBody(c.token(), Map.of("note", "again")), Map.class).getStatusCode()).as("a closed flag is gone").isEqualTo(HttpStatus.NOT_FOUND);

        su().update("UPDATE stock_batches SET qty_on_hand = 5 WHERE id = ?", b);
        job.runOnce();
        assertThat(mismatchEvents(c)).as("a new difference raises a new flag").isEqualTo(2);
    }

    @Test
    void anotherClinicCannotSeeOrCloseTheFlag() {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-X", 10);
        adjust(c, b, -1, witness(c, "X Witness").id());
        su().update("UPDATE stock_batches SET qty_on_hand = 3 WHERE id = ?", b);
        job.runOnce();
        UUID flag = UUID.fromString((String) balances(c, "IN_NDPS").get(0).get("flagId"));
        assertThat(balances(other, "IN_NDPS")).isEmpty();
        assertThat(exchange(REG + "/flags/" + flag + "/resolve", HttpMethod.POST, authedJsonBody(other.token(), Map.of("note", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private int mismatchEvents(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.register.balance_mismatch.v1'", Integer.class, c.t());
    }

    // ---- witness through the other paths: write-off with loss report, supplier return, correction -----------------------------------

    @Test
    void aLostControlledDrugNeedsALossReportReferenceAndAReturnToTheSupplierNeedsAWitness() {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-L", 6);
        UUID r = batch(c, item, "N-S", 4);
        for (UUID q : List.of(b, r)) {
            assertThat(exchange("/v1/pharmacy/batches/" + q + "/quarantine", HttpMethod.POST, authedJsonBody(c.token(), Map.of("reason", "damaged")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        SeededStaff w = witness(c, "Loss Witness");
        Map<String, Object> body = new HashMap<>(Map.of("method", "lost", "lines", List.of(Map.of("batchId", b.toString(), "qty", 6)), "witnessStaffId", w.id().toString(), "witnessPin", STAFF_PIN));
        ResponseEntity<Map> none = exchange("/v1/pharmacy/write-offs", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(none.getBody().get("type"))).endsWith("loss-report-required");
        body.put("lossReportRef", "NCB-2026-114");
        ResponseEntity<Map> ok = exchange("/v1/pharmacy/write-offs", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> row = rows(b).get(0);
        assertThat(row).containsEntry("entry_kind", "write_off").containsEntry("running_balance", 0).containsEntry("witness_staff_id", w.id());
        assertThat(su().queryForObject("SELECT movement_reason FROM controlled_register_entries WHERE batch_id = ?", String.class, b)).contains("NCB-2026-114");
        assertThat(su().queryForObject("SELECT after->>'lossReportRef' FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.stock_written_off'", String.class, c.t())).isEqualTo("NCB-2026-114");

        Map<String, Object> ret = new HashMap<>(Map.of("supplierName", "Narcotics Supplier", "lines", List.of(Map.of("batchId", r.toString(), "qty", 4))));
        ResponseEntity<Map> noWitness = exchange("/v1/pharmacy/supplier-returns", HttpMethod.POST, authedJsonBody(c.token(), ret), Map.class);
        assertThat(noWitness.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(noWitness.getBody().get("type"))).endsWith("witness-required");
        assertThat(rows(r)).isEmpty();
        ret.put("witnessStaffId", w.id().toString());
        ret.put("witnessPin", STAFF_PIN);
        assertThat(exchange("/v1/pharmacy/supplier-returns", HttpMethod.POST, authedJsonBody(c.token(), ret), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rows(r)).singleElement().satisfies(x -> assertThat(x).containsEntry("entry_kind", "return_out").containsEntry("running_balance", 0).containsEntry("witness_staff_id", w.id()));
    }

    @Test
    void aCorrectionOfAWitnessRegisterNeedsAWitnessAndCannotChangeTheQuantity() {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-K", 10);
        SeededStaff w = witness(c, "Correction Witness");
        adjust(c, b, -2, w.id());
        UUID entry = (UUID) su().queryForObject("SELECT id FROM controlled_register_entries WHERE batch_id = ?", UUID.class, b);
        java.util.function.Function<Map<String, Object>, ResponseEntity<Map>> post = extra -> {
            Map<String, Object> body = new HashMap<>(Map.of("correctsEntryId", entry.toString(), "field", "rx_ref", "newValue", "RX-77", "reason", "typo"));
            body.putAll(extra);
            return exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
        };
        assertThat(post.apply(Map.of()).getStatusCode()).as("no witness").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(post.apply(Map.of("witnessStaffId", w.id().toString(), "witnessPin", STAFF_PIN, "field", "qty", "newValue", "3")).getStatusCode()).as("quantity is not corrected by editing").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<Map> ok = post.apply(Map.of("witnessStaffId", w.id().toString(), "witnessPin", STAFF_PIN));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(ok.getBody()).containsEntry("runningBalance", 8).containsEntry("witnessStaffId", w.id().toString());
        assertThat(balances(c, "IN_NDPS").get(0)).containsEntry("registerBalance", 8);
    }

    // ---- AC3: export templates per market -----------------------------------------------------------------------------------------

    @Test
    void theExportCarriesTheBalanceAndTheWitnessInEachMarketsTemplate() {
        Clinic c = clinic();
        UUID item = ndpsItem(c);
        UUID b = batch(c, item, "N-E", 10);
        adjust(c, b, -2, witness(c, "Export Witness").id());
        ResponseEntity<byte[]> csv = exchange(REG + "/export?format=csv&from=" + LocalDate.now().minusDays(1) + "&to=" + LocalDate.now().plusDays(1), HttpMethod.GET, authed(c.token()), byte[].class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(csv.getBody(), StandardCharsets.UTF_8);
        assertThat(text).startsWith(String.join(",", ControlledRegisterService.TEMPLATE_COLUMNS))
                .contains("\"Export Witness\"").contains("\"Entrant Pharmacist\"").contains("\"8\"").contains("\"-2\"");
        for (String type : ControlledRegisterService.WITNESS_TYPES) {
            ResponseEntity<byte[]> r = exchange("/v1/pharmacy/registers/" + type + "/export?format=csv", HttpMethod.GET, authed(c.token()), byte[].class);
            assertThat(r.getStatusCode()).as(type).isEqualTo(HttpStatus.OK);
            assertThat(new String(r.getBody(), StandardCharsets.UTF_8)).as(type).startsWith(String.join(",", ControlledRegisterService.TEMPLATE_COLUMNS));
            assertThat(ControlledRegisterService.TEMPLATE_TITLES).as(type).containsKey(type);
        }
        assertThat(new String(exchange("/v1/pharmacy/registers/IN_H1/export?format=csv", HttpMethod.GET, authed(c.token()), byte[].class).getBody(), StandardCharsets.UTF_8))
                .as("Schedule H1 keeps its own statutory columns").startsWith(String.join(",", ControlledRegisterService.COLUMNS));
        assertThat(exchange("/v1/pharmacy/registers/IN_NDPS/export?format=pdf", HttpMethod.GET, authed(c.token()), byte[].class).getHeaders().getContentType().toString()).isEqualTo("application/pdf");
    }

    // ---- AC4: controlled classes are never self-serve refills ----------------------------------------------------------------------

    @Test
    void noWitnessRegisterClassAllowsASelfServeRefill() {
        assertThat(su().queryForList("SELECT schedule_class FROM pharmacy_schedule_rules WHERE register_type IN ('IN_NDPS','SA_CONTROLLED','AE_CD','QA_CD') AND refill_self_serve_allowed", String.class)).isEmpty();
        assertThat(su().queryForObject("SELECT count(*) FROM pharmacy_schedule_rules WHERE register_type IN ('IN_NDPS','SA_CONTROLLED','AE_CD','QA_CD')", Integer.class)).isEqualTo(4);
    }
}
