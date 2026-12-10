package com.nabd.hms.billing.gateway;

import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ConcurrencyHarness;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 7 QA-B: FIN-019 billing.gateway.connected.v1 emitted once per connection, PHI/key-free, isolated per tenant, race-safe. */
@SuppressWarnings({"rawtypes", "unchecked"})
class S7QaBGatewayEventsTest extends S16E16FakeServicesBase {

    @Autowired JwtEncoder encoder;

    private record Clinic(SeededTenant tenant, String token) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@a.com", "+9195" + (10000000 + (int) (Math.random() * 89999999)), false);
        return new Clinic(t, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access) {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId"));
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> connect(Clinic c, String secret, boolean stepUp) {
        return exchange("/v1/billing/gateway-accounts", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp ? stepUp(c.token()) : null,
                Map.of("provider", "razorpay", "mode", "keys", "keys", Map.of("keyId", KEY_ID, "keySecret", secret))), Map.class);
    }

    private List<String> events(Clinic c) {
        return new JdbcTemplate(superuserDataSource()).queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.gateway.connected.v1'", String.class, c.tenant().id());
    }

    private long liveRows(Clinic c) {
        return new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM payment_gateway_accounts WHERE tenant_id = ? AND status <> 'disabled'", Long.class, c.tenant().id());
    }

    @Test
    void gw01_gw02_gw03_oneEventPerSuccessfulConnectionWithOnlyTheProvider() {
        Clinic c = clinic();
        assertThat(connect(c, "wrong-secret", true).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(connect(c, KEY_SECRET, false).getStatusCode().is4xxClientError()).isTrue();
        assertThat(events(c)).isEmpty();
        ResponseEntity<Map> ok = connect(c, KEY_SECRET, true);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(connect(c, KEY_SECRET, true).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(events(c)).hasSize(1);
        Map<String, Object> p = objectMapper.readValue(events(c).get(0), Map.class);
        assertThat(p.keySet()).containsExactlyInAnyOrder("version", "tenantId", "provider"); // envelope + provider only
        assertThat(events(c).get(0)).doesNotContain(KEY_ID).doesNotContain(KEY_SECRET);

        String id = (String) ok.getBody().get("accountId");
        assertThat(exchange("/v1/billing/gateway-accounts/" + id, HttpMethod.DELETE, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp(c.token()), Map.of()), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(events(c)).as("disconnect emits nothing").hasSize(1);
        assertThat(connect(c, KEY_SECRET, true).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(events(c)).hasSize(2);
    }

    @Test
    void gw04_twoParallelConnectsGiveOneAccountOneEventAndNo500() {
        Clinic c = clinic();
        List<Callable<ResponseEntity<Map>>> work = List.of(() -> connect(c, KEY_SECRET, true), () -> connect(c, KEY_SECRET, true));
        List<ResponseEntity<Map>> res = ConcurrencyHarness.race(work);
        System.out.println("QAB GW-04 statuses=" + res.stream().map(r -> r.getStatusCode().value()).toList() + " live=" + liveRows(c) + " events=" + events(c).size()
                + " vault=" + VAULT.keySet().stream().filter(k -> k.startsWith(c.tenant().id() + "/gateway-razorpay")).count());
        assertThat(res).extracting(r -> r.getStatusCode().value()).noneMatch(s -> s >= 500);
        assertThat(liveRows(c)).isEqualTo(1);
        assertThat(events(c)).hasSize(1);
        // FIN-019 vault put race: the loser must not leave or overwrite anything; exactly the winner's secret is stored, and the live row points at it
        String liveRef = new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).queryForObject(
                "SELECT secret_ref FROM payment_gateway_accounts WHERE tenant_id = ? AND status <> 'disabled'", String.class, c.tenant().id());
        assertThat(VAULT.keySet().stream().filter(k -> k.startsWith(c.tenant().id() + "/")).toList()).containsExactly(c.tenant().id() + "/" + liveRef);
    }

    @Test
    void gw05_eventsAreTenantScoped() {
        Clinic a = clinic();
        Clinic b = clinic();
        assertThat(connect(a, KEY_SECRET, true).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(events(b)).isEmpty();
        assertThat(connect(b, KEY_SECRET, true).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(events(a)).hasSize(1);
        assertThat(events(b)).hasSize(1);
        assertThat(objectMapper.readValue(events(a).get(0), Map.class).get("tenantId")).isEqualTo(c(a));
        assertThat(UUID.fromString(c(a))).isNotEqualTo(UUID.fromString(c(b)));
    }

    private String c(Clinic c) {
        return c.tenant().id().toString();
    }
}
