package com.nabd.hms.billing.gateway;

import com.nabd.hms.shared.integration.ResilientHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * FIN-019: Razorpay (India). Key-entry mode: the clinic's key id and secret are checked with one authenticated read,
 * then used for hosted payment links and refunds (amounts in paise). Every call goes through {@link ResilientHttpClient}
 * (timeouts, circuit breaker, refused inside a DB transaction). Webhook registration and partner OAuth need Razorpay
 * partner credentials: Needs external action (not built here). shortcut: response shapes follow the public Razorpay API
 * docs and a local fake server in the test, not a live sandbox account.
 */
@Component
class RazorpayGateway implements PaymentGateway {

    private final RestClient http;

    RazorpayGateway(ResilientHttpClient integration, @Value("${nabd.payments.razorpay.base-url:https://api.razorpay.com/v1}") String baseUrl) {
        this.http = integration.builder("razorpay").baseUrl(baseUrl).build();
    }

    @Override
    public String provider() {
        return "razorpay";
    }

    @Override
    public String currency() {
        return "INR";
    }

    @Override
    public void verify(Credentials c) {
        call(c, () -> http.get().uri("/payments?count=1").header(HttpHeaders.AUTHORIZATION, basic(c)).retrieve().toBodilessEntity());
    }

    @Override
    @SuppressWarnings("unchecked")
    public PaymentLink createLink(Credentials c, long amountMinor, String currency, String reference, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountMinor);
        body.put("currency", currency);
        body.put("reference_id", reference);
        body.put("description", description);
        Map<String, Object> r = call(c, () -> http.post().uri("/payment_links").header(HttpHeaders.AUTHORIZATION, basic(c))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class));
        if (r == null || r.get("id") == null || r.get("short_url") == null) throw new GatewayException(GatewayException.UNAVAILABLE);
        return new PaymentLink(r.get("id").toString(), r.get("short_url").toString());
    }

    @Override
    public PaymentLink createLink(Credentials c, long amountMinor, String currency, String reference, String description, java.time.Instant expiresAt) {
        return link(c, amountMinor, currency, reference, description, expiresAt);
    }

    @SuppressWarnings("unchecked")
    private PaymentLink link(Credentials c, long amountMinor, String currency, String reference, String description, java.time.Instant expiresAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountMinor);
        body.put("currency", currency);
        body.put("reference_id", reference);
        body.put("description", description);
        if (expiresAt != null) body.put("expire_by", expiresAt.getEpochSecond());
        Map<String, Object> r = call(c, () -> http.post().uri("/payment_links").header(HttpHeaders.AUTHORIZATION, basic(c))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class));
        if (r == null || r.get("id") == null || r.get("short_url") == null) throw new GatewayException(GatewayException.UNAVAILABLE);
        return new PaymentLink(r.get("id").toString(), r.get("short_url").toString());
    }

    /** Dynamic single-use UPI QR for a fixed amount. The result's url is the QR image the desk shows. */
    @Override
    @SuppressWarnings("unchecked")
    public PaymentLink createQr(Credentials c, long amountMinor, String currency, String reference, java.time.Instant expiresAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "upi_qr");
        body.put("usage", "single_use");
        body.put("fixed_amount", true);
        body.put("payment_amount", amountMinor);
        body.put("name", "Nabd " + reference);
        if (expiresAt != null) body.put("close_by", expiresAt.getEpochSecond());
        Map<String, Object> r = call(c, () -> http.post().uri("/payments/qr_codes").header(HttpHeaders.AUTHORIZATION, basic(c))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class));
        if (r == null || r.get("id") == null || r.get("image_url") == null) throw new GatewayException(GatewayException.UNAVAILABLE);
        return new PaymentLink(r.get("id").toString(), r.get("image_url").toString());
    }

    @Override
    @SuppressWarnings("unchecked")
    public PayState fetchState(Credentials c, String orderId) {
        if (orderId != null && orderId.startsWith("qr_")) {
            Map<String, Object> pays = call(c, () -> http.get().uri("/payments/qr_codes/{id}/payments?count=1", orderId)
                    .header(HttpHeaders.AUTHORIZATION, basic(c)).retrieve().body(Map.class));
            List<Map<String, Object>> items = pays == null || !(pays.get("items") instanceof List<?>) ? List.of() : (List<Map<String, Object>>) pays.get("items");
            boolean paid = !items.isEmpty() && "captured".equals(String.valueOf(items.get(0).get("status")));
            return new PayState(paid, false, paid ? String.valueOf(items.get(0).get("id")) : null);
        }
        Map<String, Object> r = call(c, () -> http.get().uri("/payment_links/{id}", orderId).header(HttpHeaders.AUTHORIZATION, basic(c)).retrieve().body(Map.class));
        if (r == null) throw new GatewayException(GatewayException.UNAVAILABLE);
        boolean paid = "paid".equals(String.valueOf(r.get("status")));
        String ref = null;
        if (paid && r.get("payments") instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> m && m.get("payment_id") != null) ref = m.get("payment_id").toString();
        return new PayState(paid && ref != null, false, ref);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Refund refund(Credentials c, String paymentId, long amountMinor) {
        Map<String, Object> r = call(c, () -> http.post().uri("/payments/{id}/refund", paymentId).header(HttpHeaders.AUTHORIZATION, basic(c))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("amount", amountMinor)).retrieve().body(Map.class));
        if (r == null || r.get("id") == null) throw new GatewayException(GatewayException.UNAVAILABLE);
        return new Refund(r.get("id").toString(), String.valueOf(r.get("status")));
    }

    /**
     * FIN-022: the settlement reconciliation report for one settlement day (GET /settlements/recon/combined, amounts in paise), grouped
     * by settlement id. shortcut: field names follow the public Razorpay docs and a local fake in the test, not a live sandbox; paging is
     * capped at 100 pages of 100 entries a day, upgrade when a clinic settles more than 10,000 entries a day.
     */
    @Override
    @SuppressWarnings("unchecked")
    public List<SettlementReport> fetchSettlementReports(Credentials c, LocalDate day) {
        Map<String, List<Map<String, Object>>> bySettlement = new LinkedHashMap<>();
        for (int page = 0; page < 100; page++) {
            int skip = page * 100;
            Map<String, Object> r = call(c, () -> http.get().uri("/settlements/recon/combined?year={y}&month={m}&day={d}&count=100&skip={s}",
                    day.getYear(), day.getMonthValue(), day.getDayOfMonth(), skip).header(HttpHeaders.AUTHORIZATION, basic(c)).retrieve().body(Map.class));
            List<Map<String, Object>> items = r == null || !(r.get("items") instanceof List<?>) ? List.of() : (List<Map<String, Object>>) r.get("items");
            for (Map<String, Object> it : items) {
                if (it.get("settlement_id") == null || it.get("entity_id") == null) continue;
                bySettlement.computeIfAbsent(it.get("settlement_id").toString(), k -> new ArrayList<>()).add(it);
            }
            if (items.size() < 100) break;
        }
        List<SettlementReport> out = new ArrayList<>();
        for (var e : bySettlement.entrySet()) {
            List<SettlementLine> lines = new ArrayList<>();
            long gross = 0, fees = 0, tax = 0;
            for (Map<String, Object> it : e.getValue()) {
                String type = String.valueOf(it.get("type"));
                String kind = "payment".equals(type) ? "payment" : "refund".equals(type) ? "refund" : "adjustment";
                long amount = num(it.get("amount"));
                if ("adjustment".equals(kind)) amount = num(it.get("credit")) - num(it.get("debit"));
                long fee = num(it.get("fee")), t = num(it.get("tax"));
                lines.add(new SettlementLine(it.get("entity_id").toString(), kind, amount, fee, t));
                gross += "refund".equals(kind) ? -amount : amount;
                fees += fee;
                tax += t;
            }
            out.add(new SettlementReport(provider(), e.getKey(), day, currency(), gross, fees, tax, gross - fees - tax, List.copyOf(lines)));
        }
        return out;
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    /** 401/403 = the keys are wrong; anything else (5xx, timeout, open breaker) = the gateway is unavailable. */
    private static <T> T call(Credentials c, java.util.function.Supplier<T> request) {
        if (c == null || c.keyId() == null || c.keyId().isBlank() || c.keySecret() == null || c.keySecret().isBlank()) {
            throw new GatewayException(GatewayException.INVALID_CREDENTIALS);
        }
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            throw new GatewayException(s == 401 || s == 403 ? GatewayException.INVALID_CREDENTIALS : GatewayException.UNAVAILABLE);
        } catch (GatewayException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new GatewayException(GatewayException.UNAVAILABLE);
        }
    }

    private static String basic(Credentials c) {
        return "Basic " + Base64.getEncoder().encodeToString((c.keyId() + ":" + c.keySecret()).getBytes(StandardCharsets.UTF_8));
    }
}
