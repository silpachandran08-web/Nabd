package com.nabd.comms.email;

import com.nabd.comms.provider.Provider;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * COM-029.1: POST {base-url}/email with {reference, from:{name,address}, to, subject, html, text}; 2xx {"id"} = accepted (SES MessageId), 429 =
 * rate limited, 5xx / I/O / unreadable answer = transient, other 4xx = rejected. Webhook = an SES event published through SNS.
 * shortcut: a neutral JSON contract to an in-region HTTPS relay in front of SES (no AWS SDK, no SigV4 here); a direct SigV4 client is the
 * upgrade when ops would rather not run the relay. The body is never logged.
 */
public class HttpEmailProvider implements EmailProvider {

    private final String name;
    private final RestClient http;
    private final String apiKey;
    private final ObjectMapper json;
    private final SnsVerifier sns;

    public HttpEmailProvider(String name, String baseUrl, String apiKey, ObjectMapper json, Set<String> allowedTopics, Duration snsMaxAge) {
        this(name, baseUrl, apiKey, json, allowedTopics, HttpEmailProvider::fetchCertificate, Clock.systemUTC(), snsMaxAge);
    }

    HttpEmailProvider(String name, String baseUrl, String apiKey, ObjectMapper json, Set<String> allowedTopics, Function<String, X509Certificate> certs,
                      Clock clock, Duration snsMaxAge) {
        var f = new JdkClientHttpRequestFactory();
        f.setReadTimeout(Duration.ofSeconds(10));
        this.name = name;
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
        this.apiKey = apiKey;
        this.json = json;
        this.sns = new SnsVerifier(certs, allowedTopics, clock, snsMaxAge);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Provider.SendResult send(EmailRequest r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", r.messageId().toString());
        body.put("from", Map.of("name", r.fromName(), "address", r.fromAddress()));
        body.put("to", r.to());
        body.put("subject", r.subject());
        body.put("html", r.html());
        body.put("text", r.text());
        try {
            JsonNode res = http.post().uri("/email").header("Authorization", "Bearer " + apiKey).contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsString(body)).retrieve().body(JsonNode.class);
            String id = res == null ? null : res.path("id").asString(null);
            return id == null || id.isBlank() ? new Provider.Transient("no_id") : new Provider.Accepted(id);
        } catch (HttpClientErrorException.TooManyRequests e) {
            return new Provider.RateLimited("429");
        } catch (HttpClientErrorException e) {
            return new Provider.Rejected("http_" + e.getStatusCode().value());
        } catch (HttpServerErrorException e) {
            return new Provider.Transient("http_" + e.getStatusCode().value());
        } catch (RestClientException e) {
            return new Provider.Transient("io");
        }
    }

    @Override
    public boolean authentic(byte[] body) {
        try {
            return sns.verify(json.readTree(body));
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public List<Event> parseEvents(byte[] body) {
        JsonNode env;
        JsonNode msg;
        try {
            env = json.readTree(body);
            if (!"Notification".equals(env.path("Type").asString(""))) {
                if (env.hasNonNull("Type")) {
                    return List.of(); // subscription handshake: ops confirm it in the SNS console, nothing to store
                }
                throw new IllegalArgumentException("not an SNS message");
            }
            msg = json.readTree(env.path("Message").asString(""));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("not json");
        }
        String id = msg.path("mail").path("messageId").asString("");
        if (id.isBlank() || id.length() > 100) {
            throw new IllegalArgumentException("no id");
        }
        List<Event> out = new ArrayList<>();
        switch (msg.path("notificationType").asString("")) {
            case "Delivery" -> out.add(new Event(id, "delivered", null));
            case "Bounce" -> {
                if ("Permanent".equals(msg.path("bounce").path("bounceType").asString(""))) { // transient bounces are retried by the provider
                    msg.path("bounce").path("bouncedRecipients").forEach(n -> out.add(new Event(id, "hard_bounce", n.path("emailAddress").asString(null))));
                }
            }
            case "Complaint" -> msg.path("complaint").path("complainedRecipients").forEach(n -> out.add(new Event(id, "complaint", n.path("emailAddress").asString(null))));
            default -> { }
        }
        return out;
    }

    private static X509Certificate fetchCertificate(String url) {
        try {
            var res = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
                    .send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofByteArray());
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(res.body()));
        } catch (Exception e) {
            throw new IllegalStateException("signing certificate unavailable", e);
        }
    }
}
