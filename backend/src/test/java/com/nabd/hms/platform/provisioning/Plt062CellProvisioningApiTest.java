package com.nabd.hms.platform.provisioning;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLT-062 cell side: the Control Plane saga's commands (create, steps, compensation, lifecycle) are idempotent on the
 * Idempotency-Key, refuse callers without the provisioner scope, and a suspend needs two distinct approvers.
 */
class Plt062CellProvisioningApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private String cp() {
        return InternalTestTokens.mint(encoder, "control-plane", Map.of("scp", List.of("tenants:provision")));
    }

    private ResponseEntity<Map> post(String token, UUID key, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) h.set("Idempotency-Key", key.toString());
        return exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private Map<String, Object> createBody(UUID id, String slug) {
        return Map.of("tenantId", id.toString(), "slug", slug, "name", "Saga Clinic " + slug, "region", "IN",
                "timezone", "Asia/Kolkata", "ownerContact", Map.of("name", "Owner One", "email", slug + "@saga.test", "mobile", "+919800000001"));
    }

    private int tenants(UUID id) {
        return su.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, id);
    }

    @Test
    void createIsIdempotentOnTheKeyAndTheReplayDoesNotMakeASecondTenant() {
        UUID id = UUID.randomUUID(), key = UUID.randomUUID();
        String slug = "saga-" + id.toString().substring(0, 8);
        ResponseEntity<Map> first = post(cp(), key, "/internal/v1/tenants", createBody(id, slug));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getBody().get("tenantId")).isEqualTo(id.toString());
        assertThat(tenants(id)).isEqualTo(1);

        // the response was lost; the saga retries with the same key
        ResponseEntity<Map> replay = post(cp(), key, "/internal/v1/tenants", createBody(id, slug));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(su.queryForObject("SELECT count(*) FROM tenants WHERE slug = ?", Integer.class, slug)).isEqualTo(1);

        // same key, other body: refused, not replayed
        assertThat(post(cp(), key, "/internal/v1/tenants", createBody(id, slug + "x")).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        // a new key for a taken slug
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", createBody(UUID.randomUUID(), slug)).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void onlyTheProvisionerScopeMayCallAndTheKeyIsRequired() {
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", UUID.randomUUID());
        UUID id = UUID.randomUUID();
        assertThat(post(edge, UUID.randomUUID(), "/internal/v1/tenants", createBody(id, "no-" + id.toString().substring(0, 8))).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(tenants(id)).isZero();
        assertThat(post(cp(), null, "/internal/v1/tenants", createBody(id, "nk-" + id.toString().substring(0, 8))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(tenants(id)).isZero();
    }

    @Test
    void stepsRunInOrderGoLiveAnnouncesTheProvisionedEventAndCompensationUndoesInReverse() {
        UUID id = UUID.randomUUID();
        String slug = "step-" + id.toString().substring(0, 8);
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", createBody(id, slug)).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        String base = "/internal/v1/tenants/" + id;
        for (String step : List.of("seed_presets", "invite_owner", "go_live")) {
            UUID key = UUID.randomUUID();
            ResponseEntity<Map> r = post(cp(), key, base + "/provisioning-steps/" + step, null);
            assertThat(r.getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody().get("status")).isEqualTo("done");
            // a retried step is answered from the log, it does not run twice
            assertThat(post(cp(), key, base + "/provisioning-steps/" + step, null).getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        }
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, id)).isEqualTo("trialing");
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'organization.tenant.provisioned.v1'",
                Integer.class, id)).isEqualTo(1);
        assertThat(post(cp(), UUID.randomUUID(), base + "/provisioning-steps/bogus", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // a clinic that went live is not undone by the saga: refused with 409 TENANT_LIVE (not a 500 from the audit/outbox foreign keys), still there
        for (String step : List.of("go_live", "create_tenant")) {
            assertThat(post(cp(), UUID.randomUUID(), base + "/compensations/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.CONFLICT);
        }
        assertThat(tenants(id)).isEqualTo(1);

        // a failure before go_live (it is the last step): the Control Plane undoes the cell steps, newest first
        UUID other = UUID.randomUUID();
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", createBody(other, "undo-" + other.toString().substring(0, 8))).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        String otherBase = "/internal/v1/tenants/" + other;
        for (String step : List.of("seed_presets", "invite_owner")) {
            assertThat(post(cp(), UUID.randomUUID(), otherBase + "/provisioning-steps/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
        }
        for (String step : List.of("invite_owner", "seed_presets", "create_tenant")) {
            UUID key = UUID.randomUUID();
            assertThat(post(cp(), key, otherBase + "/compensations/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
            assertThat(post(cp(), key, otherBase + "/compensations/" + step, null).getStatusCode()).as(step + " replay").isEqualTo(HttpStatus.OK);
        }
        assertThat(tenants(other)).isZero();
    }

    @Test
    void aBranchRunsCopyConfigFromItsSourceInTheSameBrandAndRegionAndAPlainClinicRefusesIt() {
        UUID src = UUID.randomUUID(), branch = UUID.randomUUID();
        String srcSlug = "src-" + src.toString().substring(0, 8), brSlug = "br-" + branch.toString().substring(0, 8);
        Map<String, Object> srcBody = createBody(src, srcSlug);
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", srcBody).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String srcBase = "/internal/v1/tenants/" + src;
        for (String step : List.of("seed_presets", "invite_owner", "go_live")) {
            assertThat(post(cp(), UUID.randomUUID(), srcBase + "/provisioning-steps/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
        }
        // a clinic that is not a branch has nothing to copy
        assertThat(post(cp(), UUID.randomUUID(), srcBase + "/provisioning-steps/copy_config", null).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);

        // the branch: same owner as the source brand, same region, config copied from the source
        Map<String, Object> brBody = new java.util.HashMap<>(createBody(branch, brSlug));
        brBody.put("ownerContact", srcBody.get("ownerContact"));
        brBody.put("branch", Map.of("sourceTenantId", src.toString(), "code", "B2", "address", "2 Branch Road", "copySections", List.of()));
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", brBody).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String brBase = "/internal/v1/tenants/" + branch;
        for (String step : List.of("seed_presets", "invite_owner", "copy_config", "go_live")) {
            UUID key = UUID.randomUUID();
            assertThat(post(cp(), key, brBase + "/provisioning-steps/" + step, null).getStatusCode()).as(step).isEqualTo(HttpStatus.OK);
            assertThat(post(cp(), key, brBase + "/provisioning-steps/" + step, null).getHeaders().getFirst("Idempotent-Replayed")).as(step).isEqualTo("true");
        }
        assertThat(su.queryForObject("SELECT t.brand_id = s.brand_id FROM tenants t, tenants s WHERE t.id = ? AND s.id = ?", Boolean.class, branch, src)).isTrue();

        // a branch in another region than its brand is refused
        UUID wrong = UUID.randomUUID();
        Map<String, Object> wrongBody = new java.util.HashMap<>(brBody);
        wrongBody.put("tenantId", wrong.toString());
        wrongBody.put("slug", "wr-" + wrong.toString().substring(0, 8));
        wrongBody.put("region", "SA");
        assertThat(post(cp(), UUID.randomUUID(), "/internal/v1/tenants", wrongBody).getStatusCode()).isIn(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(tenants(wrong)).isZero();
    }

    @Test
    void stepBeforeCreateIsOutOfOrder() {
        ResponseEntity<Map> r = post(cp(), UUID.randomUUID(), "/internal/v1/tenants/" + UUID.randomUUID() + "/provisioning-steps/seed_presets", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void suspendNeedsTwoApproversThenRevokesSessionsAndAnInvalidTransitionIs409() {
        SeededTenant clinic = seedTenant();
        SeededStaff staff = seedStaff(clinic, seedFullAccessRole(clinic.id()), "plt062-" + UUID.randomUUID() + "@a.com", "+919300062001", false);
        loginAndGetAccessToken(staff);
        inTenantTx(clinic.id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'tenant_status_changed', ?, 'en', 'UTILITY', 'Nabd', 'Your Nabd clinic account is now {{1}}.', 1, 'approved')
                """, clinic.id(), "tsc_" + clinic.id().toString().substring(0, 8)));
        String path = "/internal/v1/tenants/" + clinic.id() + "/lifecycle";
        String told = "SELECT count(*) FROM notification_requests WHERE purpose = 'tenant_status_changed' AND subject_id = ?";

        assertThat(post(cp(), UUID.randomUUID(), path, Map.of("to", "suspended", "reason", "non-payment", "approvedBy", List.of("op-a"))).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(post(cp(), UUID.randomUUID(), path, Map.of("to", "suspended", "reason", "non-payment", "approvedBy", List.of("op-a", "op-a"))).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, clinic.id())).isEqualTo("active");
        assertThat(inTenantTx(clinic.id(), () -> jdbc.queryForObject(told, Integer.class, clinic.id()))).as("a refused move tells nobody").isZero();

        UUID key = UUID.randomUUID();
        Map<String, Object> ok = Map.of("to", "suspended", "reason", "non-payment", "approvedBy", List.of("op-a", "op-b"));
        assertThat(post(cp(), key, path, ok).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, clinic.id())).isEqualTo("suspended");
        assertThat(su.queryForObject("SELECT count(*) FROM sessions WHERE tenant_id = ? AND revoked_at IS NULL", Integer.class, clinic.id())).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM sessions WHERE tenant_id = ? AND revoked_reason = 'tenant_suspended'", Integer.class, clinic.id()))
                .isPositive();

        // PLT-062 AC4: the owner is told once, by message, and the replay does not tell them again
        assertThat(inTenantTx(clinic.id(), () -> jdbc.queryForObject(told, Integer.class, clinic.id()))).isEqualTo(1);
        // the retry of the same command is a replay, not a second transition
        assertThat(post(cp(), key, path, ok).getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(inTenantTx(clinic.id(), () -> jdbc.queryForObject(told, Integer.class, clinic.id()))).isEqualTo(1);
        // a nonsense transition
        assertThat(post(cp(), UUID.randomUUID(), path, Map.of("to", "provisioning", "reason", "x", "approvedBy", List.of("op-a", "op-b"))).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }
}
