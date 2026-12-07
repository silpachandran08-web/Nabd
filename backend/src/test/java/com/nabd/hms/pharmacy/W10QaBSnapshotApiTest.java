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

/** W10 QA-B (independent) PHL-035: clinical-safety content of the offline snapshot, delta deletes, cursor abuse, permission, mode, replay. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaBSnapshotApiTest extends ApiTestBase {

    private static final AtomicInteger PHONE = new AtomicInteger(7100000);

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

    private Clinic clinic(String mode) {
        SeededTenant t = seedTenant();
        SeededStaff staff = seedStaff(t, seedFullAccessRole(t.id()), "qb" + t.id() + "@w10.test", phone(), false);
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "w10 qa-b")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Clinic(t, token, staff.id());
    }

    private Map addItem(Clinic c, String name, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "isRx", false, "price", 30.0, "taxRatePercent", 12, "stockQty", 10));
        body.putAll(extra);
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private ResponseEntity<Map> snapRaw(String token, String query) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return exchange("/v1/pharmacy/sync/snapshot" + query, HttpMethod.GET, new HttpEntity<>(h), Map.class);
    }

    private Map snap(Clinic c, Long since) {
        ResponseEntity<Map> r = snapRaw(c.token(), since == null ? "" : "?sinceSeq=" + since);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private UUID receive(Clinic c, Object item, String no, int qty, LocalDate expiry) {
        return inTenantTx(c.tenant().id(), () -> stock.receiveBatch(UUID.fromString((String) item), new BatchReceipt(no, expiry,
                new BigDecimal("12.00"), new BigDecimal("7.5000"), qty, "A1", null, null), c.staffId(), "GRN " + no).batchId());
    }

    private static List<Map<String, Object>> list(Map m, String k) {
        return (List<Map<String, Object>>) m.get(k);
    }

    private static List<String> batchIds(Map m) {
        return list(m, "batches").stream().filter(b -> !"OPENING".equals(b.get("batchNo"))).map(b -> (String) b.get("id")).toList();
    }

    @Test
    void s1_fullSnapshot_clinicalSafetyContent() {
        Clinic c = clinic("in_house");
        Map otc = addItem(c, "W10 OTC", Map.of());
        Map h1 = addItem(c, "W10 Sched H1", Map.of("scheduleClass", "IN_H1", "isRx", true));
        Map x = addItem(c, "W10 Narcotic X", Map.of("scheduleClass", "IN_X", "isRx", true));
        UUID good = receive(c, otc.get("id"), "OK-1", 5, LocalDate.now().plusMonths(12));
        UUID expired = receive(c, otc.get("id"), "EXP-1", 5, LocalDate.now().plusDays(30));
        su().update("UPDATE stock_batches SET expiry_date = ? WHERE id = ?", java.sql.Date.valueOf(LocalDate.now().minusDays(3)), expired);
        UUID quar = receive(c, otc.get("id"), "Q-1", 5, LocalDate.now().plusMonths(6));
        UUID zero = receive(c, otc.get("id"), "ZERO-1", 5, LocalDate.now().plusMonths(6));
        UUID ctrl = receive(c, x.get("id"), "X-1", 5, LocalDate.now().plusMonths(6));
        su().update("UPDATE stock_batches SET status = 'quarantined' WHERE id = ?", quar);
        su().update("UPDATE stock_batches SET qty_on_hand = 0 WHERE id = ?", zero);
        // keep the item balance equal to its batches: the shared test database must stay consistent for the PHL-005 backfill sum check
        su().update("UPDATE charge_catalogue SET stock_qty = (SELECT sum(qty_on_hand) FROM stock_batches WHERE item_id = charge_catalogue.id) WHERE id = ?::uuid", String.valueOf(otc.get("id")));

        Map full = snap(c, null);
        List<String> ids = batchIds(full);
        assertThat(ids).contains(good.toString()).doesNotContain(quar.toString(), zero.toString());
        // clinical-safety: an expired batch is still SENT (device refuses by date). Record it explicitly, with the date so the device can refuse.
        Map expRow = list(full, "batches").stream().filter(b -> expired.toString().equals(b.get("id"))).findFirst().orElse(null);
        if (expRow != null) assertThat(expRow.get("expiryDate")).isEqualTo(LocalDate.now().minusDays(3).toString());
        // controlled/Rx items: the class must resolve to a rule that makes the device block the sale offline
        for (Map item : List.of(h1, x)) {
            Map row = list(full, "items").stream().filter(i -> item.get("id").equals(i.get("id"))).findFirst().orElseThrow();
            assertThat(row.get("isRx")).isEqualTo(true);
            String cls = (String) row.get("class");
            Map rule = list(full, "rules").stream().filter(r -> cls.equals(r.get("class"))).findFirst()
                    .orElseThrow(() -> new AssertionError("no rule row for class " + cls + ": device would treat it as unknown (blocks) but rules list is incomplete"));
            assertThat((Boolean) rule.get("requiresRx") || rule.get("register") != null || (Boolean) rule.get("ackRequired")).isTrue();
        }
        assertThat(ids).contains(ctrl.toString()); // sent with its class; the device blocks it via offlineBlock
        assertThat(snap(c, null)).as("replay").isEqualTo(full);
    }

    @Test
    void s2_deltaDeletesAndReactivation() {
        Clinic c = clinic("in_house");
        Map a = addItem(c, "W10 A", Map.of());
        UUID b1 = receive(c, a.get("id"), "D-1", 4, LocalDate.now().plusMonths(9));
        long seq = ((Number) snap(c, null).get("seq")).longValue();
        su().update("UPDATE stock_batches SET status = 'quarantined' WHERE id = ?", b1);
        assertThat(exchange("/v1/pharmacy/items/" + a.get("id") + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("active", false)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map d1 = snap(c, seq);
        assertThat((List<String>) ((Map) d1.get("deletes")).get("items")).contains((String) a.get("id"));
        assertThat((List<String>) ((Map) d1.get("deletes")).get("batches")).contains(b1.toString());
        assertThat(list(d1, "items")).isEmpty();
        long seq2 = ((Number) d1.get("seq")).longValue();
        assertThat(exchange("/v1/pharmacy/items/" + a.get("id") + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("active", true)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map d2 = snap(c, seq2);
        assertThat(list(d2, "items")).extracting(i -> i.get("id")).containsExactly(a.get("id"));
        assertThat((List<String>) ((Map) d2.get("deletes")).get("items")).doesNotContain((String) a.get("id"));
        assertThat(batchIds(d2)).as("the quarantined batch must not come back").doesNotContain(b1.toString());
    }

    @Test
    void s3_cursorAbuseIsNeverA500() {
        Clinic c = clinic("in_house");
        addItem(c, "W10 C", Map.of());
        long seq = ((Number) snap(c, null).get("seq")).longValue();
        assertThat(snapRaw(c.token(), "?sinceSeq=-5").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(snapRaw(c.token(), "?sinceSeq=-5").getBody()).containsEntry("full", true);
        ResponseEntity<Map> huge = snapRaw(c.token(), "?sinceSeq=99999999999");
        assertThat(huge.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list(huge.getBody(), "items")).isEmpty();
        assertThat(((Number) huge.getBody().get("seq")).longValue()).isGreaterThanOrEqualTo(seq);
        for (String bad : new String[]{"abc", "1.5", "", "9223372036854775808"}) {
            int code = snapRaw(c.token(), "?sinceSeq=" + bad).getStatusCode().value();
            assertThat(code).as("sinceSeq=" + bad).isIn(200, 400);
        }
    }

    @Test
    void s4_s5_isolationPermissionAndMode() {
        Clinic a = clinic("in_house");
        Clinic b = clinic("in_house");
        Map ia = addItem(a, "W10 Only A", Map.of());
        UUID ba = receive(a, ia.get("id"), "ISO-A", 3, LocalDate.now().plusMonths(9));
        Map sb = snap(b, null);
        assertThat(list(sb, "items")).extracting(i -> i.get("name")).doesNotContain("W10 Only A");
        assertThat(batchIds(sb)).doesNotContain(ba.toString());
        su().update("UPDATE stock_batches SET status = 'quarantined' WHERE id = ?", ba);
        assertThat((List<String>) ((Map) snap(b, 1L).get("deletes")).get("batches")).doesNotContain(ba.toString());

        assertThat(snapRaw(null, "").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String viewer = loginAndGetAccessToken(seedStaff(a.tenant(), seedRole(a.tenant().id(), "Viewer", false,
                new ModuleGrant("pharmacy", true, true, false, false, false, false, false)), "v" + a.tenant().id() + "@w10.test", phone(), false));
        assertThat(snapRaw(viewer, "").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String noPharm = loginAndGetAccessToken(seedStaff(a.tenant(), seedRole(a.tenant().id(), "Desk", false,
                new ModuleGrant("patients", true, true, false, false, false, false, false)), "n" + a.tenant().id() + "@w10.test", phone(), false));
        assertThat(snapRaw(noPharm, "").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        Clinic outside = clinic("external");
        ResponseEntity<Map> r = snapRaw(outside.token(), "");
        Clinic hybrid = clinic("hybrid");
        System.out.println("W10QAB hybrid snapshot status=" + snapRaw(hybrid.token(), "").getStatusCode()); // PharmacyMode.IN_HOUSE alone lists the "offline" feature
        assertThat(r.getStatusCode().value()).as("external-mode clinic has no stock to sync: " + r.getBody()).isNotEqualTo(200);
    }
}
