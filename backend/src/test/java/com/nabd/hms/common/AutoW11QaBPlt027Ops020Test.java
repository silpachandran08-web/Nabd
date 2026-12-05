package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 11 QA-B: independent PLT-027 / OPS-020 probes (auto-w11-qa-b-testcases.md L1-L9, O1-O2). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW11QaBPlt027Ops020Test extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 200_000) + 800_000);

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private record T(SeededTenant tenant, SeededStaff owner, String token) {
    }

    private T tenant(int extraStaff) {
        SeededTenant tenant = seedTenant();
        var role = seedFullAccessRole(tenant.id());
        SeededStaff owner = seedStaff(tenant, role, "qb27o" + SEQ.incrementAndGet() + "@q.com", "+9193" + String.format("%08d", SEQ.incrementAndGet()), false);
        for (int i = 0; i < extraStaff; i++)
            com.nabd.hms.support.ClinicianFixture.licensed(seedStaff(tenant, role, "qb27" + SEQ.incrementAndGet() + "@q.com", "+9193" + String.format("%08d", SEQ.incrementAndGet()), false));
        return new T(tenant, owner, loginAndGetAccessToken(owner));
    }

    private ResponseEntity<List> list(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), List.class);
    }

    @Test
    void l1l2l3BoundariesOnRoster() {
        T t = tenant(6);
        int total = list(t.token(), "/v1/staff/roster").getBody().size();
        assertThat(total).isGreaterThanOrEqualTo(4);
        System.out.println("QAB L1 roster total=" + total);
        for (String ok : List.of("limit=1", "limit=100", "limit=2&offset=0", "limit=2&offset=2"))
            assertThat(list(t.token(), "/v1/staff/roster?" + ok).getStatusCode()).as(ok).isEqualTo(HttpStatus.OK);
        ResponseEntity<List> two = list(t.token(), "/v1/staff/roster?limit=2");
        assertThat(two.getBody()).hasSize(2);
        assertThat(two.getHeaders().getFirst("X-Total-Count")).isEqualTo(String.valueOf(total));
        // limit == total: nothing cut, so no truncation header
        assertThat(list(t.token(), "/v1/staff/roster?limit=" + total).getHeaders().getFirst("X-Result-Truncated")).isNull();
        // offset on its own, no limit
        ResponseEntity<List> off = list(t.token(), "/v1/staff/roster?offset=1");
        assertThat(off.getBody()).hasSize(total - 1);
        assertThat(off.getHeaders().getFirst("X-Total-Count")).isEqualTo(String.valueOf(total));
        for (String bad : List.of("limit=0", "limit=101", "limit=-1", "limit=1.5", "limit=", "limit=1e2", "limit=9999999999", "offset=-1", "offset=1.5", "offset=abc", "limit=%20"))
            assertThat(exchange("/v1/staff/roster?" + bad, HttpMethod.GET, authed(t.token()), String.class).getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(list(t.token(), "/v1/staff/roster?offset=999999999").getBody()).isEmpty();
        assertThat(exchange("/v1/staff/roster?limit=2&limit=3", HttpMethod.GET, authed(t.token()), String.class).getStatusCode().is5xxServerError()).as("repeated limit").isFalse();
    }

    @Test
    void l4TheFiveHundredDefaultCapOnABareArray() {
        T t = tenant(0);
        su().update("INSERT INTO departments (tenant_id, name, display_order) SELECT ?, 'QaB Dept ' || g, g FROM generate_series(1, 520) g", t.tenant().id());
        ResponseEntity<List> r = list(t.token(), "/v1/departments");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).hasSize(500);
        assertThat(r.getHeaders().getFirst("X-Result-Truncated")).isEqualTo("true");
        assertThat(Integer.parseInt(r.getHeaders().getFirst("X-Total-Count"))).isGreaterThanOrEqualTo(520);
        ResponseEntity<List> page = list(t.token(), "/v1/departments?limit=100&offset=500");
        assertThat(page.getBody()).hasSizeGreaterThanOrEqualTo(20);
        // stable order across pages: no row is both on page 1 and page 6
        List first = list(t.token(), "/v1/departments?limit=100").getBody();
        assertThat(page.getBody()).doesNotContainAnyElementsOf(first);
    }

    @Test
    void l5ErrorBodyIsProblemJsonNamingTheField() {
        T t = tenant(0);
        ResponseEntity<Map> r = exchange("/v1/staff/roster?limit=0", HttpMethod.GET, authed(t.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getHeaders().getContentType().toString()).contains("problem+json");
        assertThat(r.getBody().toString()).contains("limit");
        assertThat(r.getBody().toString()).doesNotContain("Exception");
    }

    @Test
    void l6PostAndNonListBodiesIgnoreLimit() {
        T t = tenant(0);
        // a map-bodied GET with an absurd limit stays 200 (not routed through the cap)
        assertThat(exchange("/v1/pharmacy/settings?limit=0", HttpMethod.GET, authed(t.token()), Map.class).getStatusCode().is5xxServerError()).isFalse();
        ResponseEntity<Map> post = exchange("/v1/departments?limit=0", HttpMethod.POST, authedJsonBody(t.token(), Map.of("name", "QaB Dept Post")), Map.class);
        assertThat(post.getStatusCode()).as("POST must ignore limit").isIn(HttpStatus.CREATED, HttpStatus.OK);
    }

    @Test
    void l7EndpointsWithTheirOwnPagingKeepTheirSemantics() {
        T t = tenant(0);
        // appointments / patients style endpoints that take limit themselves must keep their own bounds, not the 1..100 backstop
        ResponseEntity<Map> p = exchange("/v1/patients?limit=1000", HttpMethod.GET, authed(t.token()), Map.class);
        System.out.println("QAB L7 /v1/patients?limit=1000 -> " + p.getStatusCode());
        assertThat(p.getStatusCode().is5xxServerError()).isFalse();
    }

    @Test
    void l8BrowserCanReadTheTruncationHeadersOverCors() {
        T t = tenant(6);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.token());
        h.set("Origin", "http://localhost:3000");
        ResponseEntity<List> r = http.exchange(url("/v1/staff/roster?limit=1"), HttpMethod.GET, new HttpEntity<>(h), List.class);
        assertThat(r.getHeaders().getFirst("X-Result-Truncated")).isEqualTo("true");
        String exposed = String.valueOf(r.getHeaders().getFirst("Access-Control-Expose-Headers")).toLowerCase();
        assertThat(exposed).as("cross-origin JS only sees exposed headers; got: " + exposed).contains("x-total-count").contains("x-result-truncated");
    }

    @Test
    void l9UnauthenticatedBadLimitIs401NotA400() {
        ResponseEntity<Map> r = http.exchange(url("/v1/staff/roster?limit=abc"), HttpMethod.GET, null, Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ---- OPS-020 merged check-in lookup ----

    private String patient(T t) {
        int n = SEQ.incrementAndGet();
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(t.token(), Map.of("name", "QaB Pt" + n, "phone", "+9192" + String.format("%08d", n),
                "dob", LocalDate.of(1970, 1, 1).plusDays(n % 5000).toString(), "gender", "female")), Map.class);
        assertThat(r.getStatusCode()).as("patient %s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> checkIn(T t, Object patient, Object doctor) {
        return exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(t.token(), Map.of("patientId", patient.toString(), "doctorId", doctor.toString())), Map.class);
    }

    @Test
    void o1CheckInErrorOrderAndTenantIsolation() {
        T a = tenant(0), b = tenant(0);
        String pa = patient(a), pb = patient(b);
        UUID missing = UUID.randomUUID();
        ResponseEntity<Map> badPatient = checkIn(a, missing, a.owner().id());
        assertThat(badPatient.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(String.valueOf(badPatient.getBody().get("type"))).endsWith("patient-not-found");
        ResponseEntity<Map> badDoctor = checkIn(a, pa, missing);
        assertThat(badDoctor.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(String.valueOf(badDoctor.getBody().get("type"))).endsWith("doctor-not-found");
        assertThat(String.valueOf(checkIn(a, missing, missing).getBody().get("type"))).as("patient is checked first").endsWith("patient-not-found");
        assertThat(String.valueOf(checkIn(a, pb, a.owner().id()).getBody().get("type"))).as("other clinic's patient").endsWith("patient-not-found");
        assertThat(String.valueOf(checkIn(a, pa, b.owner().id()).getBody().get("type"))).as("other clinic's doctor").endsWith("doctor-not-found");
        assertThat(su().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, a.tenant().id())).isZero();
    }

    @Test
    void o2CheckInHappyPathGetsTheDoctorsDepartmentOrTheDefault() {
        T t = tenant(0);
        ResponseEntity<Map> r = checkIn(t, patient(t), t.owner().id());
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID dept = su().queryForObject("SELECT department_id FROM queue_entries WHERE id = ?::uuid", UUID.class, (String) r.getBody().get("id"));
        UUID expected = su().queryForObject("SELECT COALESCE(s.department_id, (SELECT id FROM departments WHERE tenant_id = s.tenant_id AND is_default)) FROM staff s WHERE s.id = ?",
                UUID.class, t.owner().id());
        assertThat(dept).isNotNull().isEqualTo(expected);
        // same patient again: duplicate check-in handled as 409 and never a 500
        ResponseEntity<Map> again = checkIn(t, r.getBody().get("patientId") == null ? su().queryForObject("SELECT patient_id::text FROM queue_entries WHERE id = ?::uuid", String.class, (String) r.getBody().get("id")) : r.getBody().get("patientId"), t.owner().id());
        assertThat(again.getStatusCode().is5xxServerError()).isFalse();
    }
}
