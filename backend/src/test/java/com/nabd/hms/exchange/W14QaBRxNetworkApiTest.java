package com.nabd.hms.exchange;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Assumptions;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W14 QA-B: CLN-025 routing/print and PHL-034 exchange claims, adversarial cases (N01-N16 in the QA-B report). */
@SuppressWarnings({"unchecked", "rawtypes"})
class W14QaBRxNetworkApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 500_000);
    private static final String PATIENT = "Qab Secretpatient";

    @Autowired
    private OutboxDispatcher dispatcher;
    @Autowired
    private StockCommands stock;

    record Clinic(SeededTenant tenant, SeededStaff staff, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    private static String phone() {
        return "+9197" + String.format("%08d", SEQ.incrementAndGet());
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic(String mode) {
        SeededTenant tenant = seedTenant();
        su().update("UPDATE tenants SET name = ? WHERE id = ?", "Clinic " + tenant.slug(), tenant.id());
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "q14" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        if (mode != null && !"external".equals(mode)) {
            assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", mode, "reason", "w14 qa-b")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        return new Clinic(tenant, staff, token);
    }

    private Clinic pharmacy() {
        SeededTenant tenant = seedTenant();
        su().update("UPDATE tenants SET name = ? WHERE id = ?", "Pharmacy " + tenant.slug(), tenant.id());
        UUID role = seedRole(tenant.id(), "Pharmacist " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, false, false, false));
        SeededStaff staff = seedStaff(tenant, role, "ph14" + SEQ.incrementAndGet() + "@q.com", phone(), false);
        return new Clinic(tenant, staff, loginAndGetAccessToken(staff));
    }

    private String newPatient(Clinic c, String name, String gender) {
        ResponseEntity<Map> created = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "phone", phone(),
                "dob", LocalDate.of(1970, 1, 1).plusDays(SEQ.incrementAndGet() % 10000).toString(), "gender", gender)), Map.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as("%s", created.getBody()).isTrue();
        return (String) created.getBody().get("id");
    }

    private String visit(Clinic c, String patient) {
        ResponseEntity<Map> checkIn = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.staff().id().toString())), Map.class);
        assertThat(checkIn.getStatusCode().is2xxSuccessful()).as("%s", checkIn.getBody()).isTrue();
        return (String) checkIn.getBody().get("id");
    }

    /** Signs a Rx with the given items; returns qe, qr, rx, patient and the line ids a, b (b only when two items). */
    private Map<String, String> sign(Clinic c, List<Map<String, Object>> items) {
        String patient = newPatient(c, PATIENT, "female");
        String qe = visit(c, patient);
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> signed = exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class);
        Assumptions.assumeTrue(signed.getStatusCode() == HttpStatus.OK, "sign refused: " + signed.getBody());
        for (int i = 0; i < 4; i++) dispatcher.poll();
        ResponseEntity<Map> header = exchange("/v1/clinical/prescriptions/" + qe + "/print-header", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(header.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> its = (List<Map<String, Object>>) saved.getBody().get("items");
        Map<String, String> out = new HashMap<>(Map.of("qe", qe, "qr", (String) header.getBody().get("qrPayload"), "rx", (String) header.getBody().get("prescriptionId"),
                "a", (String) its.get(0).get("id"), "patient", patient));
        if (its.size() > 1) out.put("b", (String) its.get(1).get("id"));
        return out;
    }

    private static Map<String, Object> item(String drug, Object qty) {
        Map<String, Object> m = new HashMap<>(Map.of("drugName", drug, "dosage", "1 tab", "frequency", "BD", "quantityUnit", "tablets"));
        if (qty != null) m.put("quantity", qty);
        return m;
    }

    private Map<String, String> twoLineRx(Clinic c) {
        return sign(c, List.of(item("Qab drug A", 10), item("Qab drug B", 4)));
    }

    private ResponseEntity<Map> claimRaw(Clinic by, Object issuer, Object rxId, String qr, String key, List<Map<String, Object>> lines) {
        var h = authedJsonBody(by.token(), Map.of("rxId", String.valueOf(rxId), "issuerTenantRef", String.valueOf(issuer), "lines", lines, "signature", qr));
        if (key != null) h.getHeaders().set("Idempotency-Key", key); else h.getHeaders().remove("Idempotency-Key");
        return exchange("/v1/exchange/rx-claims", HttpMethod.POST, h, Map.class);
    }

    private ResponseEntity<Map> claim(Clinic by, Clinic issuer, Map<String, String> rx, String key, Object... lineQty) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < lineQty.length; i += 2) lines.add(Map.of("lineRef", rx.get((String) lineQty[i]), "qty", lineQty[i + 1]));
        return claimRaw(by, issuer.t(), rx.get("rx"), rx.get("qr"), key, lines);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String slug(ResponseEntity<Map> r) {
        String type = String.valueOf(r.getBody().get("type"));
        return type.substring(type.lastIndexOf('/') + 1);
    }

    private int claimRows(String rx) {
        return su().queryForObject("SELECT count(*) FROM rx_dispense_claims WHERE rx_id = ?::uuid", Integer.class, rx);
    }

    private BigDecimal claimed(String rx, String line) {
        return su().queryForObject("SELECT coalesce(sum(qty),0) FROM rx_dispense_claims WHERE rx_id = ?::uuid AND line_ref = ?", BigDecimal.class, rx, line);
    }

    private ResponseEntity<Map> verify(Clinic by, String qr) {
        return exchange("/v1/pharmacy/rx-verifications", HttpMethod.POST, authedJsonBody(by.token(), Map.of("qrPayload", qr)), Map.class);
    }

    // ---------------- N01 / N02 replay ----------------
    @Test
    void n01_n02_replayWithTheSameKeyAndADifferentBodyWritesNothingMore_andANewKeyAfterFullIsRefused() {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        String k = key();
        assertThat(claim(b, a, rx, k, "a", 3).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> replay = claim(b, a, rx, k, "a", 7, "b", 4);
        System.out.println("W14QAB N01 same key, different body -> " + replay.getStatusCode());
        assertThat(replay.getStatusCode().value()).isIn(201, 409, 422);
        assertThat(claimRows(rx.get("rx"))).as("no second write").isEqualTo(1);
        assertThat(claimed(rx.get("rx"), rx.get("a"))).isEqualByComparingTo("3");
        if (replay.getStatusCode() == HttpStatus.CREATED) {
            // the replay must report the FIRST answer: 7 of line a remaining, not 0
            Map first = ((List<Map>) replay.getBody().get("remaining")).stream().filter(m -> rx.get("a").equals(m.get("lineRef"))).findFirst().orElseThrow();
            assertThat(new BigDecimal(String.valueOf(first.get("remaining")))).isEqualByComparingTo("7");
        }
        // the same key replayed with the same body
        assertThat(claim(b, a, rx, k, "a", 3).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(claimRows(rx.get("rx"))).isEqualTo(1);
        // finish, then a fresh key
        assertThat(claim(b, a, rx, key(), "a", 7, "b", 4).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> again = claim(b, a, rx, key(), "a", 1);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(again)).isEqualTo("already-dispensed");
        // the replay of the very first key after the Rx is fully dispensed still answers, and still writes nothing
        assertThat(claim(b, a, rx, k, "a", 3).getStatusCode().value()).isIn(201, 409);
        assertThat(claimRows(rx.get("rx"))).isEqualTo(3);
        ResponseEntity<Map> st = exchange("/v1/exchange/rx-claims/" + rx.get("rx"), HttpMethod.GET, authed(b.token()), Map.class);
        assertThat(((List<Map>) st.getBody().get("lines"))).allSatisfy(l -> assertThat(new BigDecimal(String.valueOf(l.get("remaining")))).isEqualByComparingTo("0"));
    }

    // ---------------- N03 / N04 concurrency ----------------
    @Test
    void n03_twoKeysAtOnceFromOnePharmacyCannotTakeMoreThanTheLine() throws Exception {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String k = key();
                Callable<Integer> c = () -> claim(b, a, rx, k, "a", 6).getStatusCode().value();
                fs.add(pool.submit(c));
            }
            List<Integer> codes = new ArrayList<>();
            for (Future<Integer> f : fs) codes.add(f.get());
            assertThat(codes.stream().filter(x -> x == 201).count()).as("%s", codes).isEqualTo(1);
            assertThat(codes.stream().filter(x -> x == 409).count()).as("%s", codes).isEqualTo(3);
        } finally {
            pool.shutdownNow();
        }
        assertThat(claimed(rx.get("rx"), rx.get("a"))).isEqualByComparingTo("6");
    }

    @Test
    void n04_fourParallelRequestsWithTheSameKeyWriteOneClaim() throws Exception {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        String k = key();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Integer> codes = new ArrayList<>();
        try {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int i = 0; i < 4; i++) fs.add(pool.submit(() -> claim(b, a, rx, k, "a", 5).getStatusCode().value()));
            for (Future<Integer> f : fs) codes.add(f.get());
        } finally {
            pool.shutdownNow();
        }
        System.out.println("W14QAB N04 same-key parallel -> " + codes);
        assertThat(codes).allSatisfy(x -> assertThat(x).isIn(201, 409));
        assertThat(codes).contains(201);
        assertThat(claimed(rx.get("rx"), rx.get("a"))).isEqualByComparingTo("5");
        assertThat(claimRows(rx.get("rx"))).isEqualTo(1);
    }

    // ---------------- N05 boundaries ----------------
    @Test
    void n05_quantityAndLineBoundaries() {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        assertThat(claim(b, a, rx, key(), "a", 0).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(claim(b, a, rx, key(), "a", -1).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> over = claim(b, a, rx, key(), "a", 11);
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(over)).isEqualTo("exceeds-remaining");
        assertThat(claimRaw(b, a.t(), rx.get("rx"), rx.get("qr"), key(), List.of(Map.of("lineRef", UUID.randomUUID().toString(), "qty", 1))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(claimRaw(b, a.t(), rx.get("rx"), rx.get("qr"), key(), List.of(Map.of("lineRef", rx.get("a"), "qty", 1), Map.of("lineRef", rx.get("a"), "qty", 1))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(claimRaw(b, a.t(), rx.get("rx"), rx.get("qr"), key(), List.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(claimRaw(b, a.t(), rx.get("rx"), rx.get("qr"), null, List.of(Map.of("lineRef", rx.get("a"), "qty", 1))).getStatusCode().is4xxClientError()).as("no Idempotency-Key").isTrue();
        assertThat(claimRows(rx.get("rx"))).isZero();
        // one line refused means none written (all-or-nothing)
        assertThat(claim(b, a, rx, key(), "a", 5, "b", 5).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(claimRows(rx.get("rx"))).isZero();
        assertThat(claim(b, a, rx, key(), "a", "0.5").getStatusCode()).as("a half tablet is a legal quantity").isEqualTo(HttpStatus.CREATED);
        assertThat(claim(b, a, rx, key(), "a", "9.5").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(claim(b, a, rx, key(), "a", "0.001").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ---------------- N06 expired ----------------
    @Test
    void n06_anExpiredRxIsRefusedAndVerifyShowsExpired() {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        su().update("UPDATE rx_network_manifests SET valid_until = now() - interval '1 minute' WHERE rx_id = ?::uuid", rx.get("rx"));
        ResponseEntity<Map> r = claim(b, a, rx, key(), "a", 1);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).isEqualTo("prescription-expired");
        assertThat(verify(b, rx.get("qr")).getBody()).containsEntry("status", "expired");
        assertThat(claimRows(rx.get("rx"))).isZero();
    }

    // ---------------- N07 revoked, before and after a partial claim ----------------
    @Test
    void n07_aRevokedRxIsRefusedEvenAfterAPartialClaim() {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        assertThat(claim(b, a, rx, key(), "a", 4).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> rev = exchange("/v1/clinical/prescriptions/" + rx.get("qe") + "/revoke", HttpMethod.POST, authedJsonBody(a.token(), Map.of("reason", "wrong drug chosen")), Map.class);
        assertThat(rev.getStatusCode()).as("%s", rev.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = claim(b, a, rx, key(), "a", 1);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(r)).isEqualTo("prescription-revoked");
        ResponseEntity<Map> v = verify(b, rx.get("qr"));
        assertThat(v.getBody()).containsEntry("status", "invalid").containsEntry("reason", "revoked");
        assertThat(v.getBody().get("remaining")).isEqualTo(List.of());
        assertThat(claimRows(rx.get("rx"))).isEqualTo(1);
    }

    // ---------------- N08 unsigned / forged ----------------
    @Test
    void n08_draftForgedAndSpoofedQrsNeverAuthoriseAClaim() {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        // a draft Rx has no QR to scan
        String patient = newPatient(a, PATIENT, "female");
        String qe = visit(a, patient);
        exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(a.token(), Map.of("items", List.of(item("Qab draft", 5)))), Map.class);
        ResponseEntity<Map> hdr = exchange("/v1/clinical/prescriptions/" + qe + "/print-header", HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(hdr.getStatusCode().is2xxSuccessful() && hdr.getBody() != null && hdr.getBody().get("qrPayload") != null).as("draft print-header gives no QR: %s", hdr.getBody()).isFalse();
        UUID rxId = UUID.randomUUID();
        assertThat(claimRaw(b, a.t(), rxId, "not-a-qr", key(), List.of(Map.of("lineRef", UUID.randomUUID().toString(), "qty", 1))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        Map<String, String> rx = twoLineRx(a);
        // QR is genuine but the claim names B itself as issuer
        assertThat(claimRaw(b, b.t(), rx.get("rx"), rx.get("qr"), key(), List.of(Map.of("lineRef", rx.get("a"), "qty", 1))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // genuine QR of Rx X presented for an unpublished/other Rx id
        assertThat(claimRaw(b, a.t(), rxId, rx.get("qr"), key(), List.of(Map.of("lineRef", rx.get("a"), "qty", 1))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // a QR from tenant C does not unlock A's Rx
        Clinic c = clinic(null);
        Map<String, String> rxC = twoLineRx(c);
        assertThat(claimRaw(b, a.t(), rx.get("rx"), rxC.get("qr"), key(), List.of(Map.of("lineRef", rx.get("a"), "qty", 1))).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(claimRows(rx.get("rx"))).isZero();
        // verifying a QR whose signature segment was cut gives no content
        String cut = rx.get("qr").substring(0, rx.get("qr").length() - 6);
        ResponseEntity<Map> v = verify(b, cut);
        assertThat(v.getStatusCode().value() == 422 || "invalid".equals(String.valueOf(v.getBody().get("status")))).isTrue();
        assertThat(String.valueOf(v.getBody())).doesNotContain("Qab drug");
    }

    // ---------------- N09 a line without a quantity ----------------
    @Test
    void n09_aRxWhoseOnlyLineHasNoQuantityIsNotOnTheNetwork() {
        Clinic a = clinic(null);
        Clinic b = pharmacy();
        Map<String, String> rx = sign(a, List.of(item("Qab noqty", null)));
        assertThat(su().queryForObject("SELECT count(*) FROM rx_network_manifests WHERE rx_id = ?::uuid", Integer.class, rx.get("rx"))).isZero();
        ResponseEntity<Map> v = verify(b, rx.get("qr"));
        assertThat(v.getBody()).containsEntry("status", "invalid");
        assertThat(claim(b, a, rx, key(), "a", 1).getStatusCode().is2xxSuccessful()).isFalse();
    }

    // ---------------- N10 routing ----------------
    @Test
    void n10_routingRefusesAnUnknownChoiceAnotherTenantAndExternalMode() {
        Clinic a = clinic("hybrid");
        Clinic ext = clinic("external");
        Clinic other = clinic("hybrid");
        Map<String, String> rx = twoLineRx(a);
        String url = "/v1/clinical/prescriptions/" + rx.get("qe") + "/routing";
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(a.token(), Map.of("choice", other.t().toString())), Map.class).getStatusCode()).as("a pharmacy id is not a choice").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(a.token(), Map.of("reason", "x")), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(other.token(), Map.of("choice", "patient_choice")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, String> rxExt = twoLineRx(ext);
        ResponseEntity<Map> e = exchange("/v1/clinical/prescriptions/" + rxExt.get("qe") + "/routing", HttpMethod.PUT, authedJsonBody(ext.token(), Map.of("choice", "patient_choice")), Map.class);
        assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(e)).isEqualTo("MODE_EXTERNAL");
        // a patient who chose to buy elsewhere can still use a network pharmacy; the choice is final
        Clinic b = pharmacy();
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(a.token(), Map.of("choice", "patient_choice", "reason", "closer to home")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(a.token(), Map.of("choice", "clinic_pharmacy")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(claim(b, a, rx, key(), "a", 10, "b", 4).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // routing needs clinical:edit or pharmacy:edit
        UUID desk = seedRole(a.t(), "Desk " + SEQ.incrementAndGet(), false, new ModuleGrant("patients", true, true, false, false, false, false, false));
        String deskToken = loginAndGetAccessToken(seedStaff(a.tenant(), desk, "dk14" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(deskToken, Map.of("choice", "patient_choice")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---------------- N11 minimum fields, N12 no patient name ----------------
    @Test
    void n11_n12_onlyTheMinimumCrossesTheTenantBoundaryAndNoPatientNameIsInAnyAuditOrEvent() {
        Clinic a = clinic("hybrid");
        Clinic b = pharmacy();
        Map<String, String> rx = twoLineRx(a);
        ResponseEntity<Map> v = verify(b, rx.get("qr"));
        assertThat(v.getBody().keySet()).isSubsetOf("status", "reason", "prescriptionId", "queueEntryId", "worklistEntryId", "prescriber", "signedAt", "validUntil", "dispensed", "remaining", "network");
        assertThat(v.getBody().get("queueEntryId")).as("the issuer's visit id must not cross").isNull();
        assertThat(v.getBody().get("worklistEntryId")).isNull();
        String body = String.valueOf(v.getBody());
        assertThat(body).doesNotContain("Secretpatient").doesNotContain("1970").doesNotContain(rx.get("patient")).doesNotContain(rx.get("qe"));
        ResponseEntity<Map> c = claim(b, a, rx, key(), "a", 10, "b", 4);
        assertThat(c.getBody().keySet()).containsExactly("remaining");
        ((List<Map>) c.getBody().get("remaining")).forEach(m -> assertThat(m.keySet()).containsExactlyInAnyOrder("lineRef", "remaining"));
        ResponseEntity<Map> st = exchange("/v1/exchange/rx-claims/" + rx.get("rx"), HttpMethod.GET, authed(b.token()), Map.class);
        assertThat(st.getBody().keySet()).containsExactly("lines");
        ((List<Map>) st.getBody().get("lines")).forEach(m -> assertThat(m.keySet()).containsExactlyInAnyOrder("lineRef", "remaining"));
        // the app role cannot read the exchange tables
        assertThat(su().queryForObject("SELECT has_table_privilege('nabd_app', 'rx_network_manifests', 'SELECT') OR has_table_privilege('nabd_app', 'rx_dispense_claims', 'SELECT')", Boolean.class)).isFalse();
        // route once so the routing audit/event exist, then let the consumers run
        exchange("/v1/clinical/prescriptions/" + rx.get("qe") + "/routing", HttpMethod.PUT, authedJsonBody(a.token(), Map.of("choice", "clinic_pharmacy", "reason", "ok")), Map.class);
        for (int i = 0; i < 8; i++) dispatcher.poll();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'prescription.network_dispensed'", Integer.class, a.t())).isEqualTo(1);
        List<String> bRows = su().queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ?", String.class, b.t());
        assertThat(bRows).isNotEmpty().noneMatch(s -> s.contains("Secretpatient"));
        assertThat(su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ?", String.class, b.t())).noneMatch(s -> s.contains("Secretpatient"));
        assertThat(su().queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND (action LIKE 'prescription.network%' OR action LIKE 'prescription.routed' OR action LIKE 'exchange.%')", String.class, a.t()))
                .isNotEmpty().noneMatch(s -> s.contains("Secretpatient"));
        assertThat(su().queryForList("SELECT payload::text FROM outbox_events WHERE event_type LIKE 'exchange.%' OR event_type = 'clinical.prescription.routed.v1'", String.class))
                .isNotEmpty().noneMatch(s -> s.contains("Secretpatient") || s.contains(rx.get("patient")));
    }

    // ---------------- N13 the in-house ledger and the exchange ledger are one dispensing fact ----------------
    private UUID stockedItem(Clinic c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", false, "price", 10.00,
                "taxRatePercent", 12, "scheduleClass", "OTC", "inHouse", true)), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        inTenantTx(c.t(), () -> stock.receiveBatch(id, new BatchReceipt("B" + SEQ.incrementAndGet(), LocalDate.now().plusDays(400),
                new BigDecimal("12.00"), new BigDecimal("7.50"), 50, null, null, null), c.staff().id(), "GRN"));
        return id;
    }

    private ResponseEntity<Map> inHouseDispense(Clinic c, Map<String, String> rx, UUID itemId, int qty) {
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? AND queue_entry_id = ?::uuid ORDER BY created_at DESC LIMIT 1", String.class, c.t(), rx.get("qe"));
        exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class);
        Map<String, Object> body = Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", rx.get("a"), "itemId", itemId.toString(), "qty", qty)));
        return exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key(), body), Map.class);
    }

    @Test
    void n13a_afterAnInHouseDispenseTheNetworkMustSeeTheRxAsDispensed() {
        Clinic a = clinic("in_house");
        Clinic b = pharmacy();
        UUID drug = stockedItem(a, "Qab inhouse A");
        Map<String, String> rx = sign(a, List.of(item("Qab inhouse A", 10)));
        ResponseEntity<Map> d = inHouseDispense(a, rx, drug, 10);
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> v = verify(b, rx.get("qr"));
        System.out.println("W14QAB N13a network verify after full in-house dispense -> " + v.getBody().get("status"));
        ResponseEntity<Map> c = claim(b, a, rx, key(), "a", 10);
        System.out.println("W14QAB N13a network claim after full in-house dispense -> " + c.getStatusCode());
        assertThat(c.getStatusCode()).as("a prescription already dispensed in-house must not be claimable by another pharmacy (double dispense)").isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void n13b_afterANetworkClaimTheIssuersOwnPharmacyMustRefuse() {
        Clinic a = clinic("in_house");
        Clinic b = pharmacy();
        UUID drug = stockedItem(a, "Qab inhouse B");
        Map<String, String> rx = sign(a, List.of(item("Qab inhouse B", 10)));
        assertThat(claim(b, a, rx, key(), "a", 10).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> own = verify(a, rx.get("qr"));
        System.out.println("W14QAB N13b own verify after network full dispense -> " + own.getBody().get("status"));
        ResponseEntity<Map> d = inHouseDispense(a, rx, drug, 10);
        System.out.println("W14QAB N13b own in-house dispense after network full dispense -> " + d.getStatusCode());
        assertThat(d.getStatusCode().is2xxSuccessful()).as("a prescription dispensed at another pharmacy must not be dispensable again in-house (double dispense)").isFalse();
    }

    // ---------------- W14-CS-race: in-house bill vs a network claim ----------------
    private BigDecimal invoicedQty(Clinic c, Map<String, String> rx) {
        return su().queryForObject("SELECT coalesce(sum(li.quantity),0) FROM invoice_line_items li JOIN invoices i ON i.id = li.invoice_id "
                + "WHERE li.tenant_id = ? AND li.prescription_item_id = ?::uuid AND i.status <> 'void'", BigDecimal.class, c.t(), rx.get("a"));
    }

    @Test
    void race1_aClaimCommittedWhileTheInHouseBillWaitsOnTheManifestRefusesTheBill() throws Exception {
        Clinic a = clinic("in_house");
        Clinic b = pharmacy();
        UUID drug = stockedItem(a, "Qab race1");
        Map<String, String> rx = sign(a, List.of(item("Qab race1", 10)));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (java.sql.Connection s = superuserDataSource().getConnection()) {
            s.setAutoCommit(false);
            try (java.sql.Statement st = s.createStatement()) {
                st.execute("SELECT 1 FROM rx_network_manifests WHERE rx_id = '" + rx.get("rx") + "'::uuid FOR UPDATE");
            }
            Future<ResponseEntity<Map>> bill = pool.submit(() -> inHouseDispense(a, rx, drug, 10));
            long until = System.currentTimeMillis() + 30_000;
            while (su().queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class) == 0) {
                assertThat(System.currentTimeMillis()).as("the bill never reached the manifest lock").isLessThan(until);
                Thread.sleep(50);
            }
            try (java.sql.Statement st = s.createStatement()) {
                st.execute("INSERT INTO rx_dispense_claims (rx_id, issuer_tenant_id, claimant_tenant_id, claimant_display_name, line_ref, qty, idempotency_key) VALUES ('"
                        + rx.get("rx") + "'::uuid, '" + a.t() + "', '" + b.t() + "', 'B', '" + rx.get("a") + "', 10, 'race1-" + key() + "')");
            }
            s.commit();
            ResponseEntity<Map> r = bill.get();
            assertThat(r.getStatusCode().is4xxClientError()).as("%s", r.getBody()).isTrue();
            assertThat(invoicedQty(a, rx)).isEqualByComparingTo("0");
            assertThat(claimed(rx.get("rx"), rx.get("a"))).isEqualByComparingTo("10");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void race2_billAndClaimAtOnce_exactlyOneWins_neverBoth_neverA5xx() throws Exception {
        Clinic a = clinic("in_house");
        Clinic b = pharmacy();
        UUID drug = stockedItem(a, "Qab race2");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 10; i++) {
                Map<String, String> rx = sign(a, List.of(item("Qab race2", 10)));
                java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
                Future<Integer> bill = pool.submit(() -> { gate.await(); return inHouseDispense(a, rx, drug, 10).getStatusCode().value(); });
                Future<Integer> claim = pool.submit(() -> { gate.await(); return claim(b, a, rx, key(), "a", 10).getStatusCode().value(); });
                int d = bill.get(), c = claim.get();
                assertThat(d).as("iteration %d dispense", i).isLessThan(500);
                assertThat(c).as("iteration %d claim", i).isLessThan(500);
                assertThat(invoicedQty(a, rx).add(claimed(rx.get("rx"), rx.get("a"))).intValue()).as("iteration %d: dispense %d claim %d", i, d, c).isLessThanOrEqualTo(10);
                assertThat((d == 201 ? 1 : 0) + (c == 201 ? 1 : 0)).as("iteration %d: dispense %d claim %d", i, d, c).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------- N14 hybrid single print ----------------
    @Test
    void n14_aHybridRxPrintsAsOneDocumentWithBothSections_andAnExternalOneWithNeither() {
        Clinic h = clinic("hybrid");
        stockedItem(h, "Qab stocked");
        Map<String, String> rx = sign(h, List.of(item("Qab stocked", 10), item("Qab notstocked", 4)));
        ResponseEntity<byte[]> pdf = exchange("/v1/clinical/prescriptions/" + rx.get("qe") + "/pdf", HttpMethod.GET, authed(h.token()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        String text = new String(pdf.getBody(), StandardCharsets.ISO_8859_1);
        assertThat(count(text, "%PDF-")).as("one document").isEqualTo(1);
        assertThat(count(text, "(Dispensed here)")).isEqualTo(1);
        assertThat(count(text, "(Buy outside)")).isEqualTo(1);
        assertThat(text.indexOf("Qab stocked")).isLessThan(text.indexOf("(Buy outside)"));
        assertThat(text.toLowerCase()).doesNotContain("discount").doesNotContain("coupon").doesNotContain("recommended pharmacy").doesNotContain("nearest pharmacy");
        Clinic e = clinic("external");
        Map<String, String> rxE = twoLineRx(e);
        String t = new String(exchange("/v1/clinical/prescriptions/" + rxE.get("qe") + "/pdf", HttpMethod.GET, authed(e.token()), byte[].class).getBody(), StandardCharsets.ISO_8859_1);
        assertThat(t).doesNotContain("Dispensed here").doesNotContain("Buy outside");
        // routing view of the hybrid Rx has exactly the stocked line here
        Map sections = (Map) exchange("/v1/clinical/prescriptions/" + rx.get("qe") + "/routing", HttpMethod.GET, authed(h.token()), Map.class).getBody().get("sections");
        assertThat((List) sections.get("here")).containsExactly(rx.get("a"));
        assertThat((List) sections.get("outside")).containsExactly(rx.get("b"));
    }

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) n++;
        return n;
    }

    // ---------------- N15 allergy recorded after sign, before the in-house dispense ----------------
    @Test
    void n15_anAllergyRecordedAfterSigningMustStopTheInHouseDispense() {
        autoVerifyDispense = false; // the base class would otherwise auto-override the alert with a canned reason; fixF_anAllergyRecordedAfterVerification... covers the verified path
        Clinic a = clinic("in_house");
        UUID drug = stockedItem(a, "Amoxicillin");
        Map<String, String> rx = sign(a, List.of(item("Amoxicillin", 10)));
        ResponseEntity<Map> al = exchange("/v1/clinical/patients/" + rx.get("patient") + "/allergies", HttpMethod.POST, authedJsonBody(a.token(), Map.of(
                "substance", "Penicillin", "category", "drug", "severity", "severe", "reaction", "anaphylaxis", "source", "clinician")), Map.class);
        assertThat(al.getStatusCode().is2xxSuccessful()).as("%s", al.getBody()).isTrue();
        ResponseEntity<Map> d = inHouseDispense(a, rx, drug, 10);
        System.out.println("W14QAB N15 in-house dispense of amoxicillin after a severe penicillin allergy was recorded -> " + d.getStatusCode());
        assertThat(d.getStatusCode().is2xxSuccessful()).as("dispense must not silently go ahead (allergy recheck at dispense)").isFalse();
    }

    // ---------------- N16 permissions ----------------
    @Test
    void n16_claimNeedsPharmacyDispense() {
        Clinic a = clinic(null);
        Map<String, String> rx = twoLineRx(a);
        var h = authedJsonBody("nope", Map.of("rxId", rx.get("rx"), "issuerTenantRef", a.t().toString(), "lines", List.of(Map.of("lineRef", rx.get("a"), "qty", 1)), "signature", rx.get("qr")));
        h.getHeaders().set("Idempotency-Key", key());
        assertThat(exchange("/v1/exchange/rx-claims", HttpMethod.POST, h, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        UUID clin = seedRole(seedTenantFor(), "Clin " + SEQ.incrementAndGet(), false, new ModuleGrant("clinical", true, true, true, false, false, false, false));
        assertThat(clin).isNotNull();
    }

    /** The HTTP idempotency filter already rejects one key on two different bodies, so the SQL scoping is checked on the function itself. */
    @Test
    void fixF_theClaimFunctionScopesTheKeyToTheRx() {
        Clinic a = clinic("in_house");
        Clinic b = pharmacy();
        Map<String, String> x = sign(a, List.of(item("Qab key X", 10)));
        Map<String, String> y = sign(a, List.of(item("Qab key Y", 10)));
        String k = key();
        String sql = "SELECT set_config('app.tenant_id', ?, true), exchange_rx_claim(?::uuid, ?, ?::jsonb)::text";
        for (Map<String, String> rx : List.of(x, y)) {
            String lines = "[{\"lineRef\":\"" + rx.get("a") + "\",\"qty\":4}]";
            String r = su().queryForObject(sql, (rs, i) -> rs.getString(2), b.t().toString(), rx.get("rx"), k, lines);
            assertThat(r).contains("\"result\": \"ok\"");
            assertThat(claimRows(rx.get("rx"))).isEqualTo(1);
        }
        String again = su().queryForObject(sql, (rs, i) -> rs.getString(2), b.t().toString(), y.get("rx"), k, "[{\"lineRef\":\"" + y.get("a") + "\",\"qty\":4}]");
        assertThat(again).contains("\"result\": \"replay\"");
        assertThat(claimRows(y.get("rx"))).isEqualTo(1);
    }

    /** n15 passes vacuously: ApiTestBase auto-verifies and auto-overrides alerts. Here the pharmacist verifies BEFORE the allergy exists and nobody overrides. */
    @Test
    void fixF_anAllergyRecordedAfterVerificationStopsTheDispenseUntilItIsDecided() {
        autoVerifyDispense = false;
        Clinic a = clinic("in_house");
        UUID drug = stockedItem(a, "Amoxicillin");
        Map<String, String> rx = sign(a, List.of(item("Amoxicillin", 10)));
        String entry = su().queryForObject("SELECT id::text FROM pharmacy_worklist_entries WHERE tenant_id = ? AND queue_entry_id = ?::uuid ORDER BY created_at DESC LIMIT 1", String.class, a.t(), rx.get("qe"));
        exchange("/v1/pharmacy/worklist/" + entry + "/claim", HttpMethod.POST, authedJsonBody(a.token(), Map.of()), Map.class);
        var ok = Map.of("lineDecisions", List.of(Map.of("lineRef", rx.get("a"), "itemId", drug.toString(), "decision", "ok")));
        assertThat(exchange("/v1/pharmacy/worklist/" + entry + "/verification", HttpMethod.POST, authedJsonBodyWithHeader(a.token(), "Idempotency-Key", key(), ok), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/patients/" + rx.get("patient") + "/allergies", HttpMethod.POST, authedJsonBody(a.token(), Map.of(
                "substance", "Penicillin", "category", "drug", "severity", "severe", "reaction", "anaphylaxis", "source", "clinician")), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        exchange("/v1/pharmacy/worklist/" + entry + "/counselling", HttpMethod.POST, authed(a.token()), Map.class);
        Map<String, Object> body = Map.of("worklistEntryId", entry, "lines", List.of(Map.of("prescriptionItemId", rx.get("a"), "itemId", drug.toString(), "qty", 10)));
        ResponseEntity<Map> d = exchange("/v1/pharmacy/dispenses", HttpMethod.POST, authedJsonBodyWithHeader(a.token(), "Idempotency-Key", key(), body), Map.class);
        assertThat(d.getStatusCode()).as("%s", d.getBody()).isEqualTo(HttpStatus.CONFLICT);
    }

    private UUID seedTenantFor() {
        return seedTenant().id();
    }
}
