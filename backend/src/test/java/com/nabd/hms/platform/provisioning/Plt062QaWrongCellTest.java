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
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-062 QA: a cell configured as 'in' refuses to create a clinic of another region's cell (data residency), and accepts its own. */
@TestPropertySource(properties = "app.cell=in")
class Plt062QaWrongCellTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private ResponseEntity<Map> create(UUID id, String region, String mobile) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(InternalTestTokens.mint(encoder, "control-plane", Map.of("scp", List.of("tenants:provision"))));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        String slug = "wc-" + id.toString().substring(0, 8);
        return exchange("/internal/v1/tenants", HttpMethod.POST, new HttpEntity<>(Map.of("tenantId", id.toString(), "slug", slug, "name", "Cell " + slug,
                "region", region, "timezone", "Asia/Kolkata", "ownerContact", Map.of("name", "O", "email", slug + "@qa.test", "mobile", mobile)), h), Map.class);
    }

    @Test
    void aClinicOfAnotherRegionsCellIsRefusedAndNeverCreatedHere() {
        UUID sa = UUID.randomUUID(), in = UUID.randomUUID();
        ResponseEntity<Map> wrong = create(sa, "SA", "+966500000001");
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(wrong.getBody().get("type"))).contains("WRONG_CELL");
        assertThat(su.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, sa)).isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM master.provisioning_command_log WHERE tenant_id = ?", Integer.class, sa)).isZero();
        assertThat(create(in, "IN", "+919800000003").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su.queryForObject("SELECT region_code FROM tenants WHERE id = ?", String.class, in)).isEqualTo("IN");
    }
}
