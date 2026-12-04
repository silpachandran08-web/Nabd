package com.nabd.hms.platform.tenant;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** OPS-003 / ADM-020: the Edge's new bookings stop for a suspended clinic, nabd_app cannot touch the Flyway ledger, nabd_reports cannot read pin_hash. */
@SuppressWarnings("rawtypes")
class Ops003SuspendedAndGrantsApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;

    private ResponseEntity<Map> route(SeededTenant t) {
        return exchange("/internal/v1/tenants/" + t.id() + "/booking-requests", HttpMethod.POST,
                authedJsonBodyWithHeader(InternalTestTokens.mint(encoder, "patient-access-edge", t.id()), "Idempotency-Key", UUID.randomUUID().toString(),
                        Map.of("patientRef", "p-1", "doctorId", UUID.randomUUID().toString(), "slotStart", Instant.now().plusSeconds(86400).toString(), "channel", "whatsapp")), Map.class);
    }

    @Test
    void suspendedClinicTakesNoNewEdgeBookings_anActiveOneDoesNotGet423() {
        SeededTenant active = seedTenant();
        assertThat(route(active).getStatusCode()).isNotEqualTo(HttpStatus.LOCKED);
        SeededTenant suspended = seedTenant();
        new JdbcTemplate(superuserDataSource()).update("UPDATE tenants SET status = 'suspended' WHERE id = ?", suspended.id());
        ResponseEntity<Map> r = route(suspended);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.LOCKED);
        assertThat(r.getBody().get("type")).asString().endsWith("TENANT_SUSPENDED");
    }

    @Test
    void appRoleCannotWriteTheFlywayLedger_andReportsRoleCannotReadPinHash() {
        assertThatThrownBy(() -> jdbc.update("DELETE FROM flyway_schema_history WHERE false"))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.update("UPDATE flyway_schema_history SET success = success WHERE false"))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
        JdbcTemplate reports = new JdbcTemplate(dataSourceFor(REPORTS_ROLE, REPORTS_ROLE_PW));
        assertThatThrownBy(() -> reports.queryForList("SELECT pin_hash FROM owners"))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> reports.queryForList("SELECT * FROM owners"))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
        reports.queryForList("SELECT id, name FROM owners"); // the rest of owners stays reportable
    }
}
