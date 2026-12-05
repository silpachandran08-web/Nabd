package com.nabd.hms.queue;

import com.nabd.hms.common.ModuleGrant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** S29 QA t3, ACC-047 (core side): injection into the page settings the Edge turns into CSP/HTML, cross-clinic claims, and the role gate. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S29QaAcc047BrandedSiteApiTest extends BookingRequestTestBase {

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private Map<String, Object> body(Clinic c, String slug) {
        Map<String, Object> m = new HashMap<>();
        m.put("slug", slug);
        m.put("theme", Map.of("primary", "#112233"));
        m.put("doctorsShown", List.of(c.doctorId().toString()));
        m.put("languages", List.of("en"));
        m.put("allowedEmbedOrigins", List.of("https://clinic.example"));
        m.put("published", true);
        return m;
    }

    private ResponseEntity<Map> put(Clinic c, Map<String, Object> b) {
        return exchange("/v1/booking-page", HttpMethod.PUT, authedJsonBody(c.staffToken(), b), Map.class);
    }

    private Map<String, Object> with(Map<String, Object> m, Object... kv) {
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    // T3-047-21: values that would break out of a CSP header or an HTML attribute are refused and nothing is stored
    @Test
    void injectionShapedSettingsAreRefusedAndNothingIsStored() {
        Clinic c = clinic();
        String slug = "inj-" + id();
        List<Object[]> bad = new ArrayList<>();
        for (String o : List.of("https://a.example; script-src *", "https://a.example/", "https://A.example", "https://a.example:99999999", "https://a.example,https://b.example",
                "https://a.example\r\nX-Evil: 1", "https://a.example 'unsafe-inline'", "https://.example", "https://a..example", "https:// a.example", "*", "https://*", "data:", "javascript:alert(1)")) {
            bad.add(new Object[]{"allowedEmbedOrigins", List.of(o)});
        }
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) many.add("https://o" + i + ".example");
        bad.add(new Object[]{"allowedEmbedOrigins", many});
        bad.add(new Object[]{"logoUrl", "https://cdn.example/a\"onerror=\"x"});
        bad.add(new Object[]{"logoUrl", "https://cdn.example/a b.png"});
        bad.add(new Object[]{"logoUrl", "javascript:alert(1)"});
        bad.add(new Object[]{"logoUrl", "https://cdn.example/" + "a".repeat(500)});
        bad.add(new Object[]{"theme", Map.of("primary", "#112233;background:url(//evil)")});
        bad.add(new Object[]{"theme", Map.of("onload", "#112233")});
        bad.add(new Object[]{"theme", Map.of("primary", "#11223")});
        bad.add(new Object[]{"introText", "x".repeat(501)});
        bad.add(new Object[]{"slug", "ab"});
        bad.add(new Object[]{"slug", "-bad-slug"});
        bad.add(new Object[]{"slug", "UPPER"});
        bad.add(new Object[]{"slug", "a/b/c"});
        bad.add(new Object[]{"slug", "x".repeat(41)});
        bad.add(new Object[]{"slug", "../admin"});
        bad.add(new Object[]{"customDomain", "evil.com/path"});
        bad.add(new Object[]{"customDomain", "a.b.com:8080"});
        for (Object[] kv : bad) {
            Map<String, Object> b = with(body(c, slug), kv[0], kv[1]);
            ResponseEntity<Map> r = put(c, b);
            assertThat(r.getStatusCode().value()).as(kv[0] + "=" + String.valueOf(kv[1]).substring(0, Math.min(60, String.valueOf(kv[1]).length())) + " -> " + r.getBody()).isEqualTo(422);
        }
        assertThat(su().queryForObject("SELECT count(*) FROM branded_sites WHERE tenant_id = ?", Integer.class, c.tenant().id())).isZero();
        assertThat(put(c, with(body(c, slug), "allowedEmbedOrigins", List.of("https://a.example", "https://b.example:8443"))).getStatusCode().value()).isEqualTo(200);
    }

    // T3-047-22: another clinic's doctor and another clinic's domain
    @Test
    void anotherClinicsDoctorAndDomainAreRefused() {
        Clinic a = clinic();
        Clinic b = clinic();
        String domain = "book" + id() + ".example.com";
        assertThat(put(a, with(body(a, "own-" + id()), "customDomain", domain)).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<Map> clash = put(b, with(body(b, "own-" + id()), "customDomain", domain));
        assertThat(clash.getStatusCode().value()).isEqualTo(409);
        assertThat(String.valueOf(clash.getBody())).as("the refusal does not say who owns it").doesNotContain(a.tenant().id().toString());
        ResponseEntity<Map> foreignDoctor = put(b, with(body(b, "own-" + id()), "doctorsShown", List.of(a.doctorId().toString())));
        assertThat(foreignDoctor.getStatusCode().value()).isEqualTo(422);
        assertThat(String.valueOf(foreignDoctor.getBody())).doesNotContain(a.tenant().id().toString());
    }

    // T3-047-23: a role that holds setup:view but not setup:edit (what the nav grants) is refused by the page API
    @Test
    void setupViewRoleCannotLoadTheBookingPage_navigationMismatch() {
        Clinic c = clinic();
        UUID role = seedRole(c.tenant().id(), "setup-viewer-" + id(), false, new ModuleGrant("setup", true, false, false, false, false, false, false));
        String token = loginAndGetAccessToken(seedStaff(c.tenant(), role, "sv" + UUID.randomUUID() + "@a.com", phone(), false));
        ResponseEntity<Map> r = exchange("/v1/booking-page", HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode().value()).as("a role the staff app shows the page to").isEqualTo(200);
    }

    // T3-047-20: an unpublished or unknown slug and a hostile slug never resolve and answer alike
    @Test
    void lookupAnswersUnknownAndHostileSlugsAlike() {
        Clinic c = clinic();
        for (String s : List.of("no-such-page", "%27%20or%201=1", "..%2Fadmin", "A".repeat(200))) {
            ResponseEntity<Map> r = exchange("/internal/v1/sites/" + s, HttpMethod.GET, authed(c.edgeToken()), Map.class);
            assertThat(r.getStatusCode().value()).as(s).isIn(404, 400, 401); // %-encoded slugs are cut by the servlet firewall before routing (401 here)
        }
        assertThat(exchange("/internal/v1/sites/no-such-page", HttpMethod.GET, new org.springframework.http.HttpEntity<Void>(new org.springframework.http.HttpHeaders()), Map.class).getStatusCode().value()).isEqualTo(401);
    }
}
