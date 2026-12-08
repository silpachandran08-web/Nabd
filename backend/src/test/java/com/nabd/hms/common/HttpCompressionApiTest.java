package com.nabd.hms.common;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** P-02: JSON bodies over 2 KB are gzipped when the client asks; clients that do not ask get identity. SSE: RealtimeSseApiTest. */
class HttpCompressionApiTest extends ApiTestBase {

    final HttpClient client = HttpClient.newHttpClient();

    @Test
    void largeJsonIsGzippedOnlyWhenTheClientAcceptsIt() throws Exception {
        String market = "GZ-" + UUID.randomUUID();
        String billing = platformLoginAndGetAccessToken(seedOperator("bl-" + UUID.randomUUID() + "@nabd.internal", "billing", false));
        for (int i = 0; i < 10; i++) { // ten plans in one market: comfortably past min-response-size
            Map<String, Object> b = new HashMap<>(Map.of("code", "gz-" + i + "-" + UUID.randomUUID(), "name", "Compression plan " + i,
                    "monthlyPriceCents", 150000, "currency", "AED", "active", true, "market", market,
                    "modules", List.of("queue_eta", "whatsapp_booking", "emr_erx", "billing"), "limits", Map.of("seats", 15, "branches", 3)));
            assertThat(exchange("/v1/platform/plans", HttpMethod.POST, authedJsonBody(billing, b), Map.class)
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        URI uri = URI.create(url("/v1/plans/catalogue?market=" + market));

        HttpResponse<byte[]> plain = client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(plain.body().length).as("fixture must exceed min-response-size").isGreaterThan(2048);

        HttpResponse<byte[]> gz = client.send(HttpRequest.newBuilder(uri).header("Accept-Encoding", "gzip").build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(gz.statusCode()).isEqualTo(200);
        assertThat(gz.headers().firstValue("Content-Encoding")).hasValue("gzip");
        assertThat(gz.body().length).isLessThan(plain.body().length / 2);
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz.body()))) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(new String(plain.body(), StandardCharsets.UTF_8));
        }
    }
}
