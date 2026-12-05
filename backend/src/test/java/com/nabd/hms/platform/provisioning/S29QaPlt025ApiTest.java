package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** S29 QA t3, PLT-025: owner summary authorisation, input boundaries, mixed currency and brand isolation; billing-settings input checks. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaPlt025ApiTest extends ApiTestBase {

    @Autowired ClinicClock clock;

    private record Owned(SeededOwner owner, SeededBrand brand, SeededTenant clinic, String token) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String tag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String phone() {
        return "+9194" + (10000000 + (int) (Math.random() * 8999999));
    }

    private Owned owned() {
        SeededOwner owner = seedOwner("owner-" + tag() + "@s29qa025.test");
        SeededBrand brand = seedBrand(owner, "Brand " + tag());
        SeededTenant clinic = seedClinicInBrand(brand);
        ResponseEntity<Map> r = exchange("/v1/owners/workspaces/select", HttpMethod.POST,
                authedJsonBody(ownerLoginPendingToken(owner), Map.of("clinicId", clinic.id().toString())), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return new Owned(owner, brand, clinic, (String) r.getBody().get("accessToken"));
    }

    private void rollup(UUID tenant, LocalDate day, int visits, String billed, String currency) {
        su().update("INSERT INTO tenant_daily_metrics (tenant_id, day, visits, no_shows, billed, tax, currency, flow_n, wait_p50_s) VALUES (?,?,?,0,?,0,?,0,0)",
                tenant, java.sql.Date.valueOf(day), visits, new BigDecimal(billed), currency);
    }

    private ResponseEntity<Map> summary(String token, String query) {
        return exchange("/v1/owner/branches/summary" + query, HttpMethod.GET, token == null ? HttpEntity.EMPTY : authed(token), Map.class);
    }

    // T3-025-03: a custom (non built-in) role named "Owner" with reports rights is not the owner
    @Test
    void aCustomRoleNamedOwnerWithReportsIsRefused_andUnauthenticatedGets401() {
        Owned o = owned();
        SeededStaff fake = seedStaff(o.clinic(), seedRole(o.clinic().id(), "OWNER", false, fullGrant("reports"), fullGrant("setup")), "fake-" + tag() + "@s29qa025.test", phone(), false);
        ResponseEntity<Map> r = summary(loginAndGetAccessToken(fake), "");
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(summary(null, "").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // T3-025-05: bad or future inputs are 400, never 500
    @Test
    void badRangeDateAndFutureDateAre400Never500() {
        Owned o = owned();
        for (String q : List.of("?range=D7", "?range=", "?range=d7;drop", "?date=not-a-date", "?date=2026-13-45", "?date=2999-01-01", "?range=d30&date=2999-01-01")) {
            ResponseEntity<Map> r = summary(o.token(), q);
            assertThat(r.getStatusCode().value()).as(q + " -> " + r.getBody()).isEqualTo(400);
        }
    }

    // T3-025-07: two currencies are never added together
    @Test
    void mixedCurrencyTotalIsNotSilentlyAdded() {
        Owned o = owned();
        SeededTenant b2 = seedClinicInBrand(o.brand());
        LocalDate y = clock.today(o.clinic().id()).minusDays(1);
        rollup(o.clinic().id(), y, 3, "100.000", "INR");
        rollup(b2.id(), y, 4, "100.000", "USD");
        Map<String, Object> s = summary(o.token(), "").getBody();
        Map<String, Object> total = (Map<String, Object>) s.get("total");
        assertThat(total.get("visits")).isEqualTo(7);
        assertThat(total.get("revenueMinor")).as("a mixed-currency revenue total must not be a sum").isEqualTo(0);
        assertThat(total.get("currency")).isNull();
        List<Map<String, Object>> rows = (List<Map<String, Object>>) s.get("branches");
        assertThat(rows).extracting(r -> r.get("currency")).containsExactlyInAnyOrder("INR", "USD");
    }

    // T3-025-08: a second brand's rollups and names never appear in this owner's summary
    @Test
    void anotherBrandsDataNeverAppears() {
        Owned a = owned();
        Owned b = owned();
        LocalDate y = clock.today(a.clinic().id()).minusDays(1);
        rollup(a.clinic().id(), y, 11, "10.000", "INR");
        rollup(b.clinic().id(), y, 999, "99999.000", "INR");
        ResponseEntity<Map> r = summary(a.token(), "?range=d30");
        assertThat(String.valueOf(r.getBody())).doesNotContain(b.clinic().id().toString());
        assertThat(((Map<String, Object>) r.getBody().get("total")).get("visits")).isEqualTo(11);
        // a foreign branch id in the billing-settings path is a 404, not another brand's data
        ResponseEntity<Map> foreign = exchange("/v1/organization/branches/" + b.clinic().id() + "/billing-settings", HttpMethod.PUT,
                authedJsonBody(a.token(), Map.of("taxMode", "group", "stateCode", "29")), Map.class);
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // T3-025-10: GSTIN shape (probe): a state prefix with letters instead of the PAN/entity structure is not a GSTIN
    @Test
    void billingSettingsInputChecks() {
        Owned o = owned();
        UUID target = o.clinic().id();
        for (Map<String, Object> bad : List.<Map<String, Object>>of(                Map.of("taxMode", "own", "stateCode", "29", "gstin", "29ABCDE1234"),
                Map.of("taxMode", "own", "stateCode", "9", "gstin", "29ABCDE1234F1Z5"),
                Map.of("taxMode", "other", "stateCode", "29"),
                Map.of("taxMode", "own", "stateCode", "29", "gstin", "29ABCDE1234F1Z5; DROP"))) {
            ResponseEntity<Map> r = exchange("/v1/organization/branches/" + target + "/billing-settings", HttpMethod.PUT, authedJsonBody(o.token(), bad), Map.class);
            assertThat(r.getStatusCode().is4xxClientError()).as(bad + " -> " + r.getBody()).isTrue();
        }
        ResponseEntity<Map> letters = exchange("/v1/organization/branches/" + target + "/billing-settings", HttpMethod.PUT,
                authedJsonBody(o.token(), Map.of("taxMode", "own", "stateCode", "29", "gstin", "29ABCDEFGHIJKLM")), Map.class);
        assertThat(letters.getStatusCode().is4xxClientError()).as("a 15-character value that is not a GSTIN structure was stored: " + letters.getBody()).isTrue();
    }
}
