package com.nabd.hms.pharmacy;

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-024 (Opus gate M1, m4): an online e-Rx dispense of a witness-register item writes a witnessed 'issue' row, so the register and the stock move together. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl024DispenseWitnessApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 400_000);

    @Autowired StockCommands stock;
    @Autowired OutboxDispatcher dispatcher;
    @Autowired ControlledRegisterReconcileJob job;

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "w24" + SEQ.incrementAndGet() + "@a.com", "+9195" + String.format("%08d", SEQ.incrementAndGet()), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-024 test")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Ctx(tenant, staff, token);
    }

    private SeededStaff witness(Ctx c) {
        UUID role = seedRole(c.tenant().id(), "Witness role " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, true, false, false));
        return seedStaff(c.tenant(), role, "wit" + SEQ.incrementAndGet() + "@a.com", "+9195" + String.format("%08d", SEQ.incrementAndGet()), false);
    }

    private UUID ndpsItem(Ctx c) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Qa Erx NDPS", "isRx", true, "price", 10.00, "taxRatePercent", 12,
                "scheduleClass", "IN_NDPS", "inHouse", true, "hsnCode", "3004")), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private UUID receive(Ctx c, UUID item, int qty) {
        return inTenantTx(c.tenant().id(), () -> stock.receiveBatch(item, new BatchReceipt("QN" + SEQ.incrementAndGet(), LocalDate.now().plusDays(300), new BigDecimal("12.00"),
                new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    private ResponseEntity<Map> dispense(Ctx c, UUID item, int qty, Map<String, Object> extra) {
        Map<String, Object> p = new HashMap<>(Map.of("name", "Sunita Rao " + SEQ.incrementAndGet(), "phone", "+9197" + String.format("%08d", SEQ.incrementAndGet()), "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female"));
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), p), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", "Qa Erx NDPS", "dosage", "1 amp", "frequency", "BD", "duration", "5 days", "quantity", qty, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        String rxItem = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.tenant().id());
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> line = Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", qty, "scheduleAckReason", "Checked the prescription");
        Map<String, Object> body = new HashMap<>(Map.of("worklistEntryId", entry, "lines", List.of(line)));
        body.putAll(extra);
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
    }

    @Test
    void aWitnessedNdpsDispenseWritesTheIssueRowAndTheNightlyReconcileRaisesNothing() {
        Ctx c = ctx();
        UUID item = ndpsItem(c);
        UUID batch = receive(c, item, 10);
        SeededStaff w = witness(c);

        ResponseEntity<Map> d = dispense(c, item, 1, Map.of("witnessStaffId", w.id().toString(), "witnessPin", STAFF_PIN));
        assertThat(d.getStatusCode()).as("dispense %s", d.getBody()).isEqualTo(HttpStatus.CREATED);

        List<Map<String, Object>> rows = su().queryForList("SELECT entry_kind, qty_delta, running_balance, witness_staff_id, recorded_by FROM controlled_register_entries WHERE batch_id = ? ORDER BY seq", batch);
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.get("entry_kind")).isEqualTo("issue");
            assertThat(r.get("qty_delta")).isEqualTo(-1);
            assertThat(r.get("running_balance")).isEqualTo(9); // opens at the stock's 10, then -1
            assertThat(r.get("witness_staff_id")).isEqualTo(w.id());
            assertThat(r.get("recorded_by")).isEqualTo(c.staff().id()).isNotEqualTo(w.id());
        });
        job.runOnce();
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.register.balance_mismatch.v1'", Integer.class, c.tenant().id())).isZero();
        ResponseEntity<List> balances = exchange("/v1/pharmacy/registers/IN_NDPS/balances", HttpMethod.GET, authed(c.token()), List.class);
        assertThat((Map) balances.getBody().get(0)).containsEntry("registerBalance", 9).containsEntry("onHand", 9).containsEntry("matches", true);
    }

    @Test
    void aNdpsDispenseWithoutAValidWitnessIsRefusedAndChangesNothing() {
        Ctx c = ctx();
        UUID item = ndpsItem(c);
        UUID batch = receive(c, item, 10);

        ResponseEntity<Map> none = dispense(c, item, 1, Map.of());
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(none.getBody().toString()).contains("witness-required");
        ResponseEntity<Map> self = dispense(c, item, 1, Map.of("witnessStaffId", c.staff().id().toString(), "witnessPin", STAFF_PIN));
        assertThat(self.getStatusCode()).as("the entrant cannot witness").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(su().queryForObject("SELECT count(*) FROM controlled_register_entries WHERE batch_id = ?", Integer.class, batch)).isZero();
        assertThat(su().queryForObject("SELECT qty_on_hand FROM stock_batches WHERE id = ?", Integer.class, batch)).as("the stock was rolled back").isEqualTo(10);
    }

    @Test
    void aMovementThatWouldTakeTheRegisterBalanceBelowZeroIsRefusedWith422() {
        Ctx c = ctx();
        UUID item = ndpsItem(c);
        UUID batch = receive(c, item, 3);
        SeededStaff w = witness(c);
        Map<String, Object> sign = Map.of("witnessStaffId", w.id().toString(), "witnessPin", STAFF_PIN);
        assertThat(dispense(c, item, 1, sign).getStatusCode()).isEqualTo(HttpStatus.CREATED); // register 2, stock 2
        su().update("UPDATE stock_batches SET qty_on_hand = 10 WHERE id = ?", batch);
        su().update("UPDATE charge_catalogue SET stock_qty = 10 WHERE id = ?", item); // stock the register never saw; a dispense of 3 would take the register to 2 - 3

        ResponseEntity<Map> d = dispense(c, item, 3, sign);
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(d.getBody().toString()).contains("register-balance-negative");
        assertThat(su().queryForObject("SELECT count(*) FROM controlled_register_entries WHERE batch_id = ?", Integer.class, batch)).as("only the first dispense wrote a row").isEqualTo(1);
    }
}
