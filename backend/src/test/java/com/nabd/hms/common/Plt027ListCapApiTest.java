package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-027: bare-array list endpoints (here GET /v1/staff/roster) take limit 1..100 and offset, and flag a cut list. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Plt027ListCapApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 700_000);

    @Test
    void bareArrayListHonoursLimitOffsetAndRejectsBadValues() {
        SeededTenant tenant = seedTenant();
        var role = seedFullAccessRole(tenant.id());
        SeededStaff owner = seedStaff(tenant, role, "p27a@q.com", "+9195" + String.format("%08d", SEQ.incrementAndGet()), false);
        for (int i = 0; i < 2; i++)
            com.nabd.hms.support.ClinicianFixture.licensed(seedStaff(tenant, role, "p27b" + i + "@q.com", "+9195" + String.format("%08d", SEQ.incrementAndGet()), false));
        String token = loginAndGetAccessToken(owner);

        ResponseEntity<List> all = get(token, "/v1/staff/roster");
        assertThat(all.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(all.getBody()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(all.getHeaders().getFirst("X-Result-Truncated")).as("whole list: no truncation header").isNull();

        ResponseEntity<List> one = get(token, "/v1/staff/roster?limit=1");
        assertThat(one.getBody()).hasSize(1).isEqualTo(all.getBody().subList(0, 1));
        assertThat(one.getHeaders().getFirst("X-Result-Truncated")).isEqualTo("true");
        assertThat(one.getHeaders().getFirst("X-Total-Count")).isEqualTo(String.valueOf(all.getBody().size()));

        ResponseEntity<List> second = get(token, "/v1/staff/roster?limit=1&offset=1");
        assertThat(second.getBody()).isEqualTo(all.getBody().subList(1, 2));

        ResponseEntity<List> past = get(token, "/v1/staff/roster?offset=1000");
        assertThat(past.getBody()).isEmpty();

        for (String bad : List.of("limit=0", "limit=-5", "limit=101", "limit=1000000", "limit=abc", "offset=-1")) {
            ResponseEntity<Map> r = exchange("/v1/staff/roster?" + bad, HttpMethod.GET, authed(token), Map.class);
            assertThat(r.getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(r.getBody().get("type").toString()).contains("validation");
        }
    }

    private ResponseEntity<List> get(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), List.class);
    }
}
