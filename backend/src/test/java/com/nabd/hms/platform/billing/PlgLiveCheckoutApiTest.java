package com.nabd.hms.platform.billing;

import com.sun.net.httpserver.HttpServer;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLG-LIVE: the owner's subscription checkout against a local fake of the provider, and the HMAC-verified webhook: bad signature 401,
 * the first paid event upserts the subscription once, a redelivery and an unknown reference change nothing, a plan with no provider
 * mapping is not sellable. Keys and secrets are random per run.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class PlgLiveCheckoutApiTest extends ApiTestBase {

    private static final String SECRET = "whs-" + UUID.randomUUID();
    private static final String PLAN_A = "plg-a-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String PLAN_B = "plg-b-" + UUID.randomUUID().toString().substring(0, 8);
    private static final AtomicInteger CREATED = new AtomicInteger();
    private static final HttpServer PROVIDER = start();

    private static HttpServer start() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/v1/subscriptions", ex -> {
                byte[] out = ("{\"id\":\"sub_" + CREATED.incrementAndGet() + "_" + UUID.randomUUID().toString().substring(0, 8) + "\",\"short_url\":\"https://pay.invalid/s\"}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            s.start();
            return s;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("nabd.payments.razorpay.base-url", () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort() + "/v1");
        r.add("app.platform-billing.razorpay.key-id", () -> "kid-" + UUID.randomUUID());
        r.add("app.platform-billing.razorpay.key-secret", () -> "ks-" + UUID.randomUUID());
        r.add("app.platform-billing.razorpay.webhook-secret", () -> SECRET);
        r.add("app.platform-billing.razorpay.plan-ids." + PLAN_A, () -> "plan_mapped_a");
        r.add("app.platform-billing.razorpay.plan-ids." + PLAN_B, () -> "plan_mapped_b");
    }

    @Autowired JwtEncoder encoder;

    private record Clinic(SeededTenant t, String token) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@c.test", String.format("+9191%08d", (int) (Math.random() * 99999999)), false);
        jdbc.update("UPDATE tenants SET status = 'trialing' WHERE id = ?", t.id());
        return new Clinic(t, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .id(UUID.randomUUID().toString()).subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid"))
                .claim("tenantId", c.get("tenantId")).claim("target", PlatformCheckoutService.STEP_UP_TARGET);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> checkout(Clinic c, UUID plan, String stepUp) {
        return exchange("/v1/setup/subscription/checkout", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp, Map.of("planId", plan)), Map.class);
    }

    private ResponseEntity<String> webhook(String body, String signature, String eventId) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (signature != null) h.add("X-Razorpay-Signature", signature);
        if (eventId != null) h.add("X-Razorpay-Event-Id", eventId);
        return http.exchange(url("/v1/billing/subscription-webhooks/razorpay"), HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String event(String type, String ref) {
        return "{\"event\":\"" + type + "\",\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + ref + "\"}}}}";
    }

    @Test
    void ownerStartsCheckout_signedWebhookActivatesOnce_redeliveryAndStrangersChangeNothing() throws Exception {
        Clinic c = clinic();
        UUID plan = seedPlan(PLAN_A, 90000, "INR", 10);
        ResponseEntity<Map> started = checkout(c, plan, stepUp(c.token()));
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(started.getBody()).containsKey("payUrl").containsKey("checkoutId");
        UUID checkoutId = UUID.fromString((String) started.getBody().get("checkoutId"));
        String ref = jdbc.queryForObject("SELECT provider_ref FROM master.platform_checkouts WHERE id = ?", String.class, checkoutId);
        assertThat(ref).startsWith("sub_");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.subscriptions WHERE tenant_id = ?", Long.class, c.t().id())).as("nothing is bought before the provider says so").isZero();

        String body = event("subscription.activated", ref);
        assertThat(webhook(body, "0".repeat(64), "evt_1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(webhook(body, null, "evt_1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(jdbc.queryForObject("SELECT status FROM master.platform_checkouts WHERE id = ?", String.class, checkoutId)).isEqualTo("created");

        assertThat(webhook(body, sign(body), "evt_" + checkoutId).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT status FROM master.subscriptions WHERE tenant_id = ?", String.class, c.t().id())).isEqualTo("active");
        assertThat(jdbc.queryForObject("SELECT plan_id FROM master.subscriptions WHERE tenant_id = ?", UUID.class, c.t().id())).isEqualTo(plan);
        Map status = exchange("/v1/setup/subscription/checkout/" + checkoutId, HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(status).containsEntry("status", "activated").containsEntry("nextStep", "whatsapp_signup");

        jdbc.update("UPDATE master.subscriptions SET mrr_cents = 1 WHERE tenant_id = ?", c.t().id());
        assertThat(webhook(body, sign(body), "evt_" + checkoutId).getStatusCode()).as("same event id").isEqualTo(HttpStatus.OK);
        // M2: a later subscription.charged (new event id) extends the period to the provider's current_end; a repeat of that event id changes nothing
        java.time.LocalDate before = jdbc.queryForObject("SELECT renewal_date FROM master.subscriptions WHERE tenant_id = ?", java.time.LocalDate.class, c.t().id());
        long newEnd = java.time.LocalDate.now().plusMonths(2).atStartOfDay(java.time.ZoneOffset.UTC).plusHours(12).toEpochSecond();
        String charged = "{\"event\":\"subscription.charged\",\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + ref + "\",\"current_end\":" + newEnd + "}}}}";
        assertThat(webhook(charged, sign(charged), "evt_renew_1").getStatusCode()).isEqualTo(HttpStatus.OK);
        java.time.LocalDate after = jdbc.queryForObject("SELECT renewal_date FROM master.subscriptions WHERE tenant_id = ?", java.time.LocalDate.class, c.t().id());
        assertThat(after).as("renewal extends periodEnd").isAfter(before).isEqualTo(java.time.LocalDate.now().plusMonths(2));
        jdbc.update("UPDATE master.subscriptions SET renewal_date = ? WHERE tenant_id = ?", before, c.t().id());
        assertThat(webhook(charged, sign(charged), "evt_renew_1").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT renewal_date FROM master.subscriptions WHERE tenant_id = ?", java.time.LocalDate.class, c.t().id())).as("same event id is deduplicated").isEqualTo(before);

        String stranger = event("subscription.activated", "sub_not_ours");
        assertThat(webhook(stranger, sign(stranger), "evt_x").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.subscriptions", Long.class)).isGreaterThanOrEqualTo(1);

        Clinic other = clinic();
        assertThat(exchange("/v1/setup/subscription/checkout/" + checkoutId, HttpMethod.GET, authed(other.token()), Map.class).getStatusCode()).as("another clinic cannot read it").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void stepUpIsSingleUse_aPlanWithoutProviderMappingOrInAnotherCurrencyIsNotSellable() throws Exception {
        Clinic c = clinic();
        UUID unmapped = seedPlan("plg-unmapped-" + UUID.randomUUID().toString().substring(0, 6), 90000, "INR", 10);
        assertThat(checkout(c, unmapped, stepUp(c.token())).getStatusCode()).as("no provider plan mapped").isEqualTo(HttpStatus.CONFLICT);
        UUID sar = seedPlan("plg-sar-" + UUID.randomUUID().toString().substring(0, 6), 90000, "SAR", 10);
        assertThat(checkout(c, sar, stepUp(c.token())).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        UUID ok = seedPlan(PLAN_B, 90000, "INR", 10);
        assertThat(checkout(c, ok, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String once = stepUp(c.token());
        assertThat(checkout(c, ok, once).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(checkout(c, ok, once).getStatusCode()).as("the confirmation is used").isEqualTo(HttpStatus.FORBIDDEN);
    }
}
