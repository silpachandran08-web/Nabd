package com.nabd.hms.patient.privacy;

import com.nabd.hms.patient.internal.privacy.DsrExportJob;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IDC-022: resolving a correction request. Demographic apply (ID checked, before/after audited, event with outcome only), clinical
 * routing to the authoring clinician with a single-use step-up bound to the request, refusal with a reason, closed requests, the
 * overdue escalation (once) and another clinic.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc022CorrectionApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(2_200_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired DsrExportJob job;

    private record Clinic(SeededTenant t, SeededStaff desk, String deskToken, SeededStaff doctor, String doctorToken, SeededStaff owner, String ownerToken) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9190" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff desk = seedStaff(t, seedRole(t.id(), "Reception", false, fullGrant("patients")), "c22-desk-" + u + "@a.com", phone(), false);
        SeededStaff doctor = seedStaff(t, seedRole(t.id(), "Doctor", false, fullGrant("patients"), fullGrant("clinical")), "c22-doc-" + u + "@a.com", phone(), false);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")),
                "c22-own-" + u + "@a.com", phone(), false);
        su.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id());
        return new Clinic(t, desk, loginAndGetAccessToken(desk), doctor, loginAndGetAccessToken(doctor), owner, loginAndGetAccessToken(owner));
    }

    private UUID patient(UUID t) {
        return inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender, address) VALUES (?,?,?,'1990-05-17','other','1 Test Street') RETURNING id",
                UUID.class, t, "Asha Rao", phone()));
    }

    private String request(Clinic c, UUID patient) {
        ResponseEntity<Map> r = exchange("/v1/privacy/requests", HttpMethod.POST, authedJsonBodyWithHeader(c.deskToken(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("patientId", patient.toString(), "type", "correction", "details", "A detail is wrong")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("requestId");
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> decide(String token, String id, String stepUp, Map<String, Object> body) {
        return exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST,
                authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private Map<String, Object> row(String id) {
        return su.queryForMap("SELECT * FROM dsr_requests WHERE id = ?::uuid", id);
    }

    private int count(String sql, Object... args) {
        return su.queryForObject(sql, Integer.class, args);
    }

    @Test
    void desk_applies_a_dob_correction_after_the_id_check_and_audits_before_and_after() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p);

        // no ID check: nothing changes
        assertThat(decide(c.deskToken(), id, null, Map.of("action", "apply", "changes", Map.of("dob", "1991-06-18"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(decide(c.deskToken(), id, null, Map.of("action", "apply", "idChecked", true, "changes", Map.of("dob", "2999-01-01"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(decide(c.deskToken(), id, null, Map.of("action", "apply", "idChecked", true, "changes", Map.of("phone", "1"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(su.queryForObject("SELECT dob::text FROM patients WHERE id = ?", String.class, p)).isEqualTo("1990-05-17");

        ResponseEntity<Map> ok = decide(c.deskToken(), id, null, Map.of("action", "apply", "idChecked", true, "changes", Map.of("dob", "1991-06-18")));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("status", "completed").containsEntry("outcome", "applied");
        assertThat(su.queryForObject("SELECT dob::text FROM patients WHERE id = ?", String.class, p)).isEqualTo("1991-06-18");
        assertThat(su.queryForObject("SELECT name FROM patients WHERE id = ?", String.class, p)).isEqualTo("Asha Rao"); // untouched fields stay
        assertThat(row(id)).containsEntry("status", "completed").containsEntry("closure_outcome", "applied").containsEntry("correction_scope", "demographic");
        String audit = su.queryForObject("SELECT before::text || after::text FROM audit_log WHERE action = 'patient.correction.applied' AND entity_id = ?", String.class, p);
        assertThat(audit).contains("1990-05-17").contains("1991-06-18");
        Map<String, Object> payload = objectMapper.readValue(su.queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? "
                + "AND event_type = 'patient.dsr.completed.v1' AND payload->>'requestId' = ?", String.class, c.id(), id), Map.class);
        assertThat(payload.keySet()).containsExactlyInAnyOrder("tenantId", "requestId", "type", "outcome", "version");
        assertThat(payload).containsEntry("outcome", "applied").containsEntry("type", "CORRECTION");

        // closed: a second decision is a 409
        ResponseEntity<Map> again = decide(c.deskToken(), id, null, Map.of("action", "refuse", "reason", "late"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_CLOSED");
    }

    @Test
    void clinical_correction_is_routed_and_the_clinician_amends_with_a_single_use_step_up_bound_to_the_request() throws Exception {
        Clinic c = clinic();
        String a = request(c, patient(c.id()));
        String b = request(c, patient(c.id()));

        // route to someone who is not a clinician: refused
        assertThat(decide(c.deskToken(), a, null, Map.of("action", "route", "doctorId", c.desk().id().toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(decide(c.deskToken(), a, null, Map.of("action", "route", "doctorId", c.doctor().id().toString())).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(decide(c.deskToken(), b, null, Map.of("action", "route", "doctorId", c.doctor().id().toString())).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(row(a)).containsEntry("status", "in_progress").containsEntry("correction_scope", "clinical").containsEntry("routed_to", c.doctor().id());

        // the doctor's inbox shows both; the desk (no clinical:edit) has no inbox; a routed request is not applied by the desk
        ResponseEntity<Map> inbox = exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(c.doctorToken()), Map.class);
        assertThat(inbox.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map<String, Object>>) inbox.getBody().get("items")).extracting(i -> i.get("requestId")).containsExactlyInAnyOrder(a, b);
        assertThat(exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(c.deskToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.deskToken(), a, null, Map.of("action", "apply", "idChecked", true, "changes", Map.of("name", "X"))).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // the desk is not the routed clinician; the doctor needs a confirmation that names THIS request
        assertThat(decide(c.deskToken(), a, stepUp(c.deskToken(), "dsr-decision:" + a), Map.of("action", "amend", "reason", "Amended")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.doctorToken(), a, null, Map.of("action", "amend", "reason", "Amended")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.doctorToken(), a, stepUp(c.doctorToken(), "dsr-decision:" + b), Map.of("action", "amend", "reason", "Amended")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.doctorToken(), a, stepUp(c.doctorToken(), "dsr-decision:" + a), Map.of("action", "amend")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(row(a)).containsEntry("status", "in_progress");

        String token = stepUp(c.doctorToken(), "dsr-decision:" + a);
        ResponseEntity<Map> ok = decide(c.doctorToken(), a, token, Map.of("action", "amend", "reason", "Allergy entry amended on the signed note"));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("outcome", "amended");
        assertThat(row(a)).containsEntry("status", "completed").containsEntry("closure_outcome", "amended").containsEntry("decided_by", c.doctor().id());
        // the same confirmation on the other request: bound to a, so 403 and b stays open
        assertThat(decide(c.doctorToken(), b, token, Map.of("action", "amend", "reason", "Amended")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(row(b)).containsEntry("status", "in_progress");
    }

    @Test
    void refusal_needs_a_reason_keeps_it_on_the_request_and_the_event_carries_no_reason() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p);
        assertThat(decide(c.deskToken(), id, null, Map.of("action", "refuse")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(decide(c.deskToken(), id, null, Map.of("action", "refuse", "reason", "The record matches the ID shown")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(row(id)).containsEntry("status", "rejected").containsEntry("closure_outcome", "refused").containsEntry("closure_reason", "The record matches the ID shown");
        assertThat(su.queryForObject("SELECT dob::text FROM patients WHERE id = ?", String.class, p)).isEqualTo("1990-05-17");
        String payload = su.queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'patient.dsr.completed.v1' AND payload->>'requestId' = ?", String.class, c.id(), id);
        assertThat(payload).contains("refused").doesNotContain("ID shown");

        // a routed request: the owner may refuse it, with a confirmation that names it
        String routed = request(c, patient(c.id()));
        decide(c.deskToken(), routed, null, Map.of("action", "route", "doctorId", c.doctor().id().toString()));
        assertThat(decide(c.ownerToken(), routed, null, Map.of("action", "refuse", "reason", "Original stands")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.ownerToken(), routed, stepUp(c.ownerToken(), "dsr-decision:" + routed), Map.of("action", "refuse", "reason", "Original stands")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(row(routed)).containsEntry("status", "rejected");
    }

    @Test
    void an_overdue_request_is_escalated_once() {
        Clinic c = clinic();
        String id = request(c, patient(c.id()));
        Instant due = ((java.sql.Timestamp) row(id).get("due_at")).toInstant();
        job.remindOnce(due.minus(Duration.ofHours(1)));
        assertThat(row(id).get("escalated_at")).isNull();
        job.remindOnce(due.plus(Duration.ofHours(1)));
        job.remindOnce(due.plus(Duration.ofHours(2)));
        assertThat(row(id).get("escalated_at")).isNotNull();
        assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'dsr.escalated' AND entity_id = ?::uuid", id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dsr_request_events WHERE request_id = ?::uuid AND event = 'escalated'", id)).isEqualTo(1);
    }

    @Test
    void another_clinic_cannot_decide_it() {
        Clinic c = clinic();
        Clinic other = clinic();
        String id = request(c, patient(c.id()));
        assertThat(decide(other.deskToken(), id, null, Map.of("action", "refuse", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(row(id)).containsEntry("status", "received");
    }
}
