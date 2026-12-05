package com.nabd.hms.auth;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-012: the real issuer of the break_glass step-up token (/auth/mfa/verify target=break_glass), its single use, the
 * activated/ended events, and the owner putting a removed emergency access back. */
class Plt012BreakGlassStepUpApiTest extends ApiTestBase {

    private static final String REASON = "Collapsed in waiting room, unknown history";

    private String mfaLogin(SeededTenant t, SeededStaff s) {
        ResponseEntity<Map> l = http.postForEntity(url("/v1/auth/login"), jsonBody(Map.of("tenantSlug", t.slug(), "email", s.email(), "pin", STAFF_PIN)), Map.class);
        ResponseEntity<Map> v = http.postForEntity(url("/v1/auth/mfa/verify"), jsonBody(Map.of("challengeId", l.getBody().get("challengeId"), "code", currentTotpCode())), Map.class);
        assertThat(v.getStatusCode()).as("mfa: %s", v.getBody()).isEqualTo(HttpStatus.OK);
        return (String) v.getBody().get("accessToken");
    }

    private ResponseEntity<Map> mint(String access, String target) {
        return exchange("/v1/auth/mfa/verify", HttpMethod.POST,
                authedJsonBody(access, Map.of("challengeId", "", "code", currentTotpCode(), "target", target)), Map.class);
    }

    private ResponseEntity<Map> activate(String access, String stepUp) {
        return exchange("/v1/auth/break-glass/activate", HttpMethod.POST,
                authedJsonBodyWithHeader(access, "X-Step-Up-Token", stepUp, Map.of("reasonCode", "unconscious_patient", "reasonText", REASON, "patientId", seedBreakGlassPatient(access).toString())), Map.class);
    }

    @Test
    void issuedTokenOpensExactlyOneGrantAndOnlyForSomeoneWhoMayActivate() {
        SeededTenant t = seedTenant();
        SeededStaff doc = seedStaff(t, seedBreakGlassDoctorRole(t.id()), "doc@a.com", "+919400001001", true);
        String token = mfaLogin(t, doc);

        ResponseEntity<Map> m = mint(token, "break_glass");
        assertThat(m.getStatusCode()).as("mint: %s", m.getBody()).isEqualTo(HttpStatus.OK);
        String stepUp = (String) m.getBody().get("stepUpToken");

        // the issued token is refused at the ordinary step-up gates (purpose is break_glass, not step_up)
        assertThat(exchange("/v1/staff/" + UUID.randomUUID() + "/suspend", HttpMethod.POST,
                authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, Map.of()), Map.class).getStatusCode().value()).isIn(403, 404);

        ResponseEntity<Map> a = activate(token, stepUp);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID grantId = UUID.fromString((String) a.getBody().get("grantId"));
        // single use: the same confirmation cannot open a second grant, even after the first ended
        assertThat(exchange("/v1/auth/break-glass/" + grantId + "/deactivate", HttpMethod.POST, authedJsonBody((String) a.getBody().get("accessToken"), Map.of()), Void.class)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<Map> replay = activate(token, stepUp);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(replay.getBody().toString()).contains("step-up-required");

        List<String> events = inTenantTx(t.id(), () -> jdbc.queryForList("SELECT event_type || ' ' || payload::text FROM outbox_events WHERE aggregate_id = ? " +
                "AND event_type IN ('iam.break_glass.activated.v1','iam.break_glass.ended.v1')", String.class, grantId));
        assertThat(events).hasSize(2).noneMatch(e -> e.contains("Collapsed"));
        assertThat(events).anyMatch(e -> e.startsWith("iam.break_glass.ended.v1") && e.contains("manual"));
    }

    @Test
    void aStaffMemberWithoutClinicalBreakGlassCannotMintTheToken() {
        SeededTenant t = seedTenant();
        UUID rec = seedRole(t.id(), "Receptionist", false, new ModuleGrant("queue", true, true, true, false, false, false, false));
        String token = mfaLogin(t, seedStaff(t, rec, "rec@a.com", "+919400001002", true));
        assertThat(mint(token, "break_glass").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(mint(token, "some-object").getStatusCode()).isEqualTo(HttpStatus.OK); // ordinary targets are unchanged
    }

    @Test
    void ownerRestoresARemovedEmergencyAccess() {
        SeededTenant t = seedTenant();
        UUID ownerRole = seedRole(t.id(), "Owner", true, new ModuleGrant("staff", true, true, true, true, true, true, true));
        String ownerToken = loginAndGetAccessToken(seedStaff(t, ownerRole, "own@a.com", "+919400001003", false));
        SeededStaff doc = seedStaff(t, seedBreakGlassDoctorRole(t.id()), "doc2@a.com", "+919400001004", false);
        String docToken = loginAndGetAccessToken(doc);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET break_glass_revoked_at = now() WHERE id = ?", doc.id()));

        ResponseEntity<Map> list = exchange("/v1/break-glass/removed", HttpMethod.GET, authed(ownerToken), Map.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map<String, Object>>) list.getBody().get("items")).singleElement().satisfies(i -> assertThat(i).containsEntry("staffId", doc.id().toString()));

        // not staff:edit: refused, on both endpoints
        assertThat(exchange("/v1/break-glass/removed", HttpMethod.GET, authed(docToken), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/break-glass/removed/" + doc.id() + "/restore", HttpMethod.POST, authedJsonBody(docToken, Map.of()), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // another clinic's owner cannot restore it (404, nothing changes)
        SeededTenant other = seedTenant();
        UUID otherOwnerRole = seedRole(other.id(), "Owner", true, new ModuleGrant("staff", true, true, true, true, true, true, true));
        String otherToken = loginAndGetAccessToken(seedStaff(other, otherOwnerRole, "own@b.com", "+919400001005", false));
        assertThat(exchange("/v1/break-glass/removed/" + doc.id() + "/restore", HttpMethod.POST, authedJsonBody(otherToken, Map.of()), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT break_glass_revoked_at IS NOT NULL FROM staff WHERE id = ?", Boolean.class, doc.id()))).isTrue();

        assertThat(exchange("/v1/break-glass/removed/" + doc.id() + "/restore", HttpMethod.POST, authedJsonBody(ownerToken, Map.of()), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(exchange("/v1/break-glass/removed/" + doc.id() + "/restore", HttpMethod.POST, authedJsonBody(ownerToken, Map.of()), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'staff.break_glass_restored' AND entity_id = ?", Integer.class, doc.id()))).isEqualTo(1);
        assertThat(activateBreakGlass(loginAndGetAccessToken(doc), REASON, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }
}
