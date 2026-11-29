package com.nabd.hms.platform.ops;

import com.nabd.hms.shared.integration.ControlPlaneLink;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLT-063 cell side: the regional summary holds aggregates only (contract), is readable only with the ops:read service scope,
 * the operator fleet view degrades when the Control Plane is down, and a staff invite registers the login route for the clinic's region.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
class Plt063OpsApiTest extends ApiTestBase {

    @TestConfiguration
    static class FakeLink {
        @Bean
        @Primary
        Fake controlPlane() {
            return new Fake();
        }
    }

    static class Fake implements ControlPlaneLink {
        final List<String> routes = new CopyOnWriteArrayList<>();
        volatile Map<String, Object> fleet;

        @Override
        public Map<String, Object> fleet() {
            return fleet;
        }

        @Override
        public void registerLoginRoute(String identifier, String region) {
            routes.add(identifier + "|" + region);
        }
    }

    @Autowired JwtEncoder encoder;
    @Autowired Fake fake;

    private ResponseEntity<Map> summary(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return exchange("/internal/v1/ops/summary", HttpMethod.GET, new HttpEntity<>(h), Map.class);
    }

    @Test
    void summaryIsAggregateOnlyWithNoPatientLevelField() {
        seedTenant();
        ResponseEntity<Map> r = summary(InternalTestTokens.mint(encoder, "control-plane", Map.of("scp", List.of("ops:read"))));

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map body = r.getBody();
        // contract: exactly these keys, so a new field cannot slip a patient-level value into the fleet view unreviewed
        assertThat(body.keySet()).containsExactlyInAnyOrder("tenants", "facilities", "sloStatus", "auditChain", "queueLag");
        assertThat(((Number) body.get("tenants")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(body.get("sloStatus")).isIn("OK", "DEGRADED");
        assertThat(((Map) body.get("auditChain")).keySet()).containsExactlyInAnyOrder("verifyRuns", "verifyFailures");
        assertThat(((Map) body.get("queueLag")).keySet()).containsExactlyInAnyOrder("pending", "dead", "oldestPendingSeconds");
        String json = r.getBody().toString().toLowerCase();
        assertThat(json).doesNotContain("patient", "mobile", "email", "name");
    }

    @Test
    void onlyAServiceWithTheOpsScopeMayReadIt() {
        assertThat(summary(InternalTestTokens.mint(encoder, "control-plane", Map.of("scp", List.of("tenants:provision")))).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(summary(InternalTestTokens.mint(encoder, "patient-access-edge", UUID.randomUUID())).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        SeededTenant t = seedTenant();
        String staff = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "ops-" + t.slug() + "@t.test", "+919800063001", false));
        assertThat(summary(staff).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/internal/v1/ops/summary", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void fleetViewIsOperatorOnlyAndShowsControlPlaneDownAsUnavailable() {
        String sre = platformLoginAndGetAccessToken(seedOperator("sre63@nabd.internal", "sre", false));
        String billing = platformLoginAndGetAccessToken(seedOperator("billing63@nabd.internal", "billing", false));
        assertThat(exchange("/v1/platform/territories/fleet", HttpMethod.GET, authed(billing), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        fake.fleet = null;
        ResponseEntity<Map> down = exchange("/v1/platform/territories/fleet", HttpMethod.GET, authed(sre), Map.class);
        assertThat(down.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(down.getBody().get("controlPlaneAvailable")).isEqualTo(false);
        assertThat((List) down.getBody().get("regions")).isEmpty();

        fake.fleet = Map.of("regions", List.of(Map.of("cell", "in", "region", "IN", "available", true), Map.of("cell", "ae", "region", "AE", "available", false)));
        Map up = exchange("/v1/platform/territories/fleet", HttpMethod.GET, authed(sre), Map.class).getBody();
        assertThat(up.get("controlPlaneAvailable")).isEqualTo(true);
        assertThat((List) up.get("regions")).hasSize(2);
    }

    @Test
    void inviteRegistersTheLoginRouteForTheClinicsRegionAfterCommit() {
        SeededTenant t = seedTenant(); // region IN
        UUID role = seedFullAccessRole(t.id());
        String owner = loginAndGetAccessToken(seedStaff(t, role, "own-" + t.slug() + "@t.test", "+919800063002", false));
        String email = "New.Hire-" + t.slug() + "@t.test";
        ResponseEntity<Map> r = exchange("/v1/staff", HttpMethod.POST, authedJsonBody(owner,
                Map.of("email", email, "name", "New Hire", "mobilePhone", "+919800063003", "roleId", role.toString())), Map.class);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(fake.routes).contains(email + "|IN", "+919800063003|IN");
    }
}
