package com.nabd.hms.queue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-051: the owner's aggregator opt-in (default off, owner only, idempotent, audited, event) and Core's profile for the Edge index. */
class Acc051AggregatorListingApiTest extends BookingRequestTestBase {

    ResponseEntity<Map> put(String token, boolean listed) {
        return exchange("/v1/aggregator/listing", HttpMethod.PUT, authedJsonBody(token, Map.of("listed", listed)), Map.class);
    }

    int events(UUID tenant) {
        return su().queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'organization.listing.changed.v1'", Integer.class, tenant);
    }

    @Test
    void defaultsToNotListed_andOwnerOptsInAndOut_withAuditAndEvent() {
        Clinic c = clinic();
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody()).containsEntry("listed", false);

        var on = put(c.staffToken(), true);
        assertThat(on.getStatusCode().value()).isEqualTo(200);
        assertThat(on.getBody()).containsEntry("listed", true);
        assertThat(on.getBody().get("effectiveBy")).isNotNull();
        assertThat(events(c.tenant().id())).isEqualTo(1);

        assertThat(put(c.staffToken(), true).getBody()).containsEntry("listed", true); // idempotent: no second event
        assertThat(events(c.tenant().id())).isEqualTo(1);

        assertThat(put(c.staffToken(), false).getBody()).containsEntry("listed", false);
        assertThat(events(c.tenant().id())).isEqualTo(2);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'aggregator.listing.changed'", Integer.class, c.tenant().id())).isEqualTo(2);
        assertThat(su().queryForObject("SELECT envelope->'data'->>'listed' FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'organization.listing.changed.v1' ORDER BY id DESC LIMIT 1",
                String.class, c.tenant().id())).isEqualTo("false");
    }

    @Test
    void onlyTheOwnerMayChangeIt_andViewersMaySeeNothing() {
        Clinic c = clinic();
        UUID role = seedRole(c.tenant().id(), "Manager-" + UUID.randomUUID(), false, fullGrant("setup"));
        String manager = loginAndGetAccessToken(seedStaff(c.tenant(), role, "m" + UUID.randomUUID() + "@a.com", phone(), false));
        var r = put(manager, true);
        assertThat(r.getStatusCode().value()).isEqualTo(403);
        assertThat(events(c.tenant().id())).isZero();
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(manager), Map.class).getStatusCode().value()).isEqualTo(200);

        String viewer = viewerToken(c);
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(viewer), Map.class).getStatusCode().value()).isEqualTo(403);
        assertThat(put(viewer, true).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.PUT, authedJsonBody(c.staffToken(), Map.of()), Map.class).getStatusCode().value()).isIn(400, 422);
    }

    @Test
    void profileIsEmptyUntilListed_thenNamesTheDoctors_andNeverCrossesClinics() {
        Clinic a = clinic(), b = clinic();
        var off = exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class);
        assertThat(off.getBody()).containsEntry("listed", false);
        assertThat((List) off.getBody().get("doctors")).isEmpty();

        put(a.staffToken(), true);
        var on = exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody();
        assertThat(on).containsEntry("listed", true);
        assertThat((List<Map>) on.get("doctors")).hasSize(1);
        assertThat(((List<Map>) on.get("doctors")).get(0).get("doctorId")).isEqualTo(a.doctorId().toString());
        assertThat(on.keySet()).doesNotContain("patients", "phone", "email");
        assertThat(on.get("bookingSlug")).isNull(); // ACC-050: no published booking page yet, so the result is not bookable online
        su().update("INSERT INTO branded_sites (tenant_id, slug, doctors_shown, status) VALUES (?, ?, ARRAY[?]::uuid[], 'published')", a.tenant().id(), "acc050-" + a.tenant().id().toString().substring(0, 8), a.doctorId());
        assertThat(exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody().get("bookingSlug").toString()).startsWith("acc050-");

        // B never opted in, and A's edge identity cannot read B's profile
        assertThat(exchange(b.base() + "/aggregator-profile", HttpMethod.GET, authed(b.edgeToken()), Map.class).getBody()).containsEntry("listed", false);
        assertThat(exchange(b.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getStatusCode().value()).isEqualTo(403);
    }
}
