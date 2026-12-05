package com.nabd.hms.queue;

import com.nabd.hms.patient.api.PatientRefs;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W9 QA-A IDC-011: the Edge check-in route with actedByRef (the one path the engineer did not test in Core). */
@SuppressWarnings({"unchecked", "rawtypes"})
class W9QaACheckInActedByApiTest extends DeskFixtures {

    @Autowired PatientRefs refs;

    private String ref(Clinic c, String patient) {
        return inTenantTx(c.id(), () -> refs.refFor(UUID.fromString(patient)));
    }

    private ResponseEntity<Map> checkIn(Clinic c, String subjectRef, String actedBy, String key) {
        Map<String, Object> b = new HashMap<>(Map.of("patientRef", subjectRef, "channel", "whatsapp"));
        if (actedBy != null) b.put("actedByRef", actedBy);
        return exchange(c.base() + "/check-ins", HttpMethod.POST, authedJsonBodyWithHeader(c.edgeToken(), "Idempotency-Key", key, b), Map.class);
    }

    private int entries(Clinic c, UUID appt) {
        return su().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND appointment_id = ?", Integer.class, c.id(), appt);
    }

    @Test
    void c1toC4_proxyCheckInIsStampedAudited_strangerRevokedUnknownRefused_replayOnce() {
        Clinic c = clinic("w9qa-ci");
        String father = registerPatient(c, "Father F", "+919822000001"), daughter = registerPatient(c, "Daughter D", "+919822000002"), stranger = registerPatient(c, "Stranger S", "+919822000003");
        su().update("INSERT INTO patient_proxies (tenant_id, proxy_patient_id, subject_patient_id, relation, scope, status, accepted_at) VALUES (?,?::uuid,?::uuid,'daughter','BOOK_ONLY','active', now())",
                c.id(), daughter, father);
        UUID appt = appointmentToday(c, father, 0);

        // C2 first: nothing may change for a stranger or an unknown reference
        for (String actor : new String[]{ref(c, stranger), "no-such-ref"}) {
            ResponseEntity<Map> r = checkIn(c, ref(c, father), actor, UUID.randomUUID().toString());
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(r.getBody()).containsEntry("code", "not-a-proxy");
        }
        assertThat(entries(c, appt)).isZero();
        assertThat(su().queryForObject("SELECT status FROM appointments WHERE id = ?", String.class, appt)).isEqualTo("scheduled");

        // C1 + C4
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> ok = checkIn(c, ref(c, father), ref(c, daughter), key);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> replay = checkIn(c, ref(c, father), ref(c, daughter), key);
        assertThat(replay.getStatusCode().is5xxServerError()).isFalse();
        assertThat(entries(c, appt)).isEqualTo(1);
        assertThat(su().queryForMap("SELECT acted_by_patient_id::text AS who, acted_by_relation AS rel FROM queue_entries WHERE appointment_id = ?", appt))
                .containsEntry("who", daughter).containsEntry("rel", "daughter");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'proxy.acted' AND after->>'on' = 'check_in'", Integer.class, c.id())).isEqualTo(1);

        // C2 revoked
        UUID appt2 = appointmentToday(c, father, 30);
        su().update("UPDATE patient_proxies SET status = 'revoked', revoked_at = now() WHERE tenant_id = ?", c.id());
        assertThat(checkIn(c, ref(c, father), ref(c, daughter), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(entries(c, appt2)).isZero();
    }

    @Test
    void c3_ownCheckInUnstampedUnknownRefAndOtherTenant() {
        Clinic a = clinic("w9qa-ci-a"), b = clinic("w9qa-ci-b");
        String p = registerPatient(a, "Own P", "+919822000011");
        UUID appt = appointmentToday(a, p, 0);
        assertThat(checkIn(a, "no-such-patient", null, UUID.randomUUID().toString()).getStatusCode().is5xxServerError()).isFalse();
        assertThat(checkIn(a, "no-such-patient", null, UUID.randomUUID().toString()).getStatusCode().is4xxClientError()).isTrue();
        ResponseEntity<Map> own = checkIn(a, ref(a, p), null, UUID.randomUUID().toString());
        assertThat(own.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(su().queryForObject("SELECT acted_by_patient_id FROM queue_entries WHERE appointment_id = ?", UUID.class, appt)).isNull();
        assertThat(exchange(b.base() + "/check-ins", HttpMethod.POST, authedJsonBody(a.edgeToken(), Map.of("patientRef", ref(a, p), "channel", "qr")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a patient ref from clinic A used in clinic B's route with B's own token
        assertThat(exchange(b.base() + "/check-ins", HttpMethod.POST, authedJsonBody(b.edgeToken(), Map.of("patientRef", ref(a, p), "channel", "qr")), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }
}
