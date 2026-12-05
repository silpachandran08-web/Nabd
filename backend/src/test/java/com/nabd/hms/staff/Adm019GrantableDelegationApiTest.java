package com.nabd.hms.staff;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-019: the drawer only offers roles within the caller's permanent role; loans are not offered onward. */
class Adm019GrantableDelegationApiTest extends ApiTestBase {

    private static ModuleGrant g(String m, boolean v, boolean c, boolean e, boolean d, boolean a) {
        return new ModuleGrant(m, v, c, e, d, a, false, false);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> grantable(String token) {
        ResponseEntity<List> r = exchange("/v1/roles/delegations/grantable", HttpMethod.GET, authed(token), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @Test
    void offersOnlyRolesWithinTheCallersBaseRoleAndNotLoans() {
        SeededTenant t = seedTenant();
        UUID base = seedRole(t.id(), "Lead", false, g("staff", true, true, true, false, false), g("clinical", true, false, false, false, false));
        UUID within = seedRole(t.id(), "ViewOnly", false, g("clinical", true, false, false, false, false));
        UUID beyond = seedRole(t.id(), "Billing", false, g("billing", true, true, true, true, true));
        SeededStaff lead = seedStaff(t, base, "adm19l@a.com", "+919400300001", false);
        List<Map<String, Object>> rows = grantable(loginAndGetAccessToken(lead));
        List<Object> ids = rows.stream().map(m -> m.get("id")).toList();
        assertThat(ids).contains(within.toString(), base.toString()).doesNotContain(beyond.toString());
        assertThat(rows.stream().filter(m -> m.get("id").equals(within.toString())).findFirst().orElseThrow().get("permissions"))
                .isEqualTo(List.of("clinical:view"));

        // a role held on loan is not offered onward
        SeededStaff boss = seedStaff(t, seedFullAccessRole(t.id()), "adm19b@a.com", "+919400300002", false);
        Map<String, String> body = Map.of("staffId", lead.id().toString(), "delegatedRoleId", within.toString(), "reason", "cover",
                "expiresAt", java.time.Instant.now().plusSeconds(3600).toString());
        assertThat(exchange("/v1/roles/delegations", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(boss), body), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(grantable(loginAndGetAccessToken(lead)).stream().map(m -> m.get("id"))).doesNotContain(within.toString());
    }

    @Test
    void withoutStaffEditIsForbidden() {
        SeededTenant t = seedTenant();
        SeededStaff viewer = seedStaff(t, seedRole(t.id(), "Viewer", false, g("staff", true, false, false, false, false)), "adm19v@a.com", "+919400300003", false);
        assertThat(exchange("/v1/roles/delegations/grantable", HttpMethod.GET, authed(loginAndGetAccessToken(viewer)), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }
}
