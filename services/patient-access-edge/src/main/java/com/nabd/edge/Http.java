package com.nabd.edge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** The only outbound HTTP of the Edge: Core (/internal/v1) and the Comms Gateway. Hard timeouts, no retries here. */
final class Http {

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
    private final Duration timeout;
    private final String token;

    Http(int timeoutMs, String token) {
        this.timeout = Duration.ofMillis(timeoutMs);
        this.token = token;
    }

    String get(String url) {
        return send(builder(url).GET().build());
    }

    String post(String url, String json) {
        return send(builder(url).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build());
    }

    /** Core's @Idempotent endpoints: the same key replays the stored answer instead of acting twice. */
    String post(String url, String json, String idempotencyKey) {
        return send(builder(url).header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(json)).build());
    }

    /** Comms' SMS endpoint authenticates with its own headers. */
    String post(String url, String json, java.util.Map<String, String> headers) {
        HttpRequest.Builder b = builder(url).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        headers.forEach(b::header);
        return send(b.build());
    }

    /** COM-047: raw bytes to the Comms Gateway's media intake (its own headers; the body is never logged). */
    String postBytes(String url, byte[] body, java.util.Map<String, String> headers) {
        HttpRequest.Builder b = builder(url).header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(b::header);
        return send(b.build());
    }

    String patch(String url, String json, String idempotencyKey) {
        return send(builder(url).header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json)).build());
    }

    private HttpRequest.Builder builder(String url) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout);
        if (!token.isBlank()) {
            b.header("Authorization", "Bearer " + token);
        }
        return b;
    }

    private String send(HttpRequest req) {
        try {
            HttpResponse<String> r = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) {
                throw new UpstreamStatusException(r.statusCode(), r.body());
            }
            return r.body();
        } catch (IOException e) {
            throw new UpstreamDown("upstream unreachable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** ACC-045: the upstream did not answer at all (connection refused, timeout). An outage, never a rule refusal. */
    static final class UpstreamDown extends IllegalStateException {
        UpstreamDown(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A non-2xx answer; the status lets a caller tell a rule refusal (409) from an outage. Same message as before. */
    static final class UpstreamStatusException extends IllegalStateException {
        final int status;
        /** Problem+json from Core (error codes only; never logged). */
        final String body;

        UpstreamStatusException(int status, String body) {
            super("upstream status " + status);
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }
}
