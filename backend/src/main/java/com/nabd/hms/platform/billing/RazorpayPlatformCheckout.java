package com.nabd.hms.platform.billing;

import com.nabd.hms.shared.integration.ResilientHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PLG-LIVE: Razorpay Subscriptions for Nabd's own plans. Nabd's key id and secret and the webhook secret come from configuration
 * (never the clinic's keys). Blank configuration = unavailable, not a silent success. shortcut: request and response shapes follow
 * the public Razorpay docs and a local fake in the test, not a live sandbox account.
 */
@Component
class RazorpayPlatformCheckout implements PlatformSubscriptionCheckout {

    private final RestClient http;
    private final String keyId;
    private final String keySecret;
    private final String webhookSecret;
    private final int totalCount;

    RazorpayPlatformCheckout(ResilientHttpClient integration, @Value("${nabd.payments.razorpay.base-url:https://api.razorpay.com/v1}") String baseUrl,
                             @Value("${app.platform-billing.razorpay.key-id:}") String keyId, @Value("${app.platform-billing.razorpay.key-secret:}") String keySecret,
                             @Value("${app.platform-billing.razorpay.webhook-secret:}") String webhookSecret,
                             @Value("${app.platform-billing.razorpay.total-count:120}") int totalCount) {
        this.http = integration.builder("razorpay-platform").baseUrl(baseUrl).build();
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.webhookSecret = webhookSecret;
        this.totalCount = totalCount;
    }

    @Override
    public String provider() {
        return "razorpay";
    }

    @Override
    @SuppressWarnings("unchecked")
    public Created create(String providerPlanId, Map<String, String> notes) {
        if (keyId.isBlank() || keySecret.isBlank()) {
            throw new IllegalStateException("not configured");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plan_id", providerPlanId);
        body.put("total_count", totalCount);
        body.put("customer_notify", 1);
        body.put("notes", notes);
        Map<String, Object> r = http.post().uri("/subscriptions")
                .header(HttpHeaders.AUTHORIZATION, "Basic " + Base64.getEncoder().encodeToString((keyId + ":" + keySecret).getBytes(StandardCharsets.UTF_8)))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class);
        if (r == null || r.get("id") == null || r.get("short_url") == null) {
            throw new IllegalStateException("provider answer incomplete");
        }
        return new Created(r.get("id").toString(), r.get("short_url").toString());
    }

    @Override
    public boolean signatureValid(byte[] body, String signature) {
        if (webhookSecret.isBlank() || signature == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = HexFormat.of().formatHex(mac.doFinal(body)).getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(expected, signature.strip().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean configured() {
        return !keyId.isBlank() && !keySecret.isBlank() && !webhookSecret.isBlank();
    }
}
