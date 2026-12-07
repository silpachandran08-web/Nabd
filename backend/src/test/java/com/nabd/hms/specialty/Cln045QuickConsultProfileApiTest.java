package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-045 QA: V3860 turns quick consult on for the GP profile only; the API serves it for the primary profile only. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln045QuickConsultProfileApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 800_000);

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    @Test
    void v3860_enablesQuickConsultForGpOnly_keepsTheRestOfTheConfig_andIsIdempotent() {
        List<Map<String, Object>> rows = su().queryForList("SELECT code, config_version, config->>'quickConsult' AS quick, "
                + "config->>'module' AS module, jsonb_array_length(config->'quickActions') AS actions, config->'myDay'->'widgets' AS widgets, "
                + "(config || '{\"quickConsult\":true}'::jsonb) = config AS merged_is_noop FROM specialty_profiles ORDER BY code");
        assertThat(rows).hasSizeGreaterThanOrEqualTo(9);
        for (Map<String, Object> r : rows) {
            if ("GP".equals(r.get("code"))) {
                assertThat(r.get("quick")).isEqualTo("true");
                assertThat((Integer) r.get("config_version")).isEqualTo(3); // V3260 = 1, V3350 = 2, V3860 = 3
                assertThat(r.get("module")).isEqualTo("specialty_gp");
                assertThat((Integer) r.get("actions")).isEqualTo(3);
                assertThat(r.get("widgets").toString()).contains("waitingCount", "registersDue");
                assertThat(r.get("merged_is_noop")).isEqualTo(true); // a second merge changes nothing
            } else if (List.of("DERM", "DENT", "PED", "ENT", "ORTH", "GYN", "HOM", "AYU").contains(r.get("code"))) {
                assertThat(r.get("quick")).as("%s", r.get("code")).isNull();
                // untouched by V3860; V4010 (CLN-044) bumped the profiles that got field sets; V5272 (CLN-057) bumped HOM (its first sets)
                assertThat((Integer) r.get("config_version")).as("%s", r.get("code")).isEqualTo(List.of("DERM", "ORTH", "GYN", "AYU", "HOM").contains(r.get("code")) ? 3 : 2);
            }
        }
    }

    @Test
    void ac4_theApiOffersQuickConsultOnlyThroughThePrimaryProfile() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c45.test", "+9196" + (10000000 + SEQ.incrementAndGet()), false);
        String ownerToken = loginAndGetAccessToken(owner);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c45.test", "+9196" + (10000000 + SEQ.incrementAndGet()), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));

        assertThat(me(doctor)).containsEntry("primary", null);
        assertThat(put(ownerToken, doctor.id(), "GP", null)).isEqualTo(HttpStatus.OK);
        Map<String, Object> gp = me(doctor);
        assertThat(((Map<String, Object>) gp.get("config"))).containsEntry("quickConsult", true);

        assertThat(put(ownerToken, doctor.id(), "DERM", "GP")).isEqualTo(HttpStatus.OK); // GP only as secondary: no quick mode
        Map<String, Object> derm = me(doctor);
        assertThat(derm).containsEntry("primary", "DERM");
        assertThat(((Map<String, Object>) derm.get("config"))).doesNotContainKey("quickConsult");
    }

    private Map<String, Object> me(SeededStaff s) {
        return exchange("/v1/specialty/me", HttpMethod.GET, authed(loginAndGetAccessToken(s)), Map.class).getBody();
    }

    private HttpStatus put(String token, UUID staffId, String primary, String secondary) {
        Map<String, Object> body = new HashMap<>();
        body.put("primary", primary);
        if (secondary != null) body.put("secondary", secondary);
        return (HttpStatus) exchange("/v1/staff/" + staffId + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(token, body), Map.class).getStatusCode();
    }
}
