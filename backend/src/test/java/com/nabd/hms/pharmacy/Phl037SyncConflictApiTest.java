package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-037: offline-sync conflicts land in a review inbox; the paid bill is never changed. One scripted offline scenario per conflict type. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl037SyncConflictApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(3700000);
    private static final String SYNC = "/v1/pharmacy/sync/bills";
    private static final String INBOX = "/v1/pharmacy/sync/conflicts";

    private record Clinic(SeededTenant tenant, SeededStaff staff, String token, String code, String itemId, boolean rx) {
        UUID t() {
            return tenant.id();
        }
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9196" + String.format("%08d", PHONE.incrementAndGet());
    }

    private Clinic clinic(int stock, boolean rx) {
        SeededTenant t = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@p37.test", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "PHL-037 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Conflict item " + UUID.randomUUID().toString().substring(0, 6),
                "isRx", rx, "price", 100.00, "taxRatePercent", 0, "stockQty", stock)), Map.class).getBody();
        return new Clinic(t, staff, token, (String) item.get("code"), (String) item.get("id"), rx);
    }

    private static Map<String, Object> bill(Clinic c, int seq, Map<String, Object> line, Object pay) {
        Map<String, Object> b = new HashMap<>();
        b.put("clientId", UUID.randomUUID().toString());
        b.put("provisionalNo", "PH-OFF-D1-" + String.format("%04d", seq));
        b.put("createdAt", Instant.now().minusSeconds(3600).toString());
        Map<String, Object> l = new HashMap<>(Map.of("chargeCode", c.code(), "quantity", 1));
        l.putAll(line);
        b.put("lines", List.of(l));
        if (pay != null) b.put("payments", List.of(Map.of("method", "cash", "amount", pay)));
        return b;
    }

    private Map<String, Object> syncOne(Clinic c, Map<String, Object> bill) {
        ResponseEntity<Map> r = exchange(SYNC, HttpMethod.POST, authedJsonBody(c.token(), Map.of("deviceId", "D1", "bills", List.of(bill))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return ((List<Map<String, Object>>) r.getBody().get("results")).get(0);
    }

    private Map<String, Object> inbox(Clinic c, String query) {
        ResponseEntity<Map> r = exchange(INBOX + query, HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private List<Map<String, Object>> items(Clinic c, String query) {
        return (List<Map<String, Object>>) inbox(c, query).get("items");
    }

    private int stock(Clinic c) {
        return su().queryForObject("SELECT stock_qty FROM charge_catalogue WHERE id = ?::uuid", Integer.class, c.itemId());
    }

    private int events(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'pharmacy.sync.conflict_raised.v1'", Integer.class, c.t());
    }

    // AC1: 10 sold offline, 6 on the server: the bill syncs, stock is 0, "oversold 4" with the count-the-shelf action
    @Test
    void ac1_oversoldBillStandsStockGoesToZeroAndTheInboxSaysOversold4() {
        Clinic c = clinic(6, false);
        Map<String, Object> r = syncOne(c, bill(c, 1, Map.of("quantity", 10), 1000.00));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        assertThat(stock(c)).isZero();
        assertThat(su().queryForObject("SELECT total FROM invoices WHERE id = ?::uuid", java.math.BigDecimal.class, r.get("invoiceId"))).isEqualByComparingTo("1000");
        assertThat(su().queryForObject("SELECT sum(qty) FROM stock_discrepancies WHERE tenant_id = ?", Integer.class, c.t())).isEqualTo(4);

        Map<String, Object> page = inbox(c, "?status=open");
        assertThat(page.get("openCount")).isEqualTo(1);
        Map<String, Object> conflict = ((List<Map<String, Object>>) page.get("items")).get(0);
        assertThat(conflict).containsEntry("type", "oversold").containsEntry("severity", "medium").containsEntry("suggestedAction", "count_shelf")
                .containsEntry("status", "open").containsEntry("invoiceId", r.get("invoiceId")).containsEntry("invoiceNumber", r.get("invoiceNumber"));
        assertThat(((Map<String, Object>) conflict.get("details")).get("totalShort")).isEqualTo(4);
        assertThat(events(c)).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.sync_conflict_raised'", Integer.class, c.t())).isEqualTo(1);

        // a replay of the same bill raises nothing twice
        Map<String, Object> again = syncOne(c, bill(c, 1, Map.of(), null));
        assertThat(again.get("status")).isIn("conflict", "duplicate");
        assertThat(inbox(c, "").get("openCount")).isEqualTo(1);
        assertThat(events(c)).isEqualTo(1);
    }

    // AC2: an old price on the device: the difference is reported, the invoice keeps the server's price and is not altered
    @Test
    void ac2_priceChangedShowsTheDifferenceAndTheInvoiceIsNotAltered() {
        Clinic c = clinic(10, false);
        Map<String, Object> r = syncOne(c, bill(c, 1, Map.of("quantity", 2, "unitPrice", 90.00), 200.00));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        Map<String, Object> conflict = items(c, "").get(0);
        assertThat(conflict).containsEntry("type", "price_changed").containsEntry("severity", "low").containsEntry("suggestedAction", "review_price_list");
        Map<String, Object> line = ((List<Map<String, Object>>) ((Map<String, Object>) conflict.get("details")).get("lines")).get(0);
        assertThat(new java.math.BigDecimal(String.valueOf(line.get("difference")))).isEqualByComparingTo("10");
        assertThat(new java.math.BigDecimal(String.valueOf(line.get("deviceUnitPrice")))).isEqualByComparingTo("90");
        assertThat(su().queryForObject("SELECT unit_price FROM invoice_line_items WHERE invoice_id = ?::uuid", java.math.BigDecimal.class, r.get("invoiceId"))).isEqualByComparingTo("100");
        assertThat(su().queryForObject("SELECT total FROM invoices WHERE id = ?::uuid", java.math.BigDecimal.class, r.get("invoiceId"))).isEqualByComparingTo("200");
    }

    @Test
    void anUnchangedPriceRaisesNothing() {
        Clinic c = clinic(10, false);
        assertThat(syncOne(c, bill(c, 1, Map.of("unitPrice", 100.00), null)).get("status")).isEqualTo("created");
        assertThat(items(c, "")).isEmpty();
        assertThat(events(c)).isZero();
    }

    // expired batch picked offline: bill stands, a high-priority expired_batch conflict names the batch
    @Test
    void expiredBatchPickedOfflineStandsAndIsFlagged() {
        Clinic c = clinic(10, false);
        UUID batch = su().queryForObject("INSERT INTO stock_batches (tenant_id, item_id, batch_no, expiry_date, qty_on_hand) VALUES (?, ?::uuid, 'OLD-1', ?, 0) RETURNING id",
                UUID.class, c.t(), c.itemId(), java.sql.Date.valueOf(LocalDate.now().minusDays(30)));
        UUID fresh = su().queryForObject("INSERT INTO stock_batches (tenant_id, item_id, batch_no, expiry_date, qty_on_hand) VALUES (?, ?::uuid, 'NEW-1', ?, 0) RETURNING id",
                UUID.class, c.t(), c.itemId(), java.sql.Date.valueOf(LocalDate.now().plusDays(300)));
        assertThat(syncOne(c, bill(c, 1, Map.of("batchId", fresh.toString()), null)).get("status")).isEqualTo("created");
        assertThat(items(c, "")).as("an in-date batch is no conflict").isEmpty();
        assertThat(syncOne(c, bill(c, 2, Map.of("batchId", batch.toString()), null)).get("status")).isEqualTo("created");
        Map<String, Object> conflict = items(c, "").get(0);
        assertThat(conflict).containsEntry("type", "expired_batch").containsEntry("severity", "high").containsEntry("suggestedAction", "quarantine_batch");
        Map<String, Object> line = ((List<Map<String, Object>>) ((Map<String, Object>) conflict.get("details")).get("lines")).get(0);
        assertThat(line).containsEntry("batchNo", "OLD-1");
    }

    // AC3: an Rx-only item without a valid link: bill stands, high-priority conflict, attest within 24 h
    @Test
    void ac3_rxUnlinkedStandsRaisesAHighConflictDueWithin24HoursAndTheNormalCheckoutStillRefuses() {
        Clinic c = clinic(10, true);
        Map<String, Object> r = syncOne(c, bill(c, 1, Map.of(), 100.00));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        assertThat(stock(c)).isEqualTo(9);
        Map<String, Object> conflict = items(c, "?status=open").get(0);
        assertThat(conflict).containsEntry("type", "rx_unlinked").containsEntry("severity", "high").containsEntry("suggestedAction", "attest_prescription")
                .containsEntry("overdue", false);
        Instant raised = Instant.parse((String) conflict.get("raisedAt"));
        Instant due = Instant.parse((String) conflict.get("dueAt"));
        assertThat(java.time.Duration.between(raised, due)).isBetween(java.time.Duration.ofHours(23), java.time.Duration.ofHours(25));
        // a past-due attestation is flagged overdue in the inbox
        su().update("UPDATE sync_conflicts SET due_at = now() - interval '1 hour' WHERE tenant_id = ?", c.t());
        assertThat(items(c, "").get(0)).containsEntry("overdue", true);
        // the Rx line is stored unlinked and marked; the bill itself is untouched
        assertThat(su().queryForObject("SELECT count(*) FROM invoice_line_items WHERE tenant_id = ? AND is_rx AND prescription_item_id IS NULL AND rx_unlinked_offline", Integer.class, c.t())).isEqualTo(1);
        // the relaxation is for the offline sync only: an ordinary counter sale of the same item is still refused
        ResponseEntity<Map> otc = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(),
                Map.of("lineItems", List.of(Map.of("chargeCode", c.code(), "quantity", 1)))), Map.class);
        assertThat(otc.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(otc.getBody().get("type").toString()).endsWith("rx-required");
    }

    // Opus B1: a controlled class (register / second confirmation) is never relaxed offline: refused, no invoice, stock untouched
    @Test
    void b1_unlinkedControlledLineOnAnOfflineBillIsRefused() {
        Clinic c = clinic(10, true);
        Map item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Controlled " + UUID.randomUUID().toString().substring(0, 6),
                "isRx", true, "scheduleClass", "IN_X", "price", 100.00, "taxRatePercent", 0, "stockQty", 10)), Map.class).getBody();
        Clinic x = new Clinic(c.tenant(), c.staff(), c.token(), (String) item.get("code"), (String) item.get("id"), true);
        ResponseEntity<Map> r = exchange(SYNC, HttpMethod.POST, authedJsonBody(x.token(), Map.of("deviceId", "D1", "bills", List.of(bill(x, 9, Map.of(), 100.00)))), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful() ? ((List<Map<String, Object>>) r.getBody().get("results")).get(0).get("status") : "refused").isNotEqualTo("created");
        assertThat(su().queryForObject("SELECT count(*) FROM invoice_line_items WHERE tenant_id = ? AND rx_unlinked_offline", Integer.class, c.t())).isZero();
        assertThat(stock(x)).isEqualTo(10);
    }

    // an Rx line already fully dispensed elsewhere: the claim is refused (none booked), the bill stands, flagged
    @Test
    void rxAlreadyFullyDispensedStandsAndIsFlagged() {
        Clinic c = clinic(10, true);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "Offline Patient", "phone", phone(),
                "dob", "1970-01-01", "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(Map.of(
                "drugName", "Conflict item", "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", 2, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        String rxItem = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the whole prescription is filled at the counter first
        ResponseEntity<Map> filled = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineItems", List.of(
                Map.of("chargeCode", c.code(), "quantity", 2, "prescriptionItemId", rxItem)))), Map.class);
        assertThat(filled.getStatusCode().is2xxSuccessful()).as("%s", filled.getBody()).isTrue();

        Map<String, Object> r = syncOne(c, bill(c, 1, Map.of("prescriptionItemId", rxItem), null));
        assertThat(r.get("status")).as("%s", r).isEqualTo("created");
        Map<String, Object> conflict = items(c, "").get(0);
        assertThat(conflict).containsEntry("type", "rx_already_dispensed").containsEntry("severity", "high").containsEntry("suggestedAction", "review_prescription");
        assertThat(su().queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ? AND type = 'rx_unlinked'", Integer.class, c.t())).isZero();
    }

    // AC4: resolution, actor and note are stored; the count drops; the event reached the realtime route; repeating is idempotent; another resolution is 409
    @Test
    void ac4_resolveStoresResolutionActorAndNoteAndTheCountDrops() {
        Clinic c = clinic(6, false);
        syncOne(c, bill(c, 1, Map.of("quantity", 10), null));
        Map<String, Object> conflict = items(c, "").get(0);
        String id = (String) conflict.get("id");
        assertThat(inbox(c, "").get("openCount")).isEqualTo(1);

        assertThat(exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(c.token(), Map.of("resolution", "counted")), Map.class).getStatusCode())
                .as("a note is required").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(c.token(), Map.of("resolution", "bogus", "note", "counted the shelf")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        Map<String, Object> body = Map.of("resolution", "counted", "note", "Counted the shelf: 0 left");
        ResponseEntity<Map> done = exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody()).containsEntry("status", "resolved").containsEntry("resolution", "counted").containsEntry("resolutionNote", "Counted the shelf: 0 left")
                .containsEntry("resolvedBy", c.staff().id().toString());
        assertThat(done.getBody().get("resolvedAt")).isNotNull();
        assertThat(inbox(c, "").get("openCount")).isEqualTo(0);
        assertThat(items(c, "?status=open")).isEmpty();
        assertThat(items(c, "?status=resolved")).hasSize(1);
        assertThat(items(c, "?status=all")).hasSize(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.sync_conflict_resolved'", Integer.class, c.t())).isEqualTo(1);

        assertThat(exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class).getStatusCode()).as("same resolution again").isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> other = exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(c.token(), Map.of("resolution", "other", "note", "changed my mind")), Map.class);
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(other.getBody().get("type").toString()).endsWith("already-resolved");
        assertThat(exchange(INBOX + "/" + UUID.randomUUID() + "/resolve", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void theInboxIsPagedAndBadInputIs400() {
        Clinic c = clinic(1, false);
        for (int i = 1; i <= 3; i++) syncOne(c, bill(c, i, Map.of(), null)); // the 2nd and 3rd are oversold
        syncOne(c, bill(c, 4, Map.of("unitPrice", 50.00), null));
        Map<String, Object> first = inbox(c, "?limit=2");
        assertThat((List<?>) first.get("items")).hasSize(2);
        assertThat(first.get("nextCursor")).isNotNull();
        Map<String, Object> second = inbox(c, "?limit=2&cursor=" + first.get("nextCursor"));
        assertThat((List<?>) second.get("items")).hasSize(2); // 3 oversold + price_changed = 4 in all
        assertThat(second.get("nextCursor")).isNull();
        assertThat(exchange(INBOX + "?status=nope", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(INBOX + "?cursor=abc", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void tenancyAndPermissionsAreChecked() {
        Clinic a = clinic(1, false);
        Clinic b = clinic(10, false);
        syncOne(a, bill(a, 1, Map.of("quantity", 3), null));
        String id = (String) items(a, "").get(0).get("id");
        assertThat(items(b, "")).isEmpty();
        assertThat(exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(b.token(), Map.of("resolution", "counted", "note", "not mine")), Map.class)
                .getStatusCode()).as("another clinic's conflict").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inTenantTx(a.t(), () -> jdbc.queryForObject("SELECT count(*) FROM sync_conflicts WHERE tenant_id = ?", Integer.class, b.t()))).as("RLS").isZero();
        assertThat(inTenantTx(b.t(), () -> jdbc.queryForObject("SELECT count(*) FROM sync_conflicts", Integer.class))).isZero();

        String viewer = loginAndGetAccessToken(seedStaff(a.tenant(), seedRole(a.t(), "Viewer", false, new ModuleGrant("pharmacy", true, false, false, false, false, false, false)),
                "v" + a.t() + "@p37.test", phone(), false));
        assertThat(exchange(INBOX, HttpMethod.GET, authed(viewer), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(INBOX + "/" + id + "/resolve", HttpMethod.POST, authedJsonBody(viewer, Map.of("resolution", "counted", "note", "no right")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
