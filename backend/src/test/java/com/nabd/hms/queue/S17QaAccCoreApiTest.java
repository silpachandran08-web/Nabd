package com.nabd.hms.queue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** W17 QA-B ACC-048/050 Core side: the internal my-appointments and aggregator-profile routes only answer a service identity for its own clinic. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S17QaAccCoreApiTest extends BookingRequestTestBase {

    private static final String HASH = "a".repeat(64);

    @Test
    void internalRoutesRejectNoTokenStaffTokenAndOtherClinics() {
        Clinic a = clinic(), b = clinic();
        for (String path : List.of("/my-appointments/" + HASH + "?scope=upcoming", "/aggregator-profile")) {
            assertThat(http.exchange(url(a.base() + path), HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), String.class).getStatusCode().value()).as("no token " + path).isEqualTo(401);
            assertThat(exchange(a.base() + path, HttpMethod.GET, authed(a.staffToken()), String.class).getStatusCode().value()).as("staff token " + path).isIn(401, 403);
            assertThat(exchange(a.base() + path, HttpMethod.GET, authed(b.edgeToken()), String.class).getStatusCode().value()).as("other clinic identity " + path).isEqualTo(403);
        }
        assertThat(exchange(a.base() + "/my-appointments/short?scope=upcoming", HttpMethod.GET, authed(a.edgeToken()), String.class).getStatusCode().value()).isEqualTo(400);
        assertThat(exchange(a.base() + "/my-appointments/" + HASH.toUpperCase() + "?scope=upcoming", HttpMethod.GET, authed(a.edgeToken()), String.class).getStatusCode().value()).isEqualTo(400);
        assertThat(exchange(a.base() + "/my-appointments/" + HASH + "?scope=upcoming", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody().get("items")).isEqualTo(List.of());
    }

    @Test
    void bookingSlugIsOnlyThePublishedPageOfAListedClinic() {
        Clinic a = clinic();
        su().update("INSERT INTO branded_sites (tenant_id, slug, doctors_shown, status) VALUES (?, ?, ARRAY[?]::uuid[], 'draft')", a.tenant().id(), "s17draft-" + a.tenant().id().toString().substring(0, 8), a.doctorId());
        // not listed: nothing at all, not even the draft slug
        Map off = exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody();
        assertThat(off.get("bookingSlug")).isNull();
        assertThat(off).containsEntry("listed", false);
        exchange("/v1/aggregator/listing", HttpMethod.PUT, authedJsonBody(a.staffToken(), Map.of("listed", true)), Map.class);
        Map on = exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody();
        assertThat(on).containsEntry("listed", true);
        assertThat(on.get("bookingSlug")).as("a draft page is not bookable").isNull();
        su().update("UPDATE branded_sites SET status = 'published' WHERE tenant_id = ?", a.tenant().id());
        assertThat(exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody().get("bookingSlug").toString()).startsWith("s17draft-");
        // opting out hides the slug again
        exchange("/v1/aggregator/listing", HttpMethod.PUT, authedJsonBody(a.staffToken(), Map.of("listed", false)), Map.class);
        assertThat(exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody().get("bookingSlug")).isNull();
    }
}
