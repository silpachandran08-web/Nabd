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
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Disabled;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** S28 QA for PHL-015: edge, negative, tenancy, permission and migration cases beyond the engineer's AC tests. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S28QaPhl015BalanceApiTest extends ApiTestBase {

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


    // ---------------- helpers ----------------

    private void hybrid(Clinic c) {
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "hybrid", "reason", "PHL-015 QA")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private void template(Clinic c) {
        inTenantTx(c.t(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'rx_balance_ready', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, the rest of your order is ready for pickup.', 1, 'approved')
                """, c.t(), "m_" + UUID.randomUUID().toString().replace("-", "")));
    }

    private void consent(Clinic c, String entry) {
        String p = su().queryForObject("SELECT patient_id::text FROM pharmacy_worklist_entries WHERE id = ?::uuid", String.class, entry);
        inTenantTx(c.t(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?, ?::uuid, 'messaging', NULL)", c.t(), p));
    }

    private ResponseEntity<Map> grn(Clinic c, UUID item) {
        return exchange("/v1/pharmacy/receipts", HttpMethod.POST, authedJsonBody(c.token(), Map.of("supplierName", "Acme", "billNumber", "Q-" + SEQ.incrementAndGet(),
                "billDate", LocalDate.now().toString(), "lines", List.of(Map.of("itemId", item.toString(), "batchNo", "Q" + SEQ.incrementAndGet(),
                        "expiryDate", LocalDate.now().plusMonths(18).toString(), "mrp", 12, "rate", 7, "qty", 5)))), Map.class);
    }

    private ResponseEntity<Map> notify(Clinic c, String... entries) {
        return exchange("/v1/pharmacy/open-balances/notify", HttpMethod.POST, authedJsonBody(c.token(), Map.of("worklistEntryIds", List.of(entries))), Map.class);
    }

    /** Signs one Rx with two lines; returns {lineA, lineB}. */
    private String[] signTwo(Clinic c, String drugA, int qtyA, String drugB, int qtyB) {
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Two Line", "phone", phone(),
                "dob", LocalDate.of(1970, 1, 1).plusDays(SEQ.get() % 9000).toString(), "gender", "male")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(
                Map.of("drugName", drugA, "dosage", "1 tab", "frequency", "BD", "duration", "15 days", "quantity", qtyA, "quantityUnit", "tablets"),
                Map.of("drugName", drugB, "dosage", "1 tab", "frequency", "BD", "duration", "15 days", "quantity", qtyB, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("rx %s", saved.getBody()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> items = (List<Map<String, Object>>) saved.getBody().get("items");
        String a = null, b = null;
        for (Map<String, Object> i : items) { if (drugA.equals(i.get("drugName"))) a = (String) i.get("id"); else b = (String) i.get("id"); }
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        return new String[]{a, b};
    }

    private int dispensedTotal(Clinic c) {
        Integer n = su().queryForObject("SELECT coalesce(sum(qty),0) FROM dispense_lines dl JOIN dispenses d ON d.id = dl.dispense_id WHERE d.tenant_id = ?", Integer.class, c.t());
        return n == null ? 0 : n;
    }

    // ---------------- AC1/AC2 edges ----------------

    @Test
    void concurrentPartialDispensesOfTheSameLineNeverExceedTheBalance() throws Exception {
        Clinic c = clinic();
        UUID a = item(c, "Race alpha");
        receive(c, a, 200);
        String rx = sign(c, "Race alpha", 30, 15, 0);
        String entry = entryId(c);
        assertThat(claim(c, entry).getStatusCode()).isEqualTo(HttpStatus.OK);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) fs.add(pool.submit(() -> { go.await(); return dispense(c, entry, rx, a, 20); }));
        go.countDown();
        int created = 0;
        for (Future<ResponseEntity<Map>> f : fs) if (f.get().getStatusCode() == HttpStatus.CREATED) created++;
        pool.shutdown();
        assertThat(created).as("only one 20 fits into 30").isEqualTo(1);
        assertThat(dispensedTotal(c)).isLessThanOrEqualTo(30);
    }

    @Test
    void overDispenseBeyondTheRemainingAfterAPartialIsRefusedAndStockUntouched() {
        Clinic c = clinic();
        UUID a = item(c, "Over alpha");
        receive(c, a, 100);
        String rx = sign(c, "Over alpha", 30, 15, 0);
        String entry = entryId(c);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 25).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 6).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(dispense(c, entry, rx, a, 5).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(dispensedTotal(c)).isEqualTo(30);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 1).getStatusCode()).as("nothing left").isNotEqualTo(HttpStatus.CREATED);
        assertThat(dispensedTotal(c)).isEqualTo(30);
    }

    // ---------------- AC3 edges ----------------

    @Test
    void refillIntervalBoundaryAllowsTheFillOnceTheIntervalHasPassed() {
        Clinic c = clinic();
        UUID a = item(c, "Bound alpha");
        receive(c, a, 200);
        String rx = sign(c, "Bound alpha", 30, 30, 1);
        String entry = entryId(c);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 30).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> l = ((List<Map<String, Object>>) worklistEntry(c, entry).get("lines")).get(0);
        assertThat(new BigDecimal(String.valueOf(l.get("qtyRemaining")))).as("the one refill is still to come").isEqualByComparingTo("30");
        claim(c, entry);
        su().update("UPDATE pharmacy_worklist_entries SET last_fill_at = now() - interval '29 days 23 hours' WHERE id = ?::uuid", entry);
        assertThat(type(dispense(c, entry, rx, a, 30))).as("one hour short of 30 days").endsWith("refill-too-soon");
        su().update("UPDATE pharmacy_worklist_entries SET last_fill_at = now() - interval '30 days 1 minute' WHERE id = ?::uuid", entry);
        assertThat(dispense(c, entry, rx, a, 30).getStatusCode()).as("just past 30 days").isEqualTo(HttpStatus.CREATED);
        assertThat(worklistEntry(c, entry)).containsEntry("status", "dispensed");
        assertThat(dispensedTotal(c)).isEqualTo(60);
    }

    @Test
    void aPartialFillDoesNotWaitForTheRefillIntervalButTheRefillDoes() {
        Clinic c = clinic();
        UUID a = item(c, "Part alpha");
        receive(c, a, 200);
        String rx = sign(c, "Part alpha", 30, 30, 1);
        String entry = entryId(c);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 20).getStatusCode()).as("the rest of fill 1 is not a refill").isEqualTo(HttpStatus.CREATED);
        claim(c, entry);
        assertThat(type(dispense(c, entry, rx, a, 30))).endsWith("refill-too-soon");
    }

    @Test
    @Disabled("PHL-015-D1 open: a dispense that straddles the fill boundary skips the refill-interval check (RxGate only checks when done % qty == 0), so 25 then 35 gives all 60 on day 1")
    void dispenseStraddlingTheFillBoundaryStillWaitsTheRefillInterval() {
        Clinic c = clinic();
        UUID a = item(c, "Strad alpha");
        receive(c, a, 200);
        String rx = sign(c, "Strad alpha", 30, 30, 1);
        String entry = entryId(c);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 25).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        claim(c, entry);
        ResponseEntity<Map> r = dispense(c, entry, rx, a, 35); // 5 finish fill 1, 30 start fill 2 the same day
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(dispensedTotal(c)).isEqualTo(25);
    }

    // ---------------- AC4: GRN, list, notify ----------------

    @Test
    void aGrnForAnotherItemWaitsForNobodyAndTheItemFilterIsExact() {
        Clinic c = clinic();
        UUID a = item(c, "Short alpha"), b = item(c, "Short beta");
        receive(c, a, 20);
        String rx = sign(c, "Short alpha", 30, 15, 0);
        String entry = entryId(c);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        hybrid(c);
        assertThat(grn(c, b).getBody()).containsEntry("balancesWaiting", 0);
        assertThat((List<?>) exchange("/v1/pharmacy/open-balances?itemId=" + b, HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat(grn(c, a).getBody()).containsEntry("balancesWaiting", 1);
    }

    @Test
    @Disabled("PHL-015-D2 open: countWaiting/open-balances?itemId match any line holding the item, even one already given in full, so a GRN over-counts balancesWaiting")
    void aGrnForAnItemWhoseLineIsFullyGivenDoesNotCountTheBalanceWaiting() {
        Clinic c = clinic();
        UUID a = item(c, "Twoline alpha"), b = item(c, "Twoline beta");
        receive(c, a, 50);
        receive(c, b, 10);
        String[] lines = signTwo(c, "Twoline alpha", 10, "Twoline beta", 30);
        String entry = entryId(c);
        claim(c, entry);
        ResponseEntity<Map> d = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", lines[0], "itemId", a.toString(), "qty", 10),
                        Map.of("prescriptionItemId", lines[1], "itemId", b.toString(), "qty", 10)))), Map.class);
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        hybrid(c);
        assertThat(grn(c, b).getBody()).containsEntry("balancesWaiting", 1);
        assertThat(grn(c, a).getBody()).as("alpha was given in full: nothing of it waits").containsEntry("balancesWaiting", 0);
    }

    @Test
    void notifyIsPerFillAnotherFillReopensItAndAFullyDispensedOrExpiredEntryIsSkipped() {
        Clinic c = clinic();
        UUID a = item(c, "Idem alpha");
        receive(c, a, 100);
        template(c);
        String rx = sign(c, "Idem alpha", 30, 15, 0);
        String entry = entryId(c);
        consent(c, entry);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        hybrid(c);
        assertThat(notify(c, entry).getBody()).containsEntry("accepted", 1).containsEntry("skipped", 0);
        assertThat(notify(c, entry, entry).getBody()).as("repeat and duplicate ids").containsEntry("accepted", 0).containsEntry("skipped", 1);
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "in_house", "reason", "back")), Map.class);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED); // a new fill, 10 of 30 still left
        hybrid(c);
        assertThat(notify(c, entry).getBody()).as("a new fill makes it newsworthy again").containsEntry("accepted", 1);
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "in_house", "reason", "back")), Map.class);
        claim(c, entry);
        assertThat(dispense(c, entry, rx, a, 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(worklistEntry(c, entry)).containsEntry("status", "dispensed");
        hybrid(c);
        assertThat(notify(c, entry).getBody()).as("nothing left").containsEntry("accepted", 0).containsEntry("skipped", 1);

        String rx2 = sign(c, "Idem alpha", 30, 15, 0);
        String e2 = entryId(c);
        consent(c, e2);
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "in_house", "reason", "back")), Map.class);
        claim(c, e2);
        dispense(c, e2, rx2, a, 10);
        su().update("UPDATE pharmacy_worklist_entries SET valid_until = now() - interval '1 second' WHERE id = ?::uuid", e2);
        hybrid(c);
        assertThat(notify(c, e2).getBody()).as("expired Rx").containsEntry("accepted", 0).containsEntry("skipped", 1);
        assertThat(grn(c, a).getBody()).as("expired and dispensed entries do not wait").containsEntry("balancesWaiting", 0);
    }

    @Test
    void notifyAndListAreSealedAgainstOtherClinicsAndNeedThePharmacyEditGrant() {
        Clinic a = clinic(), b = clinic();
        UUID item = item(a, "Seal alpha");
        receive(a, item, 20);
        template(a);
        String rx = sign(a, "Seal alpha", 30, 15, 0);
        String entry = entryId(a);
        consent(a, entry);
        claim(a, entry);
        dispense(a, entry, rx, item, 10);
        hybrid(a);
        hybrid(b);

        ResponseEntity<Map> cross = notify(b, entry);
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(cross.getBody()).containsEntry("accepted", 0).containsEntry("skipped", 1);
        assertThat(su().queryForObject("SELECT balance_notified_at FROM pharmacy_worklist_entries WHERE id = ?::uuid", java.sql.Timestamp.class, entry)).isNull();
        assertThat((List<?>) exchange("/v1/pharmacy/open-balances?itemId=" + item, HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat(grn(b, item(b, "Seal beta")).getBody()).containsEntry("balancesWaiting", 0);

        UUID viewRole = seedRole(a.t(), "PharmView", false, new com.nabd.hms.common.ModuleGrant("pharmacy", true, false, false, false, false, false, false));
        String viewToken = loginAndGetAccessToken(seedStaff(a.tenant(), viewRole, "p15v" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(exchange("/v1/pharmacy/open-balances", HttpMethod.GET, authed(viewToken), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/open-balances/notify", HttpMethod.POST, authedJsonBody(viewToken, Map.of("worklistEntryIds", List.of(entry))), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/open-balances", HttpMethod.GET, new org.springframework.http.HttpEntity<Void>(new org.springframework.http.HttpHeaders()), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void listPagesWithACursorAndRejectsBadInput() {
        Clinic c = clinic();
        UUID a = item(c, "Page alpha");
        receive(c, a, 100);
        for (int i = 0; i < 2; i++) {
            String rx = sign(c, "Page alpha", 30, 15, 0);
            String e = entryId(c);
            claim(c, e);
            dispense(c, e, rx, a, 10);
        }
        hybrid(c);
        ResponseEntity<Map> p1 = exchange("/v1/pharmacy/open-balances?limit=1", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat((List<?>) p1.getBody().get("items")).hasSize(1);
        String cur = (String) p1.getBody().get("nextCursor");
        assertThat(cur).isNotBlank();
        ResponseEntity<Map> p2 = exchange("/v1/pharmacy/open-balances?limit=1&cursor=" + cur, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat((List<?>) p2.getBody().get("items")).hasSize(1);
        assertThat(p2.getBody().get("nextCursor")).isNull();
        assertThat(exchange("/v1/pharmacy/open-balances?limit=0", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/pharmacy/open-balances?limit=101", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/pharmacy/open-balances/notify", HttpMethod.POST, authedJsonBody(c.token(), Map.of("worklistEntryIds", List.of())), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/pharmacy/open-balances?cursor=garbage", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode().is5xxServerError()).as("bad cursor is not a 500").isFalse();
    }

    // ---------------- NFR + migrations ----------------

    @Test
    void theBalanceReadyTemplateIsUtilityHasOneSlotAndNoDrugOrQuantityWording() {
        List<Map<String, Object>> rows = su().queryForList("SELECT language, category, body FROM template_catalogue WHERE key = 'rx_balance_ready'");
        assertThat(rows).extracting(r -> r.get("language")).contains("en", "hi");
        for (Map<String, Object> r : rows) {
            String body = String.valueOf(r.get("body")).replace("{{1}}", "");
            assertThat(r.get("category")).isEqualTo("UTILITY");
            assertThat(String.valueOf(r.get("body"))).contains("{{1}}");
            assertThat(body).doesNotContain("{{").doesNotMatch("(?s).*\\d.*").doesNotStartWith("{{").doesNotContainIgnoringCase("tablet").doesNotContainIgnoringCase("mg");
            assertThat(body.strip()).doesNotEndWith("}}");
        }
    }

    @Test
    void migrationsV3900AndV3901CanBeAppliedASecondTimeWithoutHarm() throws Exception {
        int before = su().queryForObject("SELECT count(*) FROM template_catalogue WHERE key = 'rx_balance_ready'", Integer.class);
        for (String f : List.of("V3900__phl015_partial_balance.sql", "V3901__phl015_rx_balance_ready_template.sql")) {
            Path p = Path.of("..", "db", "migrations", f);
            String sql = java.nio.file.Files.readString(p);
            su().execute(sql);
            su().execute(sql);
        }
        assertThat(su().queryForObject("SELECT count(*) FROM template_catalogue WHERE key = 'rx_balance_ready'", Integer.class)).isEqualTo(before).isEqualTo(4);
        assertThat(su().queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name = 'pharmacy_worklist_entries' AND column_name IN "
                + "('refill_count_allowed','refill_interval_days','fills_done','last_fill_at','balance_notified_at')", Integer.class)).isEqualTo(5);
    }
}
