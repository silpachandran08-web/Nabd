package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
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

/** PHL-035: the counter's offline snapshot (full and delta by change_seq, deletes, tenant isolation, permission). */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl035SnapshotApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(3500000);

    @Autowired
    private StockCommands stock;

    private record Clinic(SeededTenant tenant, String token, UUID staffId) {
    }

    private static String phone() {
        return "+9195" + String.format("%08d", PHONE.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff staff = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.id() + "@p35.test", phone(), false);
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "in_house", "reason", "PHL-035 test")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(t, token, staff.id());
    }

    private Map addItem(Clinic c, String name, double price) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", price, "taxRatePercent", 12, "stockQty", 10));
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private Map snap(String token, Long since) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        ResponseEntity<Map> r = exchange("/v1/pharmacy/sync/snapshot" + (since == null ? "" : "?sinceSeq=" + since), HttpMethod.GET, new HttpEntity<>(h), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
        return r.getBody();
    }

    private UUID receive(Clinic c, Object item, String no, int qty) {
        return inTenantTx(c.tenant().id(), () -> stock.receiveBatch(UUID.fromString((String) item), new BatchReceipt(no, LocalDate.now().plusMonths(18),
                new BigDecimal("12.00"), new BigDecimal("7.5000"), qty, "A1", null, null), c.staffId(), "GRN " + no).batchId());
    }

    private static List<Map<String, Object>> list(Map m, String k) {
        return (List<Map<String, Object>>) m.get(k);
    }

    @Test
    void fullSnapshotCarriesItemsBatchesPricesAndRulesThenDeltaCarriesOnlyChangesAndDeletes() {
        Clinic c = clinic();
        Map a = addItem(c, "Snap A", 30.00);
        Map b = addItem(c, "Snap B", 20.00);
        UUID batchA = receive(c, a.get("id"), "SNAP-1", 5);

        Map full = snap(c.token(), null);
        assertThat(full).containsEntry("full", true);
        assertThat(list(full, "items")).extracting(r -> r.get("name")).containsExactly("Snap A", "Snap B");
        assertThat(received(full)).extracting(r -> r.get("id")).containsExactly(batchA.toString());
        assertThat(list(full, "prices")).hasSize(2).anySatisfy(p -> {
            assertThat(p.get("itemId")).isEqualTo(a.get("id"));
            assertThat(new BigDecimal(String.valueOf(p.get("price")))).isEqualByComparingTo("30.00");
            assertThat(new BigDecimal(String.valueOf(p.get("taxRatePercent")))).isEqualByComparingTo("12");
        });
        assertThat(list(full, "rules")).isNotEmpty();
        assertThat(((Map) full.get("deletes")).get("items")).isEqualTo(List.of());
        long seq = ((Number) full.get("seq")).longValue();
        assertThat(seq).isPositive();

        // nothing changed: an empty delta at the same cursor
        Map none = snap(c.token(), seq);
        assertThat(none).containsEntry("full", false);
        assertThat(list(none, "items")).isEmpty();
        assertThat(list(none, "batches")).isEmpty();
        assertThat(((Number) none.get("seq")).longValue()).isEqualTo(seq);

        // price change on A, B switched off, A's batch quarantined, a second batch received
        assertThat(exchange("/v1/pharmacy/items/" + a.get("id"), HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("name", "Snap A", "price", 45.00)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/pharmacy/items/" + b.get("id") + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("active", false)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        su().update("UPDATE stock_batches SET status = 'quarantined' WHERE id = ?", batchA);
        UUID batchA2 = receive(c, a.get("id"), "SNAP-2", 7);

        Map delta = snap(c.token(), seq);
        assertThat(list(delta, "items")).extracting(r -> r.get("id")).containsExactly(a.get("id"));
        assertThat(list(delta, "prices")).hasSize(1);
        assertThat(new BigDecimal(String.valueOf(list(delta, "prices").get(0).get("price")))).isEqualByComparingTo("45.00");
        assertThat(list(delta, "batches")).extracting(r -> r.get("id")).containsExactly(batchA2.toString());
        Map deletes = (Map) delta.get("deletes");
        assertThat((List<String>) deletes.get("items")).containsExactly((String) b.get("id"));
        assertThat((List<String>) deletes.get("batches")).containsExactly(batchA.toString());
        assertThat(((Number) delta.get("seq")).longValue()).isGreaterThan(seq);

        // a stale cursor from a full replay still lands on the same end state: re-reading from 0 omits the removed rows
        Map again = snap(c.token(), null);
        assertThat(list(again, "items")).extracting(r -> r.get("id")).containsExactly(a.get("id"));
        assertThat(received(again)).extracting(r -> r.get("id")).containsExactly(batchA2.toString());
    }

    @Test
    void snapshotNeverShowsAnotherClinicsRowsAndNeedsTheDispenseGrant() {
        Clinic a = clinic();
        Clinic b = clinic();
        Map ia = addItem(a, "Only A", 10.00);
        addItem(b, "Only B", 10.00);
        receive(a, ia.get("id"), "A-1", 3);
        Map sb = snap(b.token(), null);
        assertThat(list(sb, "items")).extracting(r -> r.get("name")).containsExactly("Only B");
        assertThat(received(sb)).isEmpty();
        // B's cursor means nothing against A's data: A's delta from B's seq still shows only A's changes
        assertThat(list(snap(a.token(), ((Number) sb.get("seq")).longValue()), "items")).extracting(r -> r.get("name")).isSubsetOf("Only A");

        String viewer = loginAndGetAccessToken(seedStaff(a.tenant(), seedRole(a.tenant().id(), "Viewer", false,
                new ModuleGrant("pharmacy", true, true, false, false, false, false, false)), "v" + a.tenant().id() + "@p35.test", phone(), false));
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(viewer);
        assertThat(exchange("/v1/pharmacy/sync/snapshot", HttpMethod.GET, new HttpEntity<>(h), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/pharmacy/sync/snapshot", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /** Item creation seeds an OPENING batch; the tests care about the batches they receive themselves. */
    private static List<Map<String, Object>> received(Map snap) {
        return list(snap, "batches").stream().filter(r -> !"OPENING".equals(r.get("batchNo"))).toList();
    }
}
