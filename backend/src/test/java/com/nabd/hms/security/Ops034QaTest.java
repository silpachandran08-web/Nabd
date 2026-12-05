package com.nabd.hms.security;

import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** QA (independent) for OPS-034 (six phantom operations removed from the contract and really absent) and OPS-040 (token misuse). Cases P-01..P-03. */
class Ops034QaTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;

    private static final List<String[]> REMOVED = List.of(
            new String[]{"POST", "/auth/pin-reset/request"}, new String[]{"POST", "/auth/pin-reset/confirm"}, new String[]{"GET", "/audit-events"},
            new String[]{"GET", "/tenants/{id}"}, new String[]{"GET", "/tenants/{id}/branches"}, new String[]{"POST", "/tenants/{id}/branches"});

    @Test
    void p01_theSixOperationsAreGoneFromTheContract_andTheirNeighboursStay() throws Exception {
        String y = Files.readString(Path.of("..", "api", "openapi.yaml"));
        for (String[] op : REMOVED) {
            int at = y.indexOf("\n  " + op[1] + ":\n");
            if (at < 0) continue; // whole path gone
            int next = y.indexOf("\n  /", at + 5);
            String block = y.substring(at, next < 0 ? y.length() : next);
            assertThat(block).as("%s %s", op[0], op[1]).doesNotContain("\n    " + op[0].toLowerCase() + ":");
        }
        assertThat(y).contains("\n  /audit/events:\n").contains("\n  /auth/pin/change:\n");
    }

    @Test
    void p02_theRemovedOperationsAreNotServed() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + UUID.randomUUID() + "@a.com", "+9197" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(owner);
        UUID id = t.id();
        for (String[] op : REMOVED) {
            String path = "/v1" + op[1].replace("{id}", id.toString());
            HttpMethod m = HttpMethod.valueOf(op[0]);
            for (String tok : new String[]{token, null}) {
                HttpHeaders h = new HttpHeaders();
                h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
                if (tok != null) h.setBearerAuth(tok);
                h.set("Idempotency-Key", UUID.randomUUID().toString());
                ResponseEntity<String> r = exchange(path, m, new HttpEntity<>(m == HttpMethod.GET ? null : "{}", h), String.class);
                assertThat(r.getStatusCode().value()).as("%s %s (token=%s) -> %s", op[0], path, tok != null, r.getBody()).isBetween(400, 499);
            }
        }
    }

    @Test
    void p03_aStepUpTokenIsNotABearerAccessToken() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + UUID.randomUUID() + "@a.com", "+9197" + (10000000 + (int) (Math.random() * 89999999)), false);
        String access = loginAndGetAccessToken(owner);
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", "payout:approve:x");
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        String su = encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
        for (String p : List.of("/v1/patients", "/v1/payouts/statements", "/v1/staff", "/v1/reports/patient-wait-times")) {
            ResponseEntity<String> r = exchange(p, HttpMethod.GET, authed(su), String.class);
            assertThat(r.getStatusCode().value()).as("%s with a step-up token as bearer", p).isIn(401, 403);
        }
    }
}
