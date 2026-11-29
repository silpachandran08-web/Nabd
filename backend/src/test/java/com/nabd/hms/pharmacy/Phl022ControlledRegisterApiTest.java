package com.nabd.hms.pharmacy;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.Hazard;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PHL-022 (hazard H-04): the Schedule H1 register is written with the dispense, cannot be edited or deleted, is corrected only by a
 * new referencing row, is readable by inspectors as PDF and CSV, and never blocks a sale. Test tenants run in UTC. Names are fixtures.
 */
@Hazard("H-04")
class Phl022ControlledRegisterApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 400_000));
    private static final String REG = "/v1/pharmacy/registers/IN_H1";

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token) {
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), "p22" + SEQ.incrementAndGet() + "@a.com",
                "+9196" + String.format("%08d", SEQ.incrementAndGet()), false);
        String token = loginAndGetAccessToken(staff);
        exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "Test setup")), Map.class);
        return new Ctx(tenant, staff, token);
    }

    /** [id, code] of a stocked IN_H1 item. */
    private String[] h1Item(Ctx c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", true, "hsnCode", "3004",
                "price", 10.00, "taxRatePercent", 0, "stockQty", 50, "scheduleClass", "IN_H1")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("item %s", r.getBody()).isTrue();
        return new String[]{(String) r.getBody().get("id"), (String) r.getBody().get("code")};
    }

    /** Sells one unit of the H1 item at the counter against a fresh paper Rx; returns the invoice id. */
    private String sellH1(Ctx c, String[] item) {
        ResponseEntity<Map> rx = exchange("/v1/pharmacy/paper-prescriptions", HttpMethod.POST, authedJsonBody(c.token(), Map.of("prescriberName", "Dr Test Prescriber",
                "prescriberRegNo", "REG-" + SEQ.incrementAndGet(), "rxDate", today().toString(), "patientName", "Meera Nair", "lines", List.of(Map.of("itemId", item[0], "qty", 40)),
                "duplicateCopyRetained", false)), Map.class);
        assertThat(rx.getStatusCode()).as("paper rx %s", rx.getBody()).isEqualTo(HttpStatus.CREATED);
        String line = (String) ((Map<?, ?>) ((List<?>) rx.getBody().get("lines")).get(0)).get("paperRxLineId");
        Map<String, Object> l = new HashMap<>(Map.of("chargeCode", item[1], "quantity", 1, "paperRxLineId", line, "scheduleAckReason", "Checked the prescription"));
        ResponseEntity<Map> sale = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineItems", List.of(l))), Map.class);
        assertThat(sale.getStatusCode()).as("sale %s", sale.getBody()).isEqualTo(HttpStatus.OK);
        return (String) sale.getBody().get("id");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> entries(String token) {
        ResponseEntity<Map> r = exchange(REG + "?from=" + today().minusDays(1) + "&to=" + today(), HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("entries");
    }

    private static int count(String sql, Object... args) {
        return su().queryForObject(sql, Integer.class, args);
    }

    // ---- AC1 + AC6: one entry per H1 sale, written with it, even with no pharmacist on duty ----------------------------------

    @Test
    void ac1_ac6_h1SaleWritesExactlyOneEntryWithTheRxDetailsAndNoPharmacistDoesNotBlockIt() {
        Ctx c = ctx();
        String[] item = h1Item(c, "Register H1 Item");
        assertThat(exchange("/v1/pharmacy/counter-rules", HttpMethod.GET, authed(c.token()), Map.class).getBody()).containsEntry("pharmacistOnDuty", false);

        sellH1(c, item); // no pharmacist in charge: the sale still completes ...

        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.no_pharmacist_on_duty'", c.tenant().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.tenant().id())).as("... and the entry is written").isEqualTo(1);
        Map<String, Object> e = entries(c.token()).get(0);
        String patient = "Meera Nair";
        assertThat(e).containsEntry("registerType", "IN_H1").containsEntry("entryKind", "issue").containsEntry("seq", 1).containsEntry("qty", 1)
                .containsEntry("itemId", item[0]).containsEntry("itemName", "Register H1 Item").containsEntry("prescriberName", "Dr Test Prescriber")
                .containsEntry("patientName", patient).containsEntry("recordedBy", c.staff().id().toString());
        assertThat((String) e.get("prescriberRegNo")).startsWith("REG-");
        assertThat(e.get("batchId")).isNotNull();
        // the patient name is stored as ciphertext, never as text
        assertThat(su().queryForObject("SELECT position(convert_to(?, 'UTF8') IN patient_name_enc) FROM controlled_register_entries WHERE tenant_id = ?",
                Integer.class, patient, c.tenant().id())).isZero();
        assertThat(count("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.register.entry_recorded.v1'", c.tenant().id())).isEqualTo(1);
    }

    @Test
    void ac6_aSaleThatFailsLeavesNoEntryAndNoGapInTheNumbers() {
        Ctx c = ctx();
        String[] item = h1Item(c, "Register H1 Rollback");
        ResponseEntity<Map> bad = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineItems",
                List.of(Map.of("chargeCode", item[1], "quantity", 1, "scheduleAckReason", "Checked the prescription")))), Map.class); // no Rx: refused
        assertThat(bad.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE tenant_id = ?", c.tenant().id())).isZero();
        sellH1(c, item);
        sellH1(c, item);
        assertThat(entries(c.token()).stream().map(m -> m.get("seq")).toList()).containsExactly(1, 2);
    }

    // ---- AC2 + AC5: append-only; only a row past retain_until can go, and only by the purge job -------------------------------

    @Test
    void ac2_ac5_updateDeleteAndTruncateAreRefusedAndRetentionIsThreeYears() {
        Ctx c = ctx();
        sellH1(c, h1Item(c, "Register H1 Append Only"));
        UUID id = UUID.fromString((String) entries(c.token()).get(0).get("id"));
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id = ? AND retain_until = entry_date + interval '3 years' AND entry_date = ?",
                id, java.sql.Date.valueOf(today()))).isEqualTo(1);

        assertThatThrownBy(() -> su().update("UPDATE controlled_register_entries SET qty = 2 WHERE id = ?", id)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> su().update("DELETE FROM controlled_register_entries WHERE id = ?", id)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> su().execute("TRUNCATE controlled_register_entries")).hasMessageContaining("append-only");
        // the purge flag alone does not help while the row is inside its retention
        assertThatThrownBy(() -> purge(id)).hasMessageContaining("append-only");
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id = ?", id)).isEqualTo(1);

        // an entry past retain_until may be archived, by the purge job only
        UUID old = UUID.randomUUID();
        su().update("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, recorded_by, recorded_at, entry_date, retain_until) " +
                "SELECT ?, tenant_id, 'IN_H1', 900, 'issue', item_id, 1, recorded_by, now() - interval '4 years', current_date - 1500, current_date - 400 " +
                "FROM controlled_register_entries WHERE id = ?", old, id);
        assertThatThrownBy(() -> su().update("DELETE FROM controlled_register_entries WHERE id = ?", old)).hasMessageContaining("append-only");
        purge(old);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id = ?", old)).isZero();
    }

    private static void purge(UUID id) {
        su().execute((java.sql.Connection con) -> {
            con.setAutoCommit(false);
            try (Statement s = con.createStatement()) {
                s.execute("SELECT set_config('app.register_purge', 'on', true)");
                s.execute("DELETE FROM controlled_register_entries WHERE id = '" + id + "'");
                con.commit();
            } catch (java.sql.SQLException ex) {
                con.rollback();
                throw ex;
            }
            return null;
        });
    }

    // ---- RLS ------------------------------------------------------------------------------------------------------------------

    @Test
    void anotherClinicNeitherSeesNorCorrectsAnEntry() {
        Ctx a = ctx();
        Ctx b = ctx();
        sellH1(a, h1Item(a, "Register H1 Tenant A"));
        String id = (String) entries(a.token()).get(0).get("id");
        assertThat(entries(b.token())).isEmpty();
        ResponseEntity<Map> r = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(b.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("correctsEntryId", id, "field", "qty", "newValue", "2", "reason", "Tenant B tries")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su().queryForList("SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname IN ('controlled_register_entries', 'controlled_register_counters')"))
                .hasSize(2).allSatisfy(m -> assertThat(m).containsEntry("relrowsecurity", true).containsEntry("relforcerowsecurity", true));
    }

    // ---- AC4: corrections are new rows ---------------------------------------------------------------------------------------

    @Test
    void ac4_aCorrectionIsANewRowThatPointsAtTheOriginalAndTheOriginalStaysAsWritten() {
        Ctx c = ctx();
        sellH1(c, h1Item(c, "Register H1 Correction"));
        Map<String, Object> original = entries(c.token()).get(0);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("correctsEntryId", original.get("id"), "field", "patient_address", "newValue", "12 Lake Road, Pune", "reason", "Address misheard at the counter");

        ResponseEntity<Map> r1 = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        assertThat(r1.getStatusCode()).as("%s", r1.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r1.getBody()).containsEntry("entryKind", "correction").containsEntry("correctsEntryId", original.get("id")).containsEntry("correctsSeq", 1)
                .containsEntry("correctionField", "patient_address").containsEntry("patientAddress", "12 Lake Road, Pune").containsEntry("seq", 2)
                .containsEntry("patientName", original.get("patientName")).containsEntry("prescriberName", "Dr Test Prescriber");
        ResponseEntity<Map> replay = exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, body), Map.class);
        assertThat(replay.getBody()).containsEntry("id", r1.getBody().get("id"));

        List<Map<String, Object>> all = entries(c.token());
        assertThat(all).hasSize(2);
        assertThat(all.get(0)).isEqualTo(original); // the original is untouched
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_corrected'", c.tenant().id())).isEqualTo(1);

        assertThat(exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("correctsEntryId", UUID.randomUUID().toString(), "field", "qty", "newValue", "2", "reason", "No such entry")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("correctsEntryId", original.get("id"), "field", "item_id", "newValue", "x", "reason", "Not allowed")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange("/v1/pharmacy/registers/NOPE", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- AC3: export, golden file, and speed -------------------------------------------------------------------------------

    @Test
    void ac3_csvMatchesTheGoldenFileAndPdfHasTheStatutoryColumns() throws Exception {
        Ctx c = ctx();
        String[] item = h1Item(c, "Golden H1 Item");
        sellH1(c, item);
        Map<String, Object> first = entries(c.token()).get(0);
        for (String[] f : new String[][]{{"patient_name", "Asha Rao"}, {"patient_address", "12 Lake Road, Pune"}, {"prescriber_name", "Dr Corrected"}, {"prescriber_reg_no", "REG-CORRECTED"}}) {
            // each correction copies the previous row's values, so correct the latest row in turn
            List<Map<String, Object>> now = entries(c.token());
            exchange(REG + "/corrections", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", UUID.randomUUID().toString(),
                    Map.of("correctsEntryId", now.get(now.size() - 1).get("id"), "field", f[0], "newValue", f[1], "reason", "Golden fixture")), Map.class);
        }
        String q = "?from=" + today() + "&to=" + today();
        ResponseEntity<byte[]> csv = exchange(REG + "/export" + q + "&format=csv", HttpMethod.GET, authed(c.token()), byte[].class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv.getHeaders().getFirst("Content-Disposition")).contains(".csv");
        String got = new String(csv.getBody(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        String golden = Files.readString(Path.of(getClass().getResource("/golden/phl022-h1-register.csv").toURI()));
        String batch = su().queryForObject("SELECT b.batch_no FROM controlled_register_entries e JOIN stock_batches b ON b.id = e.batch_id WHERE e.id = ?::uuid", String.class, first.get("id"));
        String patient = "Meera Nair";
        List<String> lines = got.lines().toList();
        // row 1 is the sale; the four corrections each copy the last row, so the last row carries every corrected value
        String expectedLast = golden.lines().toList().get(2).replace("{SEQ2}", "5").replace("{SEQ1}", "4").replace("{DATE}", today().toString()).replace("{BATCH}", batch == null ? "" : batch);
        assertThat(lines.get(0)).isEqualTo(golden.lines().findFirst().orElseThrow());
        assertThat(lines.get(1)).isEqualTo(golden.lines().toList().get(1).replace("{SEQ1}", "1").replace("{DATE}", today().toString()).replace("{PATIENT}", patient)
                .replace("{REG}", (String) first.get("prescriberRegNo")).replace("{BATCH}", batch == null ? "" : batch));
        assertThat(lines.get(lines.size() - 1)).isEqualTo(expectedLast);

        ResponseEntity<byte[]> pdf = exchange(REG + "/export" + q + "&format=pdf", HttpMethod.GET, authed(c.token()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(pdf.getBody(), StandardCharsets.ISO_8859_1);
        assertThat(text).startsWith("%PDF");
        assertThat(text).contains("Sl No | Date | Patient name | Patient address | Prescriber name | Prescriber reg no | Drug | Batch no | Qty");
        assertThat(exchange(REG + "/export" + q + "&format=xml", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void ac3_threeYearsOfEntriesExportInUnderTenSeconds() {
        Ctx c = ctx();
        String[] item = h1Item(c, "Register H1 Volume");
        sellH1(c, item);
        su().update("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, prescriber_name, prescriber_reg_no, " +
                "recorded_by, recorded_at, entry_date, retain_until) SELECT gen_random_uuid(), e.tenant_id, 'IN_H1', 1000 + g, 'issue', e.item_id, 1, 'Dr Volume', 'REG-V', " +
                "e.recorded_by, now(), current_date - (g % 1095), current_date + 1000 FROM controlled_register_entries e, generate_series(1, 20000) g WHERE e.tenant_id = ?", c.tenant().id());
        String q = "?from=" + today().minusYears(3) + "&to=" + today();
        for (String format : List.of("csv", "pdf")) {
            long t0 = System.nanoTime();
            ResponseEntity<byte[]> r = exchange(REG + "/export" + q + "&format=" + format, HttpMethod.GET, authed(c.token()), byte[].class);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody().length).isGreaterThan(100_000);
            assertThat(ms).as("%s export of 20001 entries took %d ms", format, ms).isLessThan(10_000);
        }
        // paging walks the same rows in seq order without repeats
        ResponseEntity<Map> p1 = exchange(REG + "?from=" + today().minusYears(3) + "&to=" + today() + "&limit=500", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat((List<?>) p1.getBody().get("entries")).hasSize(500);
        ResponseEntity<Map> p2 = exchange(REG + "?from=" + today().minusYears(3) + "&to=" + today() + "&limit=500&cursor=" + p1.getBody().get("nextCursor"), HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(((Map<?, ?>) ((List<?>) p2.getBody().get("entries")).get(0)).get("seq")).isEqualTo(((Map<?, ?>) ((List<?>) p1.getBody().get("entries")).get(499)).get("seq") instanceof Integer i ? i + 1 : null);
    }
}
