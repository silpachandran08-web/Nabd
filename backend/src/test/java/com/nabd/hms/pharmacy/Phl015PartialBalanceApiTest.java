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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-015: a short or refillable prescription keeps its balance open for a later visit (AC1-AC5). */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl015PartialBalanceApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);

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
        return "+9195" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p15" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-015 test")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(tenant, staff, token);
    }

    private UUID item(Clinic c, String name) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 10.00, "taxRatePercent", 12, "scheduleClass", "OTC",
                "inHouse", true, "hsnCode", "3004"));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as("item %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private void receive(Clinic c, UUID item, int qty) {
        inTenantTx(c.t(), () -> stock.receiveBatch(item, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(300),
                new BigDecimal("12.00"), new BigDecimal("7.50"), qty, null, null, null), c.staff().id(), "GRN").batchId());
    }

    /** A signed Rx for one drug: qty tablets, "1 tab BD x days"; refills are set on the draft line (the class rules that allow them are CLN-024's). Returns the line id. */
    private String sign(Clinic c, String drug, int qty, int days, int refills) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Balance Patient", "phone", phone(),
                "dob", LocalDate.of(1960, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(Map.of(
                "drugName", drug, "dosage", "1 tab", "frequency", "BD", "duration", days + " days", "quantity", qty, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        String line = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // a signed line is immutable and sign() only takes refills the drug class allows (CLN-024), so set them past the guard on this one connection
        su().execute((java.sql.Connection con) -> {
            try (java.sql.Statement st = con.createStatement()) {
                st.execute("SET session_replication_role = replica");
                st.executeUpdate("UPDATE prescription_items SET refills_allowed = " + refills + " WHERE id = '" + line + "'::uuid");
                st.execute("SET session_replication_role = DEFAULT");
            }
            return null;
        });
        for (int i = 0; i < 5; i++) dispatcher.poll(); // clinical.rx.signed.v1 -> the worklist entry, which reads the refills just set
        return line;
    }

    private String entryId(Clinic c) {
        return su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1", String.class, c.t());
    }

    private ResponseEntity<Map> claim(Clinic c, String entry) {
        return exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class);
    }

    private ResponseEntity<Map> dispense(Clinic c, String entry, String rxItem, UUID item, int qty) {
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", rxItem, "itemId", item.toString(), "qty", qty)))), Map.class);
    }

    private Map<String, Object> worklistEntry(Clinic c, String entry) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/worklist?status=new,in_progress,partially_dispensed,dispensed,expired", HttpMethod.GET, authed(c.token()), Map.class);
        return ((List<Map<String, Object>>) r.getBody().get("items")).stream().filter(e -> entry.equals(e.get("id"))).findFirst().orElseThrow();
    }

    private static String type(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("type"));
    }

    // ---------------- AC1 + AC2 ----------------

    @Test
    void ac1_tenOfThirtyLeavesTwentyAndAc2_aLaterVisitOffersOnlyTheTwenty() {
        Clinic c = clinic();
        UUID a = item(c, "Bal alpha");
        receive(c, a, 10);
        String rx = sign(c, "Bal alpha", 30, 15, 0);
        String entry = entryId(c);
        assertThat(claim(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> e = worklistEntry(c, entry);
        assertThat(e).containsEntry("status", "partially_dispensed");
        Map<String, Object> l = ((List<Map<String, Object>>) e.get("lines")).get(0);
        assertThat(new BigDecimal(String.valueOf(l.get("qtyRemaining")))).isEqualByComparingTo("20");

        // three days later the stock is back; the same prescription is picked up again
        su().update("UPDATE pharmacy_worklist_entries SET last_fill_at = now() - interval '3 days' WHERE id = ?::uuid", entry);
        receive(c, a, 50);
        assertThat(claim(c, entry).getStatusCode()).as("a partly dispensed entry can be taken up again").isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> p = exchange("/v1/pharmacy/dispenses/proposal?worklistEntryId=" + entry, HttpMethod.GET, authed(c.token()), Map.class);
        Map<String, Object> pl = ((List<Map<String, Object>>) p.getBody().get("lines")).get(0);
        assertThat(new BigDecimal(String.valueOf(pl.get("remainingQty")))).isEqualByComparingTo("20");
        assertThat(pl).containsEntry("proposedQty", 20);
        assertThat(dispense(c, entry, rx, a, 21).getStatusCode()).as("more than the balance").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(dispense(c, entry, rx, a, 20).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(worklistEntry(c, entry)).containsEntry("status", "dispensed");
    }

    // ---------------- AC3 ----------------

    @Test
    void ac3_twoRefillsOfThirtyAllowNinetyInTotalAndEachFillWaitsTheRefillInterval() {
        Clinic c = clinic();
        UUID a = item(c, "Ref alpha");
        receive(c, a, 200);
        String rx = sign(c, "Ref alpha", 30, 30, 2);
        String entry = entryId(c);
        assertThat(su().queryForMap("SELECT refill_count_allowed, refill_interval_days FROM pharmacy_worklist_entries WHERE id = ?::uuid", entry))
                .containsEntry("refill_count_allowed", 2).containsEntry("refill_interval_days", 30);
        assertThat(claim(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(dispense(c, entry, rx, a, 30).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(worklistEntry(c, entry)).containsEntry("status", "partially_dispensed"); // 60 more may follow
        claim(c, entry);
        ResponseEntity<Map> early = dispense(c, entry, rx, a, 30);
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(type(early)).endsWith("refill-too-soon");

        su().update("UPDATE pharmacy_worklist_entries SET last_fill_at = now() - interval '31 days' WHERE id = ?::uuid", entry);
        assertThat(dispense(c, entry, rx, a, 30).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        claim(c, entry);
        assertThat(type(dispense(c, entry, rx, a, 30))).endsWith("refill-too-soon");

        su().update("UPDATE pharmacy_worklist_entries SET last_fill_at = now() - interval '31 days' WHERE id = ?::uuid", entry);
        assertThat(dispense(c, entry, rx, a, 30).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(worklistEntry(c, entry)).containsEntry("status", "dispensed");
        assertThat(su().queryForObject("SELECT fills_done FROM pharmacy_worklist_entries WHERE id = ?::uuid", Integer.class, entry)).isEqualTo(3);

        su().update("UPDATE pharmacy_worklist_entries SET last_fill_at = now() - interval '90 days' WHERE id = ?::uuid", entry);
        ResponseEntity<Map> fourth = dispense(c, entry, rx, a, 30);
        assertThat(fourth.getStatusCode()).as("90 in total, never more").isNotEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT sum(qty) FROM dispense_lines dl JOIN dispenses d ON d.id = dl.dispense_id WHERE d.tenant_id = ?", Integer.class, c.t()))
                .isEqualTo(90);
    }

    // ---------------- AC4 ----------------

    @Test
    void ac4_aGrnShowsBalancesWaitingAndTheReadyForPickupMessageHonoursOptOutAndIsSentOncePerFill() {
        Clinic c = clinic();
        UUID a = item(c, "Grn alpha");
        receive(c, a, 20);
        inTenantTx(c.t(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'rx_balance_ready', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, the rest of your order is ready for pickup.', 1, 'approved')
                """, c.t(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String[] entries = new String[2];
        for (int i = 0; i < 2; i++) { // two patients each take 10 of 30 and wait for the rest
            String rx = sign(c, "Grn alpha", 30, 15, 0);
            entries[i] = entryId(c);
            assertThat(claim(c, entries[i]).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(dispense(c, entries[i], rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        String[] patients = new String[2];
        for (int i = 0; i < 2; i++) {
            patients[i] = su().queryForObject("SELECT patient_id::text FROM pharmacy_worklist_entries WHERE id = ?::uuid", String.class, entries[i]);
            String p = patients[i];
            int n = i;
            inTenantTx(c.t(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?, ?::uuid, 'messaging', "
                    + (n == 0 ? "NULL" : "now()") + ")", c.t(), p)); // the second patient opted out
        }

        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "hybrid", "reason", "PHL-015 GRN")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK); // a goods receipt is a hybrid-mode screen
        ResponseEntity<Map> grn = exchange("/v1/pharmacy/receipts", HttpMethod.POST, authedJsonBody(c.token(), Map.of("supplierName", "Acme", "billNumber", "B-" + SEQ.incrementAndGet(),
                "billDate", LocalDate.now().toString(), "lines", List.of(Map.of("itemId", a.toString(), "batchNo", "G1", "expiryDate", LocalDate.now().plusMonths(18).toString(),
                        "mrp", 12, "rate", 7, "qty", 100)))), Map.class);
        assertThat(grn.getStatusCode()).as("%s", grn.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(grn.getBody()).containsEntry("balancesWaiting", 2);

        ResponseEntity<Map> list = exchange("/v1/pharmacy/open-balances?itemId=" + a, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) list.getBody().get("items")).hasSize(2);
        assertThat(exchange("/v1/pharmacy/open-balances", HttpMethod.GET, authed(clinic().token()), Map.class).getBody().get("items")).as("another clinic sees none").isEqualTo(List.of());

        Map<String, Object> body = Map.of("worklistEntryIds", List.of(entries[0], entries[1]));
        ResponseEntity<Map> sent = exchange("/v1/pharmacy/open-balances/notify", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(sent.getBody()).containsEntry("accepted", 1).containsEntry("skipped", 1); // the opted-out patient is not messaged
        ResponseEntity<Map> again = exchange("/v1/pharmacy/open-balances/notify", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(again.getBody()).containsEntry("accepted", 0).containsEntry("skipped", 2);

        List<String> requested = inTenantTx(c.t(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'comms.notification.requested.v1' "
                + "AND envelope::text LIKE '%rx_balance_ready%'", String.class, c.t()));
        assertThat(requested).hasSize(1);
        assertThat(requested.get(0)).doesNotContain("Grn alpha").doesNotContain("Balance Patient");
        List<String> ready = inTenantTx(c.t(), () -> jdbc.queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'pharmacy.rx.ready_for_pickup.v1'",
                String.class, c.t()));
        assertThat(ready).hasSize(1);
        assertThat(ready.get(0)).contains(entries[0]).doesNotContain("Grn alpha").doesNotContain("Balance Patient");
    }

    // ---------------- AC5 ----------------

    @Test
    void ac5_whenValidityEndsWithABalanceTheEntryExpiresAndNothingMoreIsDispensed() {
        Clinic c = clinic();
        UUID a = item(c, "Exp alpha");
        receive(c, a, 100);
        String rx = sign(c, "Exp alpha", 30, 15, 0);
        String entry = entryId(c);
        assertThat(claim(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        su().update("UPDATE pharmacy_worklist_entries SET valid_until = now() - interval '1 second' WHERE id = ?::uuid", entry);
        assertThat(worklistEntry(c, entry)).containsEntry("status", "expired");
        ResponseEntity<Map> after = dispense(c, entry, rx, a, 10);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(type(after)).endsWith("rx-expired");
        assertThat(claim(c, entry).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((List<?>) exchange("/v1/pharmacy/open-balances", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items"))).isEmpty();
    }
}
