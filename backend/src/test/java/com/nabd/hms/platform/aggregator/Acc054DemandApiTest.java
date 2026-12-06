package com.nabd.hms.platform.aggregator;

import com.nabd.hms.shared.integration.EdgeDemandLink;
import com.nabd.hms.support.ApiTestBase;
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

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-054: the operator demand report: commercial (and super_admin) read it, every other operator and any clinic user is refused; rows are copied by name. */
@SuppressWarnings({"rawtypes", "unchecked"})
class Acc054DemandApiTest extends ApiTestBase {

    @TestConfiguration
    static class FakeEdge {
        @Bean
        @Primary
        Fake edge() {
            return new Fake();
        }
    }

    static class Fake implements EdgeDemandLink {
        volatile Map<String, Object> body;
        volatile LocalDate askedFrom, askedTo;

        @Override
        public Map<String, Object> demand(LocalDate from, LocalDate to) {
            askedFrom = from;
            askedTo = to;
            return body;
        }
    }

    @Autowired Fake fake;

    private ResponseEntity<Map> get(String token, String qs) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return exchange("/v1/platform/aggregator/demand" + qs, HttpMethod.GET, new HttpEntity<>(h), Map.class);
    }

    private String operator(String role) {
        return platformLoginAndGetAccessToken(seedOperator("acc054-" + role + "-" + UUID.randomUUID() + "@nabd.internal", role, false));
    }

    @Test
    void commercialSeesRowsCopiedByNameAndNothingElse() {
        fake.body = Map.of("from", "2026-12-01", "to", "2026-12-02", "rows", List.of(
                Map.of("area", "tdr1y", "specialty", "dermat", "searches", 40, "unmatched", 12, "listedClinics", 0, "phone", "+919800000000", "ip", "1.2.3.4")));
        ResponseEntity<Map> r = get(operator("commercial"), "?from=2026-12-01&to=2026-12-02");

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fake.askedFrom).isEqualTo(LocalDate.parse("2026-12-01"));
        assertThat(r.getBody()).containsEntry("edgeAvailable", true);
        List<Map> rows = (List<Map>) r.getBody().get("rows");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).keySet()).containsExactlyInAnyOrder("area", "specialty", "searches", "unmatched", "listedClinics");
        assertThat(((Number) rows.get(0).get("unmatched")).intValue()).isEqualTo(12);
        assertThat(r.getBody().toString()).doesNotContain("919800000000", "1.2.3.4");
    }

    @Test
    void superAdminMayReadAndAnUnreachableEdgeIsANormalAnswer() {
        fake.body = null;
        ResponseEntity<Map> r = get(operator("super_admin"), "");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("edgeAvailable", false);
        assertThat((List) r.getBody().get("rows")).isEmpty();
    }

    @Test
    void everyOtherOperatorRoleIsForbidden() {
        for (String role : List.of("billing", "sre", "implementation", "support_engineer", "compliance_dpo")) {
            assertThat(get(operator(role), "").getStatusCode()).as(role).isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void clinicStaffAndAnonymousAreRefused() {
        SeededTenant t = seedTenant();
        String staff = loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "acc054-" + t.slug() + "@t.test", "+919800054001", false));
        assertThat(get(staff, "").getStatusCode().value()).isIn(401, 403);
        assertThat(exchange("/v1/platform/aggregator/demand", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode().value()).isIn(401, 403);
    }

    @Test
    void badDatesAreA400() {
        String t = operator("commercial");
        assertThat(get(t, "?from=nope").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(t, "?from=2026-12-05&to=2026-12-01").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
