package com.nabd.hms.organization.offboarding;

import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-049: a legal hold stops the clinic-wide offboarding erasure, the block is audited once, and erasure resumes once the hold is released. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Plt049OffboardHoldApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired OffboardingJob job;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    @Test
    void blockedErasureIsAuditedOnce_andProceedsAfterRelease() throws Exception {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")),
                "plt049o-" + u + "@a.com", "+9197" + (50000000 + (int) (Math.random() * 9000000)), false);
        String token = loginAndGetAccessToken(owner);
        ResponseEntity<Map> hold = exchange("/v1/privacy/legal-holds", HttpMethod.POST, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp(token, "legal-hold:tenant"),
                Map.of("scope", "tenant", "reason", "Court matter")), Map.class);
        assertThat(hold.getStatusCode().is2xxSuccessful()).as(String.valueOf(hold.getBody())).isTrue();
        ResponseEntity<Map> off = exchange("/v1/setup/offboarding", HttpMethod.POST, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp(token, "offboarding"),
                Map.of("waiveExport", true, "reason", "Closing the practice")), Map.class);
        assertThat(off.getStatusCode().value()).isEqualTo(202);
        su().update("UPDATE offboarding_requests SET cooling_off_ends_at = now() - interval '1 minute' WHERE id = ?::uuid", off.getBody().get("requestId").toString());

        job.runOnce();
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM offboarding_requests WHERE id = ?::uuid", String.class, off.getBody().get("requestId").toString())).isEqualTo("cooling_off");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'dsr.erasure_blocked' AND entity_id = ?::uuid", Integer.class,
                t.id(), off.getBody().get("requestId").toString())).as("one audit row for repeated blocked passes").isEqualTo(1);

        ResponseEntity<Map> rel = exchange("/v1/privacy/legal-holds/" + hold.getBody().get("holdId") + "/release", HttpMethod.POST, authedJsonBody(token, Map.of("reason", "Matter closed")), Map.class);
        assertThat(rel.getStatusCode().is2xxSuccessful()).as(String.valueOf(rel.getBody())).isTrue();
        job.runOnce();
        assertThat(su().queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, t.id())).isEqualTo("offboarded");
        assertThat(su().queryForObject("SELECT erased_at IS NOT NULL FROM offboarding_requests WHERE id = ?::uuid", Boolean.class, off.getBody().get("requestId").toString())).isTrue();
    }
}
