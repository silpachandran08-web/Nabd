package com.nabd.hms.patient.privacy;

import com.nabd.hms.patient.internal.privacy.DsrExportJob;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ConcurrencyHarness;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Independent QA of IDC-022 (correction decision, clinician routing, overdue escalation). Cases I-01..I-16 in auto-w13-qa-a-testcases.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc022QaTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(2_700_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired DsrExportJob job;

    private record Clinic(SeededTenant t, SeededStaff desk, String deskTok, SeededStaff docA, String docATok, SeededStaff docB, String docBTok,
                          String clinicalOnlyTok, SeededStaff owner, String ownerTok) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9191" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff desk = seedStaff(t, seedRole(t.id(), "Reception", false, fullGrant("patients")), "q22d-" + u + "@a.com", phone(), false);
        UUID docRole = seedRole(t.id(), "Doctor", false, fullGrant("patients"), fullGrant("clinical"));
        SeededStaff a = seedStaff(t, docRole, "q22a-" + u + "@a.com", phone(), false);
        SeededStaff b = seedStaff(t, docRole, "q22b-" + u + "@a.com", phone(), false);
        SeededStaff co = seedStaff(t, seedRole(t.id(), "ClinicalOnly", false, fullGrant("clinical")), "q22c-" + u + "@a.com", phone(), false);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")),
                "q22o-" + u + "@a.com", phone(), false);
        su.update("UPDATE staff SET is_clinician = true WHERE id IN (?, ?, ?)", a.id(), b.id(), co.id());
        return new Clinic(t, desk, loginAndGetAccessToken(desk), a, loginAndGetAccessToken(a), b, loginAndGetAccessToken(b), loginAndGetAccessToken(co), owner,
                loginAndGetAccessToken(owner));
    }

    private UUID patient(UUID t) {
        return inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender, address) VALUES (?,?,?,'1990-05-17','female','1 Test Street') RETURNING id",
                UUID.class, t, "Zainab Qureshi", phone()));
    }

    private String request(Clinic c, UUID patient, String type) {
        ResponseEntity<Map> r = exchange("/v1/privacy/requests", HttpMethod.POST, authedJsonBody(c.deskTok(),
                Map.of("patientId", patient.toString(), "type", type, "details", "A detail is wrong")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("requestId");
    }

    private String request(Clinic c) {
        return request(c, patient(c.id()), "correction");
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private HttpEntity<String> entity(String token, String key, String stepUp, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        if (stepUp != null) h.set("X-Step-Up-Token", stepUp);
        return new HttpEntity<>(jsonBody(body).getBody(), h);
    }

    private ResponseEntity<Map> decide(String token, String id, String stepUp, Map<String, Object> body) {
        return exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST, entity(token, UUID.randomUUID().toString(), stepUp, body), Map.class);
    }

    private Map<String, Object> row(String id) {
        return su.queryForMap("SELECT * FROM dsr_requests WHERE id = ?::uuid", id);
    }

    private Map<String, Object> pat(UUID p) {
        return su.queryForMap("SELECT name, dob::text AS dob, gender, address, dob_year_only FROM patients WHERE id = ?", p);
    }

    private static Map<String, Object> apply(Map<String, String> changes) {
        return Map.of("action", "apply", "idChecked", true, "changes", changes);
    }

    @Test
    void i01_apply_changes_only_sent_fields_and_audits_each_before_and_after() {
        Clinic c = clinic();
        UUID p = patient(c.id());
        su.update("UPDATE patients SET dob_year_only = true WHERE id = ?", p);
        String id = request(c, p, "correction");
        ResponseEntity<Map> r = decide(c.deskTok(), id, null, apply(Map.of("name", "Zainab Q Qureshi", "dob", "1991-02-03", "gender", "other", "address", "9 New Road")));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        Map<String, Object> after = pat(p);
        assertThat(after).containsEntry("name", "Zainab Q Qureshi").containsEntry("dob", "1991-02-03").containsEntry("gender", "other").containsEntry("address", "9 New Road")
                .containsEntry("dob_year_only", false);
        String audit = su.queryForObject("SELECT before::text || '|' || after::text FROM audit_log WHERE action = 'patient.correction.applied' AND entity_id = ?", String.class, p);
        assertThat(audit).contains("Zainab Qureshi").contains("1 Test Street").contains("1990-05-17").contains("1991-02-03").contains("9 New Road");
        // a partial decision leaves everything else alone
        UUID p2 = patient(c.id());
        String id2 = request(c, p2, "correction");
        assertThat(decide(c.deskTok(), id2, null, apply(Map.of("gender", "male"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pat(p2)).containsEntry("name", "Zainab Qureshi").containsEntry("dob", "1990-05-17").containsEntry("address", "1 Test Street").containsEntry("gender", "male");
    }

    @Test
    void i02_dob_boundaries_never_change_the_patient_on_a_400() {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        for (String bad : List.of("1899-12-31", "2026-02-30", LocalDate.now().plusDays(2).toString(), "abc", "", "17/05/1990", "1990-5-7")) {
            ResponseEntity<Map> r = decide(c.deskTok(), id, null, apply(Map.of("dob", bad)));
            assertThat(r.getStatusCode()).as("dob '%s' -> %s", bad, r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(pat(p)).containsEntry("dob", "1990-05-17");
        assertThat(row(id)).containsEntry("status", "received");
        assertThat(decide(c.deskTok(), id, null, apply(Map.of("dob", "1900-01-01"))).getStatusCode()).as("lower boundary").isEqualTo(HttpStatus.OK);
        assertThat(pat(p)).containsEntry("dob", "1900-01-01");
        UUID p2 = patient(c.id());
        String id2 = request(c, p2, "correction");
        assertThat(decide(c.deskTok(), id2, null, apply(Map.of("dob", LocalDate.now().toString()))).getStatusCode()).as("today is a plausible dob").isEqualTo(HttpStatus.OK);
    }

    @Test
    void i03_bad_input_is_a_4xx_never_a_500() {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        Map<String, Object> nullAction = new HashMap<>();
        nullAction.put("action", null);
        List<Map<String, Object>> bad = List.of(Map.of("action", "delete"), nullAction, Map.of("action", "apply", "idChecked", true, "changes", Map.of()),
                apply(Map.of("name", "   ")), apply(Map.of("name", "x".repeat(201))), apply(Map.of("gender", "Male")), apply(Map.of("address", "y".repeat(501))),
                Map.of("action", "apply", "idChecked", false, "changes", Map.of("name", "A")), Map.of("action", "apply", "changes", Map.of("name", "A")),
                Map.of("action", "refuse", "reason", "r".repeat(1001)), Map.of("action", "refuse", "reason", "   "), Map.of("action", "route"),
                Map.of("action", "route", "doctorId", UUID.randomUUID().toString()));
        for (Map<String, Object> b : bad) {
            ResponseEntity<Map> r = decide(c.deskTok(), id, null, b);
            assertThat(r.getStatusCode().is4xxClientError()).as("%s -> %s", b, r.getStatusCode()).isTrue();
        }
        ResponseEntity<String> garbage = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST, entity(c.deskTok(), UUID.randomUUID().toString(), null, "not an object"), String.class);
        assertThat(garbage.getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/privacy/requests/not-a-uuid/decision", HttpMethod.POST, entity(c.deskTok(), UUID.randomUUID().toString(), null, Map.of("action", "refuse", "reason", "x")),
                Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(decide(c.deskTok(), UUID.randomUUID().toString(), null, Map.of("action", "refuse", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pat(p)).containsEntry("name", "Zainab Qureshi").containsEntry("address", "1 Test Street").containsEntry("gender", "female");
        assertThat(row(id)).containsEntry("status", "received");
        assertThat(exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void i04_only_corrections_can_be_decided() {
        Clinic c = clinic();
        String access = request(c, patient(c.id()), "access");
        ResponseEntity<Map> r = decide(c.deskTok(), access, null, Map.of("action", "refuse", "reason", "no"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).containsEntry("code", "INVALID_STATE");
        assertThat(row(access)).containsEntry("status", "received");
    }

    @Test
    void i05_permissions_clinical_only_cannot_decide_and_non_clinicians_have_no_inbox() {
        Clinic c = clinic();
        String id = request(c);
        assertThat(decide(c.clinicalOnlyTok(), id, null, Map.of("action", "refuse", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(c.deskTok()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(c.clinicalOnlyTok()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(row(id)).containsEntry("status", "received");
    }

    @Test
    void i06_a_clinician_cannot_decide_another_clinicians_routed_request() throws Exception {
        Clinic c = clinic();
        String id = request(c);
        assertThat(decide(c.deskTok(), id, null, Map.of("action", "route", "doctorId", c.docA().id().toString())).getStatusCode()).isEqualTo(HttpStatus.OK);
        String own = stepUp(c.docBTok(), "dsr-decision:" + id);
        assertThat(decide(c.docBTok(), id, own, Map.of("action", "amend", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.docBTok(), id, own, Map.of("action", "refuse", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(row(id)).containsEntry("status", "in_progress");
        assertThat((List) exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(c.docBTok()), Map.class).getBody().get("items")).isEmpty();
        assertThat((List) exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(c.docATok()), Map.class).getBody().get("items")).hasSize(1);
    }

    @Test
    void i07_routing_target_must_be_a_clinician_of_this_clinic() {
        Clinic c = clinic();
        Clinic other = clinic();
        String id = request(c);
        for (String doctor : List.of(c.desk().id().toString(), other.docA().id().toString(), UUID.randomUUID().toString())) {
            assertThat(decide(c.deskTok(), id, null, Map.of("action", "route", "doctorId", doctor)).getStatusCode()).as(doctor).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        su.update("UPDATE staff SET status = 'suspended' WHERE id = ?", c.docB().id());
        assertThat(decide(c.deskTok(), id, null, Map.of("action", "route", "doctorId", c.docB().id().toString())).getStatusCode()).as("suspended clinician").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(row(id)).containsEntry("status", "received").containsEntry("routed_to", null);
    }

    @Test
    void i08_step_up_is_bound_to_the_user_and_the_request_and_works_once() throws Exception {
        Clinic c = clinic();
        String id = request(c);
        decide(c.deskTok(), id, null, Map.of("action", "route", "doctorId", c.docA().id().toString()));
        String forOwner = stepUp(c.ownerTok(), "dsr-decision:" + id);
        assertThat(decide(c.docATok(), id, forOwner, Map.of("action", "amend", "reason", "x")).getStatusCode()).as("someone else's confirmation").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.docATok(), id, "garbage.token.value", Map.of("action", "amend", "reason", "x")).getStatusCode().is4xxClientError()).isTrue();
        assertThat(decide(c.docATok(), id, stepUp(c.docATok(), "dsr-decision:"), Map.of("action", "amend", "reason", "x")).getStatusCode()).as("no request id in the target").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(c.docATok(), id, stepUp(c.docATok(), "other-action"), Map.of("action", "amend", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(row(id)).containsEntry("status", "in_progress");
        String good = stepUp(c.docATok(), "dsr-decision:" + id);
        assertThat(decide(c.docATok(), id, good, Map.of("action", "amend", "reason", "ok")).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the same assertion cannot close a second request (it is bound to the first)
        String second = request(c);
        decide(c.deskTok(), second, null, Map.of("action", "route", "doctorId", c.docA().id().toString()));
        assertThat(decide(c.docATok(), second, good, Map.of("action", "amend", "reason", "ok")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(row(second)).containsEntry("status", "in_progress");
    }

    @Test
    void i09_closed_requests_accept_no_further_action() {
        Clinic c = clinic();
        String id = request(c);
        assertThat(decide(c.deskTok(), id, null, Map.of("action", "refuse", "reason", "stands")).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (Map<String, Object> b : List.<Map<String, Object>>of(apply(Map.of("name", "B")), Map.of("action", "route", "doctorId", c.docA().id().toString()), Map.of("action", "refuse", "reason", "again"),
                Map.of("action", "amend", "reason", "x"))) {
            ResponseEntity<Map> r = decide(c.ownerTok(), id, null, b);
            assertThat(r.getStatusCode()).as("%s", b).isEqualTo(HttpStatus.CONFLICT);
            assertThat(r.getBody()).containsEntry("code", "ALREADY_CLOSED");
        }
        assertThat(row(id)).containsEntry("status", "rejected").containsEntry("closure_outcome", "refused");
    }

    @Test
    void i10_idempotent_replay_runs_once_and_a_missing_key_is_refused() {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = apply(Map.of("name", "Replay Name"));
        ResponseEntity<Map> first = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST, entity(c.deskTok(), key, null, body), Map.class);
        ResponseEntity<Map> again = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST, entity(c.deskTok(), key, null, body), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getStatusCode()).as("replay returns the first answer, not 409").isEqualTo(HttpStatus.OK);
        assertThat(again.getBody()).isEqualTo(first.getBody());
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'patient.correction.applied' AND entity_id = ?", Integer.class, p)).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'patient.dsr.completed.v1' AND payload->>'requestId' = ?", Integer.class, c.id(), id)).isEqualTo(1);
        ResponseEntity<Map> reused = exchange("/v1/privacy/requests/" + id + "/decision", HttpMethod.POST, entity(c.deskTok(), key, null, Map.of("action", "refuse", "reason", "different")), Map.class);
        assertThat(reused.getStatusCode().value()).as("same key, different body").isEqualTo(422);
        String id2 = request(c);
        assertThat(exchange("/v1/privacy/requests/" + id2 + "/decision", HttpMethod.POST, entity(c.deskTok(), null, null, Map.of("action", "refuse", "reason", "x")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void i11_two_parallel_decisions_close_the_request_exactly_once() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        List<ResponseEntity<Map>> rs = ConcurrencyHarness.race(List.of(() -> decide(c.deskTok(), id, null, apply(Map.of("name", "Racer One"))),
                () -> decide(c.ownerTok(), id, null, apply(Map.of("name", "Racer Two")))));
        assertThat(rs.stream().map(r -> r.getStatusCode().value()).sorted().toList()).containsExactly(200, 409);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'patient.correction.applied' AND entity_id = ?", Integer.class, p)).isEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'patient.dsr.completed.v1' AND payload->>'requestId' = ?", Integer.class, c.id(), id)).isEqualTo(1);
    }

    @Test
    void i12_another_clinic_sees_and_changes_nothing() throws Exception {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        decide(c.deskTok(), id, null, Map.of("action", "route", "doctorId", c.docA().id().toString()));
        assertThat(decide(other.deskTok(), id, null, apply(Map.of("name", "Intruder"))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(decide(other.ownerTok(), id, stepUp(other.ownerTok(), "dsr-decision:" + id), Map.of("action", "refuse", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(decide(other.docATok(), id, stepUp(other.docATok(), "dsr-decision:" + id), Map.of("action", "amend", "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List) exchange("/v1/privacy/requests/mine", HttpMethod.GET, authed(other.docATok()), Map.class).getBody().get("items")).isEmpty();
        assertThat(row(id)).containsEntry("status", "in_progress");
        assertThat(pat(p)).containsEntry("name", "Zainab Qureshi");
    }

    @Test
    void i13_the_event_and_request_steps_carry_no_patient_data_or_reason() {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        decide(c.deskTok(), id, null, apply(Map.of("name", "Secret Newname", "dob", "1985-01-01", "address", "77 Hidden Lane")));
        String id2 = request(c);
        decide(c.deskTok(), id2, null, Map.of("action", "refuse", "reason", "SensitiveReasonText about the diagnosis"));
        for (String rid : List.of(id, id2)) {
            String payload = su.queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'patient.dsr.completed.v1' AND payload->>'requestId' = ?", String.class, c.id(), rid);
            assertThat(payload).doesNotContain("Secret").doesNotContain("Newname").doesNotContain("1985").doesNotContain("Hidden").doesNotContain("SensitiveReason").doesNotContain("Zainab");
            String steps = su.queryForList("SELECT coalesce(note,'') FROM dsr_request_events WHERE request_id = ?::uuid", String.class, rid).toString();
            assertThat(steps).doesNotContain("Secret").doesNotContain("SensitiveReason").doesNotContain("Hidden");
        }
        String ev = su.queryForObject("SELECT coalesce(string_agg(after::text, ' '), '') FROM audit_log WHERE entity_id = ?::uuid AND action LIKE 'dsr.correction.%'", String.class, id2);
        assertThat(ev).doesNotContain("SensitiveReason");
    }

    @Test
    void i14_escalation_skips_closed_requests_and_covers_routed_ones() {
        Clinic c = clinic();
        String closed = request(c);
        String routed = request(c);
        String open = request(c);
        decide(c.deskTok(), closed, null, Map.of("action", "refuse", "reason", "stands"));
        decide(c.deskTok(), routed, null, Map.of("action", "route", "doctorId", c.docA().id().toString()));
        Instant due = ((java.sql.Timestamp) row(open).get("due_at")).toInstant();
        job.remindOnce(due.plus(Duration.ofHours(1)));
        assertThat(row(closed).get("escalated_at")).as("closed").isNull();
        assertThat(row(open).get("escalated_at")).as("open overdue").isNotNull();
        assertThat(row(routed).get("escalated_at")).as("routed to a clinician and still overdue").isNotNull();
        job.remindOnce(due.plus(Duration.ofDays(1)));
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'dsr.escalated' AND entity_id IN (?::uuid, ?::uuid, ?::uuid)", Integer.class, closed, routed, open))
                .as("once each, none for the closed one").isEqualTo(2);
    }

    @Test
    void i15_applying_to_a_patient_that_is_no_longer_active_is_not_a_500() {
        Clinic c = clinic();
        UUID p = patient(c.id());
        String id = request(c, p, "correction");
        su.update("UPDATE patients SET status = 'erased' WHERE id = ?", p);
        ResponseEntity<Map> r = decide(c.deskTok(), id, null, apply(Map.of("name", "Ghost")));
        assertThat(r.getStatusCode().is4xxClientError()).as("%s %s", r.getStatusCode(), r.getBody()).isTrue();
        assertThat(pat(p)).containsEntry("name", "Zainab Qureshi");
    }

    @Test
    void i16_gap_acceptance_closure_message_and_grievance_contact_are_not_delivered() {
        // Informational: IDC-022 criteria 1 (closure message) and 4 (reason + grievance contact to the patient) were not built (engineer report).
        Clinic c = clinic();
        String id = request(c);
        decide(c.deskTok(), id, null, Map.of("action", "refuse", "reason", "The original stands"));
        int notifications = su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND (event_type ILIKE '%whatsapp%' OR event_type ILIKE '%notification%' OR event_type ILIKE '%message%')",
                Integer.class, c.id());
        System.out.println("IDC022-GAP patient-facing messages queued after a refusal: " + notifications);
    }
}
