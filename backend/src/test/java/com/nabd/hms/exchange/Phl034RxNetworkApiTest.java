package com.nabd.hms.exchange;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PHL-034: a pharmacy of one clinic verifies and dispenses an e-Rx issued by another, through the exchange only. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Phl034RxNetworkApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private static final String PATIENT = "Zed Networkpatient";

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

    private Clinic clinic(String region) {
        SeededTenant tenant = seedTenant();
        if (!"IN".equals(region)) su().execute("SET session_replication_role = replica; UPDATE tenants SET region_code = '" + region + "' WHERE id = '" + tenant.id() + "'; SET session_replication_role = origin");
        su().update("UPDATE tenants SET name = ? WHERE id = ?", "Clinic " + tenant.slug(), tenant.id());
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "p34" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        return new Clinic(tenant, staff, loginAndGetAccessToken(staff));
    }

    private Clinic pharmacy(String region) {
        SeededTenant tenant = seedTenant();
        if (!"IN".equals(region)) su().execute("SET session_replication_role = replica; UPDATE tenants SET region_code = '" + region + "' WHERE id = '" + tenant.id() + "'; SET session_replication_role = origin");
        su().update("UPDATE tenants SET name = ? WHERE id = ?", "Pharmacy " + tenant.slug(), tenant.id());
        UUID role = seedRole(tenant.id(), "Pharmacist " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, true, false, false, false, false));
        SeededStaff staff = seedStaff(tenant, role, "ph34" + SEQ.incrementAndGet() + "@q.com", phone(), false);
        return new Clinic(tenant, staff, loginAndGetAccessToken(staff));
    }

    /** Signs a 2-line Rx in the clinic; returns {qe, qr, prescriptionId, item1, item2}. */
    private Map<String, String> signedRx(Clinic c) {
        ResponseEntity<Map> created = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", PATIENT, "phone", phone(),
                "dob", java.time.LocalDate.of(1970, 1, 1).plusDays(SEQ.incrementAndGet() % 10000).toString(), // distinct dob: same name+dob is refused as a duplicate
                "gender", "female")), Map.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as("%s", created.getBody()).isTrue();
        String patient = (String) created.getBody().get("id");
        ResponseEntity<Map> checkIn = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patient, "doctorId", c.staff().id().toString())), Map.class);
        assertThat(checkIn.getStatusCode().is2xxSuccessful()).as("%s", checkIn.getBody()).isTrue();
        String qe = (String) checkIn.getBody().get("id");
        List<Map<String, Object>> items = List.of(
                Map.of("drugName", "Net drug A", "dosage", "1 tab", "frequency", "BD", "quantity", 10, "quantityUnit", "tablets"),
                Map.of("drugName", "Net drug B", "dosage", "1 tab", "frequency", "BD", "quantity", 4, "quantityUnit", "tablets"));
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", items)), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> header = exchange("/v1/clinical/prescriptions/" + qe + "/print-header", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(header.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> its = (List<Map<String, Object>>) saved.getBody().get("items");
        return Map.of("qe", qe, "qr", (String) header.getBody().get("qrPayload"), "rx", (String) header.getBody().get("prescriptionId"),
                "a", (String) its.get(0).get("id"), "b", (String) its.get(1).get("id"));
    }

    private ResponseEntity<Map> claim(Clinic by, Clinic issuer, Map<String, String> rx, String key, Object... lineQty) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < lineQty.length; i += 2) lines.add(Map.of("lineRef", rx.get((String) lineQty[i]), "qty", lineQty[i + 1]));
        var h = authedJsonBody(by.token(), Map.of("rxId", rx.get("rx"), "issuerTenantRef", issuer.t().toString(), "lines", lines, "signature", rx.get("qr")));
        h.getHeaders().set("Idempotency-Key", key);
        return exchange("/v1/exchange/rx-claims", HttpMethod.POST, h, Map.class);
    }

    private static final Map<String, String> KEYS = new java.util.concurrent.ConcurrentHashMap<>();

    /** The Idempotency-Key header must be a UUID; the same label gives the same key within a test. */
    private static String key(String label) {
        return KEYS.computeIfAbsent(label + "|" + Thread.currentThread().getName().hashCode(), k -> UUID.randomUUID().toString());
    }

    private static String slug(ResponseEntity<Map> r) {
        String type = String.valueOf(r.getBody().get("type"));
        return type.substring(type.lastIndexOf('/') + 1);
    }

    // ---------------- AC1: B verifies A's QR; content comes from the exchange; no patient name ----------------

    @Test
    void anotherClinicsQrVerifiesAtThePharmacyWithoutAnyPatientData() {
        Clinic a = clinic("IN");
        Clinic b = pharmacy("IN");
        Map<String, String> rx = signedRx(a);
        ResponseEntity<Map> v = exchange("/v1/pharmacy/rx-verifications", HttpMethod.POST, authedJsonBody(b.token(), Map.of("qrPayload", rx.get("qr"))), Map.class);
        assertThat(v.getStatusCode()).as("%s", v.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = v.getBody();
        assertThat(body).containsEntry("status", "valid");
        Map<String, Object> net = (Map<String, Object>) body.get("network");
        assertThat(net).containsEntry("issuerTenantRef", a.t().toString());
        assertThat(String.valueOf(net.get("issuerClinic"))).startsWith("Clinic ");
        assertThat((Map<String, Object>) body.get("prescriber")).containsKey("regNo");
        assertThat((List<?>) body.get("remaining")).hasSize(2);
        assertThat(body.toString()).doesNotContain("Networkpatient");
        assertThat(su().queryForObject("SELECT count(*) FROM rx_network_manifests WHERE rx_id = ?::uuid", Integer.class, rx.get("rx"))).isEqualTo(1);
    }

    // ---------------- AC2/AC5: full dispense recorded; issuer sees "dispensed at"; audited on both sides ----------------

    @Test
    void aFullClaimIsRecordedAuditedOnBothSidesAndShownToTheIssuer() {
        Clinic a = clinic("IN");
        Clinic b = pharmacy("IN");
        Map<String, String> rx = signedRx(a);
        ResponseEntity<Map> r = claim(b, a, rx, key("full-1"), "a", 10, "b", 4);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat((List<Map<String, Object>>) r.getBody().get("remaining")).allSatisfy(l -> assertThat(((Number) l.get("remaining")).doubleValue()).isZero());

        for (int i = 0; i < 6; i++) dispatcher.poll();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'exchange.rx_claimed'", Integer.class, b.t())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'prescription.network_dispensed'", Integer.class, a.t())).isEqualTo(1);
        // no patient name in either audit row, nor in the event payload
        assertThat(su().queryForList("SELECT (coalesce(before::text, '') || coalesce(after::text, '')) FROM audit_log WHERE action IN ('exchange.rx_claimed','prescription.network_dispensed') AND tenant_id IN (?,?)", String.class, a.t(), b.t()))
                .noneMatch(s -> s.contains("Networkpatient"));
        assertThat(su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'exchange.rx.dispense_claimed.v1'", String.class, a.t()))
                .isNotEmpty().noneMatch(s -> s.contains("Networkpatient"));

        // the issuer's doctor sees "dispensed at <pharmacy>"
        ResponseEntity<Map> routing = exchange("/v1/clinical/prescriptions/" + rx.get("qe") + "/routing", HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(routing.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> nd = (List<Map<String, Object>>) routing.getBody().get("networkDispensed");
        assertThat(nd).hasSize(1);
        assertThat((String) nd.get(0).get("pharmacy")).startsWith("Pharmacy ");

        // idempotent replay: same key, same answer, no second claim
        ResponseEntity<Map> again = claim(b, a, rx, key("full-1"), "a", 10, "b", 4);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT count(*) FROM rx_dispense_claims WHERE rx_id = ?::uuid", Integer.class, rx.get("rx"))).isEqualTo(2);
    }

    // ---------------- AC3: a second pharmacy cannot dispense again ----------------

    @Test
    void aSecondPharmacyIsToldAlreadyDispensedAndCannotClaim() {
        Clinic a = clinic("IN");
        Clinic b = pharmacy("IN");
        Clinic c = pharmacy("IN");
        Map<String, String> rx = signedRx(a);
        assertThat(claim(b, a, rx, key("b"), "a", 10, "b", 4).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> v = exchange("/v1/pharmacy/rx-verifications", HttpMethod.POST, authedJsonBody(c.token(), Map.of("qrPayload", rx.get("qr"))), Map.class);
        assertThat(v.getBody()).containsEntry("status", "dispensed");
        ResponseEntity<Map> second = claim(c, a, rx, key("c"), "a", 1);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(second)).isEqualTo("already-dispensed");
        assertThat(exchange("/v1/exchange/rx-claims/" + rx.get("rx"), HttpMethod.GET, authed(c.token()), Map.class).getBody().toString()).contains("0");
    }

    @Test
    void twoPharmaciesClaimingAtOnceOnlyOneWins() throws Exception {
        Clinic a = clinic("IN");
        Clinic b = pharmacy("IN");
        Clinic c = pharmacy("IN");
        Map<String, String> rx = signedRx(a);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<HttpStatus> byB = () -> (HttpStatus) claim(b, a, rx, key("race-b"), "a", 10, "b", 4).getStatusCode();
            Callable<HttpStatus> byC = () -> (HttpStatus) claim(c, a, rx, key("race-c"), "a", 10, "b", 4).getStatusCode();
            Future<HttpStatus> fb = pool.submit(byB);
            Future<HttpStatus> fc = pool.submit(byC);
            assertThat(List.of(fb.get(), fc.get())).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
        } finally {
            pool.shutdownNow();
        }
        assertThat(su().queryForObject("SELECT count(DISTINCT claimant_tenant_id) FROM rx_dispense_claims WHERE rx_id = ?::uuid", Integer.class, rx.get("rx"))).isEqualTo(1);
    }

    // ---------------- AC4: cross-region is refused ----------------

    @Test
    void aCrossRegionClaimIsRefusedAndVerifyTreatsItAsPaper() {
        Clinic a = clinic("IN");
        Clinic ksa = pharmacy("SA");
        Map<String, String> rx = signedRx(a);
        ResponseEntity<Map> r = claim(ksa, a, rx, key("xr"), "a", 1);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(slug(r)).isEqualTo("cross-region");
        ResponseEntity<Map> v = exchange("/v1/pharmacy/rx-verifications", HttpMethod.POST, authedJsonBody(ksa.token(), Map.of("qrPayload", rx.get("qr"))), Map.class);
        assertThat(v.getBody()).containsEntry("status", "invalid").containsEntry("reason", "cross-region");
        assertThat(v.getBody().get("remaining")).isEqualTo(List.of());
        assertThat(exchange("/v1/exchange/rx-claims/" + rx.get("rx"), HttpMethod.GET, authed(ksa.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su().queryForObject("SELECT count(*) FROM rx_dispense_claims WHERE rx_id = ?::uuid", Integer.class, rx.get("rx"))).isZero();
    }

    // ---------------- signature, permission, partial, own tenant ----------------

    @Test
    void invalidSignatureAndMissingPermissionAreRefusedAndPartialClaimsLeaveTheRest() {
        Clinic a = clinic("IN");
        Clinic b = pharmacy("IN");
        Map<String, String> rx = signedRx(a);
        String[] f = rx.get("qr").split("\\.", -1);
        f[3] = Long.toString(Long.parseLong(f[3]) + 86_400);
        ResponseEntity<Map> bad = claim(b, a, new java.util.HashMap<>(rx) {{ put("qr", String.join(".", f)); }}, key("bad"), "a", 1);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(slug(bad)).isEqualTo("signature-invalid");
        // a QR for another Rx does not authorise this one
        Map<String, String> other = signedRx(a);
        assertThat(claim(b, a, new java.util.HashMap<>(rx) {{ put("qr", other.get("qr")); }}, key("swap"), "a", 1).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);

        UUID desk = seedRole(b.t(), "Desk " + SEQ.incrementAndGet(), false, new ModuleGrant("patients", true, true, false, false, false, false, false));
        Clinic nobody = new Clinic(b.tenant(), b.staff(), loginAndGetAccessToken(seedStaff(b.tenant(), desk, "d34" + SEQ.incrementAndGet() + "@q.com", phone(), false)));
        assertThat(claim(nobody, a, rx, key("perm"), "a", 1).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<Map> part = claim(b, a, rx, key("part"), "a", 6);
        assertThat(part.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> status = exchange("/v1/exchange/rx-claims/" + rx.get("rx"), HttpMethod.GET, authed(b.token()), Map.class);
        assertThat(status.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status.getBody().toString()).contains("4");
        ResponseEntity<Map> over = claim(b, a, rx, key("over"), "a", 5);
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(slug(over)).isEqualTo("exceeds-remaining");
        assertThat(exchange("/v1/exchange/rx-claims/" + UUID.randomUUID(), HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // the issuing clinic itself uses its own worklist, not the network
        assertThat(claim(a, a, rx, key("own"), "a", 1).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---------------- contract: no PHI in the manifest ----------------

    @Test
    void theNetworkManifestHoldsNoPatientData() {
        Clinic a = clinic("IN");
        Map<String, String> rx = signedRx(a);
        List<String> cols = su().queryForList("SELECT column_name FROM information_schema.columns WHERE table_name IN ('rx_network_manifests','rx_dispense_claims')", String.class);
        assertThat(cols).noneMatch(n -> n.contains("patient") || n.contains("phone") || n.contains("dob") || n.contains("national"));
        assertThat(su().queryForObject("SELECT (m.*)::text FROM rx_network_manifests m WHERE rx_id = ?::uuid", String.class, rx.get("rx"))).doesNotContain("Networkpatient");
    }
}
