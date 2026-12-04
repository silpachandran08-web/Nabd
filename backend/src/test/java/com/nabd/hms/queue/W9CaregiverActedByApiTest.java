package com.nabd.hms.queue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-011 through the Edge's booking route: a caregiver's booking-request stores who acted, is audited, and a stranger is refused. */
@SuppressWarnings("rawtypes")
class W9CaregiverActedByApiTest extends BookingRequestTestBase {

    private void proxy(Clinic c, UUID caregiver, UUID subject, String status) {
        su().update("INSERT INTO patient_proxies (tenant_id, proxy_patient_id, subject_patient_id, relation, scope, status, accepted_at) VALUES (?,?,?,'daughter','BOOK_ONLY',?, now())",
                c.tenant().id(), caregiver, subject, status);
    }

    @Test
    void aCaregiverBookingIsStampedAuditedAndCarriedOnTheEvent_aStrangerOrRevokedIsRefused_ownBookingStaysUnstamped() {
        Clinic c = clinic();
        setPolicy(c, "auto", 10, 30);
        giveHistory(c, c.patientA());
        proxy(c, c.patientB(), c.patientA(), "active");

        ResponseEntity<Map> r = route(c, c.refA(), c.slot(0), Map.of("actedByRef", c.refB()));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("appointmentId"));
        assertThat(su().queryForMap("SELECT acted_by_patient_id AS who, acted_by_relation AS relation FROM appointments WHERE id = ?", id))
                .containsEntry("who", c.patientB()).containsEntry("relation", "daughter");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'proxy.acted' AND after->>'on' = 'booking'", Integer.class, c.tenant().id())).isEqualTo(1);
        assertThat(events(c, "scheduling.appointment.booked.v1")).anyMatch(d -> c.refB().equals(d.get("actedByRef")));

        ResponseEntity<Map> own = route(c, c.refA(), c.slot(1), Map.of());
        assertThat(own.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT acted_by_patient_id FROM appointments WHERE id = ?", UUID.class, UUID.fromString((String) own.getBody().get("appointmentId")))).isNull();

        int before = su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ?", Integer.class, c.tenant().id());
        ResponseEntity<Map> stranger = route(c, c.refB(), c.slot(2), Map.of("actedByRef", c.refA())); // A has no proxy over B
        assertThat(stranger.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(stranger.getBody()).containsEntry("code", "not-a-proxy");
        su().update("UPDATE patient_proxies SET status = 'revoked', revoked_at = now() WHERE tenant_id = ?", c.tenant().id());
        assertThat(route(c, c.refA(), c.slot(3), Map.of("actedByRef", c.refB())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(before);
    }
}
