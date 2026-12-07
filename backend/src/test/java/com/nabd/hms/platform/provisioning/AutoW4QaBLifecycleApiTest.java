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

/** Wave 4 QA-B PLT-062 (cell side): the owner is told exactly once per real transition, never on a replay or a refused move. */
@SuppressWarnings("rawtypes")
class AutoW4QaBLifecycleApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private ResponseEntity<Map> post(UUID key, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(InternalTestTokens.mint(encoder, "control-plane", Map.of("scp", List.of("tenants:provision"))));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", key.toString());
        return exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private SeededTenant clinic(boolean withTemplate) {
        SeededTenant clinic = seedTenant();
        seedStaff(clinic, seedFullAccessRole(clinic.id()), "qab-" + UUID.randomUUID() + "@a.com", "+919300" + (100000 + (int) (Math.random() * 899999)), false);
        if (withTemplate) {
            inTenantTx(clinic.id(), () -> jdbc.update("""
                    INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                    VALUES (?, 'tenant_status_changed', ?, 'en', 'UTILITY', 'Nabd', 'Your Nabd clinic account is now {{1}}.', 1, 'approved')
                    """, clinic.id(), "tsc_" + clinic.id().toString().substring(0, 8)));
        }
        return clinic;
    }

    private int told(SeededTenant c) {
        return inTenantTx(c.id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE purpose = 'tenant_status_changed' AND subject_id = ?", Integer.class, c.id()));
    }

    private ResponseEntity<Map> move(SeededTenant c, String to, List<String> approvers) {
        return post(UUID.randomUUID(), "/internal/v1/tenants/" + c.id() + "/lifecycle", Map.of("to", to, "reason", "qa", "approvedBy", approvers));
    }

    // N01 + N02
    @Test
    void ownerToldOncePerTransition_newKeyForTheSameMoveIs409AndTellsNobody() {
        SeededTenant c = clinic(true);
        assertThat(move(c, "suspended", List.of("op-a", "op-b")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(told(c)).isEqualTo(1);
        assertThat(move(c, "suspended", List.of("op-a", "op-b")).getStatusCode()).as("same move, new key").isEqualTo(HttpStatus.CONFLICT);
        assertThat(told(c)).isEqualTo(1);
        ResponseEntity<Map> back = move(c, "active", List.of("op-a", "op-b"));
        assertThat(back.getStatusCode()).as("%s", back.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(told(c)).as("reactivation is not notified by design (OWNER_NOTIFIED = suspended, offboarding)").isEqualTo(1);
    }

    // N03
    @Test
    void theSameOperatorWrittenTwoWaysIsStillOneOperator() {
        SeededTenant c = clinic(true);
        for (List<String> pair : List.of(List.of("op-a", "op-a "), List.of("op-a", "OP-A"), List.of("op-a", " op-a"))) {
            ResponseEntity<Map> r = move(c, "suspended", pair);
            assertThat(r.getStatusCode()).as("approvedBy %s", pair).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        }
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, c.id())).isEqualTo("active");
        assertThat(told(c)).isZero();
        assertThat(move(c, "suspended", List.of("op-a", "")).getStatusCode()).as("blank second approver").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    // N04
    @Test
    void noTemplateStillSuspendsAndAnUnknownTenantIs404() {
        SeededTenant c = clinic(false);
        ResponseEntity<Map> r = move(c, "suspended", List.of("op-a", "op-b"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, c.id())).isEqualTo("suspended");
        ResponseEntity<Map> unknown = post(UUID.randomUUID(), "/internal/v1/tenants/" + UUID.randomUUID() + "/lifecycle",
                Map.of("to", "suspended", "reason", "qa", "approvedBy", List.of("op-a", "op-b")));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
