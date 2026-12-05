package com.nabd.hms.queue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-047: owner settings for the branded booking page, and the Edge's slug lookup (tenant isolation, published only, shown doctors only). */
class Acc047BrandedSiteApiTest extends BookingRequestTestBase {

    Map<String, Object> body(Clinic c, String slug, boolean published) {
        Map<String, Object> m = new HashMap<>();
        m.put("slug", slug);
        m.put("logoUrl", "https://cdn.example/logo.png");
        m.put("theme", Map.of("primary", "#112233"));
        m.put("introText", "Welcome");
        m.put("doctorsShown", List.of(c.doctorId().toString()));
        m.put("languages", List.of("en", "hi"));
        m.put("allowedEmbedOrigins", List.of("https://clinic.example"));
        m.put("published", published);
        return m;
    }

    ResponseEntity<Map> put(Clinic c, Map<String, Object> b) {
        return exchange("/v1/booking-page", HttpMethod.PUT, authedJsonBody(c.staffToken(), b), Map.class);
    }

    ResponseEntity<Map> lookup(String token, String slug) {
        return exchange("/internal/v1/sites/" + slug, HttpMethod.GET, authed(token), Map.class);
    }

    @Test
    void ownerSavesAndReadsTheSettings_andAuditIsWritten() {
        Clinic c = clinic();
        String slug = "clinic-" + UUID.randomUUID().toString().substring(0, 8);
        var empty = exchange("/v1/booking-page", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody();
        assertThat(((Map) empty.get("site")).get("configured")).isEqualTo(false);
        assertThat((List) empty.get("selectableDoctors")).hasSize(1);

        var r = put(c, body(c, slug, true));
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        Map site = (Map) r.getBody().get("site");
        assertThat(site).containsEntry("slug", slug).containsEntry("published", true).containsEntry("domainStatus", "none");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'booking_page.updated'", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    @Test
    void validationRefusesBadInput() {
        Clinic c = clinic();
        String slug = "v-" + UUID.randomUUID().toString().substring(0, 8);
        for (var bad : List.<Map<String, Object>>of(
                with(body(c, "Bad Slug", true)),
                with(body(c, slug, true), "allowedEmbedOrigins", List.of("https://*.example.com")),
                with(body(c, slug, true), "allowedEmbedOrigins", List.of("https://clinic.example/path")),
                with(body(c, slug, true), "allowedEmbedOrigins", List.of("http://clinic.example")),
                with(body(c, slug, true), "theme", Map.of("primary", "red")),
                with(body(c, slug, true), "logoUrl", "http://cdn.example/logo.png"),
                with(body(c, slug, true), "languages", List.of("xx")),
                with(body(c, slug, true), "doctorsShown", List.of(UUID.randomUUID().toString())),
                with(body(c, slug, true), "doctorsShown", List.of()),
                with(body(c, slug, true), "customDomain", "not a host"))) {
            assertThat(put(c, bad).getStatusCode().value()).as(bad.toString()).isEqualTo(422);
        }
        assertThat(put(c, with(body(c, slug, false), "doctorsShown", List.of())).getStatusCode().value()).as("a draft may have no doctors yet").isEqualTo(200);
    }

    static Map<String, Object> with(Map<String, Object> m, Object... kv) {
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void customDomainStartsPendingDnsAndTheOwnerCannotMarkItVerified() {
        Clinic c = clinic();
        var b = body(c, "d-" + UUID.randomUUID().toString().substring(0, 8), true);
        b.put("customDomain", "Book.Example.com");
        b.put("domainStatus", "active"); // not a request field: ignored or refused, never stored
        var r = put(c, b);
        assertThat(r.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat((Map) r.getBody().get("site")).containsEntry("customDomain", "book.example.com").containsEntry("domainStatus", "pending_dns");
        b.remove("customDomain");
        assertThat((Map) put(c, b).getBody().get("site")).containsEntry("domainStatus", "none");
    }

    @Test
    void settingsNeedSetupEdit() {
        Clinic c = clinic();
        String viewer = viewerToken(c);
        assertThat(exchange("/v1/booking-page", HttpMethod.GET, authed(viewer), Map.class).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange("/v1/booking-page", HttpMethod.PUT, authedJsonBody(viewer, body(c, "nope-nope", true)), Map.class).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void slugBelongsToOneClinicAndTheLookupNeverCrossesClinics() {
        Clinic a = clinic(), b = clinic();
        String slug = "iso-" + UUID.randomUUID().toString().substring(0, 8);
        assertThat(put(a, body(a, slug, true)).getStatusCode().value()).isEqualTo(200);

        assertThat(put(b, body(b, slug, true)).getStatusCode().value()).as("another clinic cannot take the slug").isEqualTo(409);
        assertThat(((Map) exchange("/v1/booking-page", HttpMethod.GET, authed(b.staffToken()), Map.class).getBody().get("site")).get("configured"))
                .as("B sees nothing of A's page").isEqualTo(false);

        var ok = lookup(a.edgeToken(), slug);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody()).containsEntry("tenantId", a.tenant().id().toString());
        assertThat((List<Map>) ok.getBody().get("doctors")).extracting(d -> d.get("doctorId")).containsExactly(a.doctorId().toString());
        assertThat(lookup(b.edgeToken(), slug).getStatusCode().value()).as("a service identity not named for that clinic: same 404 as unknown").isEqualTo(404);
        assertThat(lookup(a.edgeToken(), "no-such-page").getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void aDraftDoesNotResolveAndOnlyShownDoctorsAreServed() {
        Clinic c = clinic();
        String slug = "dr-" + UUID.randomUUID().toString().substring(0, 8);
        put(c, body(c, slug, false));
        assertThat(lookup(c.edgeToken(), slug).getStatusCode().value()).isEqualTo(404);
        put(c, body(c, slug, true));
        assertThat(lookup(c.edgeToken(), slug).getStatusCode().value()).isEqualTo(200);
        put(c, with(body(c, slug, false), "doctorsShown", List.of()));
        assertThat(lookup(c.edgeToken(), slug).getStatusCode().value()).as("unpublished again").isEqualTo(404);
    }

    @Test
    void staffTokenCannotUseTheInternalLookup() {
        Clinic c = clinic();
        put(c, body(c, "st-" + UUID.randomUUID().toString().substring(0, 8), true));
        assertThat(exchange("/internal/v1/sites/anything-here", HttpMethod.GET, authed(c.staffToken()), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }
}
