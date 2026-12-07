package com.nabd.hms.queue;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W15 QA-A, ACC-051 core side: cases L51-01..07. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W15QaAAggregatorListingApiTest extends BookingRequestTestBase {

    private ResponseEntity<Map> put(String token, Object body) {
        return exchange("/v1/aggregator/listing", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private int events(UUID t) {
        return su().queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'organization.listing.changed.v1'", Integer.class, t);
    }

    private int audits(UUID t) {
        return su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'aggregator.listing.changed'", Integer.class, t);
    }

    @Test
    void L51_01_unauthenticatedGetAndPutAre401() {
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, null, Map.class).getStatusCode().value()).isEqualTo(401);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.PUT, new HttpEntity<>("{\"listed\":true}", h), Map.class).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void L51_02_oneClinicsSwitchNeverTouchesAnother() {
        Clinic a = clinic(), b = clinic();
        assertThat(put(a.staffToken(), Map.of("listed", true)).getStatusCode().value()).isEqualTo(200);
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(b.staffToken()), Map.class).getBody()).containsEntry("listed", false);
        assertThat(events(b.tenant().id())).isZero();
        assertThat(audits(b.tenant().id())).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'aggregator.listing.changed'", Integer.class, a.tenant().id())).isEqualTo(1);
    }

    @Test
    void L51_03_malformedBodiesAre4xxAndChangeNothing() {
        Clinic c = clinic();
        for (String body : new String[]{"{\"listed\":\"yes\"}", "{\"listed\":null}", "[]", "\"\"", "not json", ""}) {
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_JSON);
            h.setBearerAuth(c.staffToken());
            ResponseEntity<Map> r = exchange("/v1/aggregator/listing", HttpMethod.PUT, new HttpEntity<>(body, h), Map.class);
            assertThat(r.getStatusCode().is4xxClientError()).as("body '%s' -> %s %s", body, r.getStatusCode(), r.getBody()).isTrue();
        }
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody()).containsEntry("listed", false);
        assertThat(events(c.tenant().id())).isZero();
        assertThat(audits(c.tenant().id())).isZero();
    }

    @Test
    void L51_04_repeatedPutOfTheSameStateWritesOneEventAndOneAuditRow() {
        Clinic c = clinic();
        for (int i = 0; i < 3; i++) assertThat(put(c.staffToken(), Map.of("listed", true)).getBody()).containsEntry("listed", true);
        assertThat(events(c.tenant().id())).isEqualTo(1);
        assertThat(audits(c.tenant().id())).isEqualTo(1);
        Object changedAt = put(c.staffToken(), Map.of("listed", true)).getBody().get("changedAt");
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody().get("changedAt")).isEqualTo(changedAt);
        // delisting twice: one more event only
        put(c.staffToken(), Map.of("listed", false));
        put(c.staffToken(), Map.of("listed", false));
        assertThat(events(c.tenant().id())).isEqualTo(2);
    }

    @Test
    void L51_05_auditAndEventCarryNoPersonalData() {
        Clinic c = clinic();
        put(c.staffToken(), Map.of("listed", true));
        String audit = su().queryForObject("SELECT coalesce(string_agg(coalesce(after::text,'') || coalesce(before::text,''), ' '), '') FROM audit_log WHERE tenant_id = ? AND action = 'aggregator.listing.changed'", String.class, c.tenant().id());
        String event = su().queryForObject("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'organization.listing.changed.v1'", String.class, c.tenant().id());
        assertThat(audit + event).doesNotContain("Asha").doesNotContain("Bina").doesNotContain("@a.com").doesNotContain("+91");
    }

    @Test
    void L51_06_aSetupEditorWhoIsNotTheOwnerChangesNothing() {
        Clinic c = clinic();
        UUID role = seedRole(c.tenant().id(), "Mgr-" + UUID.randomUUID(), false, fullGrant("setup"));
        String mgr = loginAndGetAccessToken(seedStaff(c.tenant(), role, "m" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(put(mgr, Map.of("listed", true)).getStatusCode().value()).isEqualTo(403);
        assertThat(put(mgr, Map.of("listed", false)).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody()).containsEntry("listed", false);
        assertThat(events(c.tenant().id())).isZero();
        assertThat(audits(c.tenant().id())).isZero();
        // a role that holds setup:view only cannot even PUT (no setup:edit)
        UUID viewRole = seedRole(c.tenant().id(), "SetupView-" + UUID.randomUUID(), false, new ModuleGrant("setup", true, false, false, false, false, false, false));
        String sv = loginAndGetAccessToken(seedStaff(c.tenant(), viewRole, "sv" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(exchange("/v1/aggregator/listing", HttpMethod.GET, authed(sv), Map.class).getStatusCode().value()).isEqualTo(200);
        assertThat(put(sv, Map.of("listed", true)).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void L51_07_theInternalProfileNeedsTheEdgeIdentityForThatClinic() {
        Clinic a = clinic(), b = clinic();
        put(a.staffToken(), Map.of("listed", true));
        assertThat(exchange(a.base() + "/aggregator-profile", HttpMethod.GET, null, Map.class).getStatusCode().value()).isEqualTo(401);
        assertThat(exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.staffToken()), Map.class).getStatusCode().value()).as("a staff token is not an internal identity").isIn(401, 403);
        assertThat(exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(b.edgeToken()), Map.class).getStatusCode().value()).isEqualTo(403);
        // the listed profile exposes no patient or contact data
        Map p = exchange(a.base() + "/aggregator-profile", HttpMethod.GET, authed(a.edgeToken()), Map.class).getBody();
        assertThat(p.toString()).doesNotContain("Asha").doesNotContain("Bina").doesNotContain("@a.com");
    }
}
