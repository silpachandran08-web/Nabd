package com.nabd.hms.organization.hospitalmodule;

import com.nabd.hms.platform.entitlements.PlanEntitlements;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** HOS-002: module modes, the entitlement and open-record guards, the MODULE_OFF gate, audit and event, tenant isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Hos002HospitalModuleApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired PlanEntitlements planEntitlements;

    private record Clinic(SeededTenant tenant, String token) {
    }

    @BeforeEach
    void resetOpen() {
        Hos002OpenIpd.OPEN.set(0);
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@a.com", "+9195" + (10000000 + (int) (Math.random() * 89999999)), false);
        return new Clinic(t, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId"));
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> put(Clinic c, String module, String mode, UUID connection, String reason, boolean withStepUp) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("mode", mode);
        if (connection != null) body.put("partnerConnectionId", connection.toString());
        if (reason != null) body.put("reason", reason);
        return exchange("/v1/hospital/modules/" + module, HttpMethod.PUT,
                authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", withStepUp ? stepUp(c.token()) : null, body), Map.class);
    }

    private Map<String, Object> item(Clinic c, String module) {
        ResponseEntity<Map> r = exchange("/v1/hospital/modules", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return ((List<Map<String, Object>>) r.getBody().get("items")).stream().filter(i -> module.equals(i.get("module"))).findFirst().orElseThrow();
    }

    private void notInPlan(Clinic c, String module) {
        su().update("INSERT INTO master.tenant_feature_overrides (tenant_id, feature_code, state, reason) VALUES (?, ?, 'off', 'test: plan lacks it')",
                c.tenant().id(), "hospital_" + module);
        planEntitlements.evict(c.tenant().id());
    }

    @Test
    void ac1_nativeIsRefusedWhenThePlanLacksTheModule() throws Exception {
        Clinic c = clinic();
        assertThat(((List<?>) exchange("/v1/hospital/modules", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("items"))).hasSize(11);
        notInPlan(c, "ipd");
        assertThat(item(c, "ipd")).containsEntry("entitled", false).containsEntry("mode", "off");
        ResponseEntity<Map> r = put(c, "ipd", "native", null, "go live", true);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(r.getBody())).contains("MODULE_NOT_ENTITLED");
        assertThat(item(c, "ipd")).containsEntry("mode", "off");
        assertThat(item(c, "ot")).as("another module of the same clinic is unaffected").containsEntry("entitled", true);
    }

    @Test
    void ac2_leavingNativeIsRefusedWithTheOpenCount_thenAllowedWhenClosed() throws Exception {
        Clinic c = clinic();
        assertThat(put(c, "ipd", "native", null, "go live", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        Hos002OpenIpd.OPEN.set(3);
        ResponseEntity<Map> r = put(c, "ipd", "partner", UUID.randomUUID(), "move to partner HIS", true);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).containsEntry("code", "OPEN_RECORDS").containsEntry("openCount", 3);
        assertThat(put(c, "ipd", "off", null, "stop", true).getStatusCode()).as("off is a split too").isEqualTo(HttpStatus.CONFLICT);
        assertThat(item(c, "ipd")).as("nothing changed").containsEntry("mode", "native").containsEntry("version", 1);
        Hos002OpenIpd.OPEN.set(0);
        UUID conn = UUID.randomUUID();
        assertThat(put(c, "ipd", "partner", conn, "move to partner HIS", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(item(c, "ipd")).containsEntry("mode", "partner").containsEntry("partnerConnectionId", conn.toString());
    }

    @Test
    void validation_partnerNeedsAConnection_reasonStepUpAndModuleAreChecked_sameModeIsANoOp() throws Exception {
        Clinic c = clinic();
        assertThat(put(c, "radiology", "partner", null, "ris", true).getStatusCode()).isEqualTo(HttpStatus.valueOf(422));
        assertThat(put(c, "radiology", "native", null, "ris", false).getStatusCode()).as("step-up").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(c, "radiology", "native", null, " ", true).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c, "radiology", "bogus", null, "x", true).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(c, "pharmacy", "native", null, "x", true).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(put(c, "radiology", "native", null, "ris", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put(c, "radiology", "native", null, "again", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(item(c, "radiology")).containsEntry("version", 1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'organization.hospital_module.mode_changed'",
                Integer.class, c.tenant().id())).as("the repeat wrote no audit row").isEqualTo(1);
    }

    @Test
    void ac4_aModuleThatIsOffAnswersModuleOff_andNativeOpensIt() throws Exception {
        Clinic c = clinic();
        ResponseEntity<Map> off = exchange("/v1/emergency/ping", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(off.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(off.getBody())).contains("MODULE_OFF");
        assertThat(put(c, "er", "native", null, "open ER", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/emergency/ping", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put(c, "er", "partner", UUID.randomUUID(), "partner ER", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/emergency/ping", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).as("partner mode still shows the screens").isEqualTo(HttpStatus.OK);
    }

    @Test
    void ac5_auditRowAndEventRecordTheChange_andAnotherClinicIsUntouched() throws Exception {
        Clinic c = clinic();
        Clinic other = clinic();
        assertThat(put(c, "bloodbank", "native", null, "blood bank go live", true).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> row = su().queryForMap("SELECT before::text AS b, after::text AS a, actor_id FROM audit_log WHERE tenant_id = ? AND action = 'organization.hospital_module.mode_changed'", c.tenant().id());
        assertThat((String) row.get("b")).contains("\"mode\": \"off\"");
        assertThat((String) row.get("a")).contains("\"mode\": \"native\"").contains("blood bank go live");
        assertThat(row.get("actor_id")).isNotNull();
        Map<String, Object> ev = su().queryForMap("SELECT payload::text AS p FROM outbox_events WHERE tenant_id = ? AND event_type = 'organization.hospital_module.mode_changed.v1'", c.tenant().id());
        assertThat((String) ev.get("p")).contains("bloodbank").contains("\"oldMode\": \"off\"").contains("\"newMode\": \"native\"").doesNotContain("blood bank go live");
        assertThat(item(other, "bloodbank")).containsEntry("mode", "off");
        assertThat(su().queryForObject("SELECT count(*) FROM hospital_module_settings WHERE tenant_id = ?", Integer.class, other.tenant().id())).isZero();
    }
}
