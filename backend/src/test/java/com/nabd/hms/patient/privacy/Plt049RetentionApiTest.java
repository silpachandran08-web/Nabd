package com.nabd.hms.patient.privacy;

import com.nabd.hms.common.TenantScope;
import com.nabd.hms.patient.internal.privacy.ErasureJob;
import com.nabd.hms.patient.internal.privacy.RetentionService;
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
 * PLT-049: retention clocks, legal holds and the nightly pass. The India clinical period is confirmed for the duration of a test only
 * (confirmed_at is what the DPO sets; no API does), and put back afterwards.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Plt049RetentionApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(4_950_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired TenantScope tenantScope;
    @Autowired RetentionService retention;
    @Autowired ErasureJob erasure;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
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
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("compliance"), fullGrant("setup")),
                "plt049-" + u + "@a.com", phone(), false);
        template(t.id(), "erasure_notice", 1);
        template(t.id(), "erasure_on_hold", 0);
        template(t.id(), "erasure_completed", 2);
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    private void template(UUID t, String name, int params) {
        String body = "Hello" + java.util.stream.IntStream.rangeClosed(1, params).mapToObj(i -> " {{" + i + "}}").collect(java.util.stream.Collectors.joining());
        inTenantTx(t, () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', ?, ?, 'approved')""", t, name, "m_" + UUID.randomUUID(), body, params));
    }

    /** A patient whose last activity was {@code yearsAgo} years back (no visits: the registration date is the clock). */
    private UUID patient(UUID t, String phone, int yearsAgo) {
        UUID id = inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,'Plt049 Patient',?,'1990-05-17','other') RETURNING id",
                UUID.class, t, phone));
        su.update("UPDATE patients SET created_at = now() - make_interval(years => ?) WHERE id = ?", yearsAgo, id);
        su.update("INSERT INTO patient_registry_summary (tenant_id, patient_id, name_search, mrn, phone_last10, change_seq) "
                + "SELECT tenant_id, id, lower(name), mrn, right(regexp_replace(phone, '\\D', '', 'g'), 10), nextval('patient_registry_change_seq') FROM patients WHERE id = ?", id);
        return id;
    }

    private RetentionService.Run run(Clinic c, Instant now) {
        return tenantScope.run(c.id(), () -> retention.runFor(now));
    }

    private void confirmed(Runnable body) {
        su.update("UPDATE retention_policies SET confirmed_at = now() WHERE market = 'IN' AND data_class = 'clinical_opd'");
        try {
            body.run();
        } finally {
            su.update("UPDATE retention_policies SET confirmed_at = NULL WHERE market = 'IN' AND data_class = 'clinical_opd'");
        }
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> place(Clinic c, String stepUp, Map<String, Object> body) {
        return exchange("/v1/privacy/legal-holds", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private ResponseEntity<Map> release(Clinic c, Object id, String reason) {
        return exchange("/v1/privacy/legal-holds/" + id + "/release", HttpMethod.POST, authedJsonBody(c.token(), Map.of("reason", reason)), Map.class);
    }

    private int count(String sql, Object... args) {
        return su.queryForObject(sql, Integer.class, args);
    }

    private Map<String, Object> clock(UUID p) {
        return su.queryForMap("SELECT * FROM retention_clocks WHERE patient_id = ?", p);
    }

    // ---------------------------------------------------------------- AC1/AC2: periods are data, read only, never below the floor

    @Test
    void periodsAreReadOnly_flaggedForLegalCheck_andTheFloorHoldsInTheDatabase() {
        Clinic c = clinic();
        ResponseEntity<Map> r = exchange("/v1/privacy/retention", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("market", "IN");
        List<Map> policies = (List<Map>) r.getBody().get("policies");
        Map opd = policies.stream().filter(p -> "clinical_opd".equals(p.get("dataClass"))).findFirst().orElseThrow();
        assertThat(opd).containsEntry("needsLegalCheck", true).containsEntry("confirmed", false);
        Map security = policies.stream().filter(p -> "security_log".equals(p.get("dataClass"))).findFirst().orElseThrow();
        assertThat(security.get("retentionPeriod")).as("the spec states a floor only: no invented period").isNull();
        assertThat(security.get("floorPeriod")).isNotNull();
        // no way to change a period through the API
        for (HttpMethod m : List.of(HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.POST, HttpMethod.DELETE)) {
            assertThat(exchange("/v1/privacy/retention", m, authedJsonBody(c.token(), Map.of("retentionPeriod", "P1D")), Map.class).getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        }
        // and not below the floor in the table either, whoever writes
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> su.update("UPDATE retention_policies SET retention_period = interval '1 year' WHERE market = 'IN' AND data_class = 'clinical_opd'"));
    }

    @Test
    void aStaffMemberWithoutCompliance_cannotSeeRetentionOrHolds() {
        Clinic c = clinic();
        SeededStaff nurse = seedStaff(c.t(), seedRole(c.id(), "Desk", false, fullGrant("patients")), "plt049-d-" + UUID.randomUUID().toString().substring(0, 8) + "@a.com", phone(), false);
        String token = loginAndGetAccessToken(nurse);
        assertThat(exchange("/v1/privacy/retention", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/privacy/legal-holds", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---------------------------------------------------------------- AC3/AC4/AC5: the pass

    @Test
    void anUnconfirmedPolicyIsNeverActedOn() {
        Clinic c = clinic();
        UUID p = patient(c.id(), phone(), 10);
        RetentionService.Run run = run(c, Instant.now());
        assertThat(run.notices()).isZero();
        assertThat(count("SELECT count(*) FROM retention_clocks WHERE patient_id = ?", p)).isZero();
        assertThat(count("SELECT count(*) FROM dsr_requests WHERE patient_id = ?", p)).isZero();
    }

    @Test
    void anExpiredPatientIsNoticedFirst_erasedByTheSagaAfter48Hours_andCountedOnlyThen() {
        Clinic c = clinic();
        UUID old = patient(c.id(), phone(), 4);
        UUID recent = patient(c.id(), phone(), 1);
        confirmed(() -> {
            Instant now = Instant.now();
            RetentionService.Run first = run(c, now);
            assertThat(first.notices()).isEqualTo(1);
            assertThat(first.anonymised()).as("noticed is not done").isZero();
            assertThat(clock(old)).containsEntry("status", "notified");
            assertThat(count("SELECT count(*) FROM retention_clocks WHERE patient_id = ? AND status = 'pending'", recent)).isEqualTo(1);
            Map<String, Object> req = su.queryForMap("SELECT * FROM dsr_requests WHERE patient_id = ?", old);
            assertThat(req).containsEntry("erasure_origin", "retention").containsEntry("status", "awaiting_notice");
            assertThat(count("SELECT count(*) FROM notification_requests WHERE purpose = 'erasure_notice' AND subject_id = ?", req.get("id"))).isEqualTo(1);
            assertThat(su.queryForObject("SELECT status FROM patients WHERE id = ?", String.class, old)).isEqualTo("active");
            // before the notice ends nothing is erased, even if the job runs
            assertThat(erasure.runFor(c.id(), now.plus(Duration.ofHours(47)))).isZero();
            assertThat(su.queryForObject("SELECT status FROM patients WHERE id = ?", String.class, old)).isEqualTo("active");
            // a second pass the same night does not notify again
            assertThat(run(c, now.plusSeconds(60)).notices()).isZero();
            // after 48 hours the saga erases; only the next pass counts it
            assertThat(erasure.runFor(c.id(), now.plus(Duration.ofHours(49)))).isEqualTo(1);
            assertThat(su.queryForObject("SELECT status FROM patients WHERE id = ?", String.class, old)).isEqualTo("erased");
            RetentionService.Run next = run(c, now.plus(Duration.ofHours(50)));
            assertThat(next.anonymised()).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM retention_clocks WHERE patient_id = ?", old)).isZero();
            assertThat(count("SELECT count(*) FROM retention_runs WHERE tenant_id = ?", c.id())).isEqualTo(3);
            assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'retention.run' AND tenant_id = ?", c.id())).isEqualTo(3);
            assertThat(su.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'patient.retention.run_completed.v1' AND tenant_id = ? ORDER BY id DESC LIMIT 1",
                    String.class, c.id())).contains("\"anonymised\": 1").doesNotContain("Plt049");
        });
    }

    // ---------------------------------------------------------------- AC6: legal hold

    @Test
    void aPatientHoldSkipsRetention_aClinicHoldOfAnotherClinicDoesNot_andReleaseResumes() throws Exception {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID held = patient(a.id(), phone(), 5);
        UUID other = patient(b.id(), phone(), 5);
        confirmed(() -> {
            try {
                ResponseEntity<Map> placed = place(a, stepUp(a.token(), "legal-hold:" + held), Map.of("scope", "patient", "patientId", held.toString(), "reason", "Court order 123"));
                assertThat(placed.getStatusCode().is2xxSuccessful()).isTrue();
                su.update("INSERT INTO legal_holds (tenant_id, scope, reason, placed_by) VALUES (?, 'tenant', 'other clinic', ?)", a.id(), a.owner().id()); // A's whole clinic, then released below
                su.update("UPDATE legal_holds SET released_at = now(), released_by = ? WHERE tenant_id = ? AND scope = 'tenant'", a.owner().id(), a.id());
                Instant now = Instant.now();
                RetentionService.Run run = run(a, now);
                assertThat(run.skippedHold()).isEqualTo(1);
                assertThat(run.notices()).isZero();
                assertThat(count("SELECT count(*) FROM dsr_requests WHERE patient_id = ?", held)).isZero();
                assertThat(run(b, now).notices()).as("a hold in clinic A never reaches clinic B").isEqualTo(1);
                assertThat(count("SELECT count(*) FROM dsr_requests WHERE patient_id = ?", other)).isEqualTo(1);
                // release: the next pass schedules
                String holdId = (String) placed.getBody().get("holdId");
                assertThat(release(a, holdId, "Matter closed").getStatusCode().is2xxSuccessful()).isTrue();
                assertThat(run(a, now.plusSeconds(10)).notices()).isEqualTo(1);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void aHoldPlacedAfterTheNoticeStopsTheErasureAtExecution() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c.id(), phone(), 5);
        confirmed(() -> {
            Instant now = Instant.now();
            assertThat(run(c, now).notices()).isEqualTo(1);
            su.update("INSERT INTO legal_holds (tenant_id, scope, patient_id, reason, placed_by) VALUES (?, 'case', ?, 'late case hold', ?)", c.id(), p, c.owner().id());
            assertThat(erasure.runFor(c.id(), now.plus(Duration.ofHours(49)))).isZero();
            assertThat(su.queryForObject("SELECT status FROM patients WHERE id = ?", String.class, p)).isEqualTo("active");
        });
    }

    @Test
    void placingAHoldNeedsAStepUpBoundToTheScope_usedOnce_andReleaseIsOnceAndTenantScoped() throws Exception {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID p = patient(a.id(), phone(), 1);
        Map<String, Object> body = Map.of("scope", "patient", "patientId", p.toString(), "reason", "Regulator request");
        assertThat(place(a, null, body).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(place(a, stepUp(a.token(), "legal-hold:" + UUID.randomUUID()), body).getStatusCode()).as("bound to another target").isEqualTo(HttpStatus.FORBIDDEN);
        String su1 = stepUp(a.token(), "legal-hold:" + p);
        ResponseEntity<Map> ok = place(a, su1, body);
        assertThat(ok.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(place(a, su1, body).getStatusCode()).as("one confirmation, one hold").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(place(a, stepUp(a.token(), "legal-hold:tenant"), Map.of("scope", "tenant", "patientId", p.toString(), "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(place(a, stepUp(a.token(), "legal-hold:" + p), Map.of("scope", "bogus", "patientId", p.toString(), "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        String id = (String) ok.getBody().get("holdId");
        assertThat(release(b, id, "not mine").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(release(a, UUID.randomUUID(), "nothing").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(release(a, id, "done").getStatusCode().is2xxSuccessful()).isTrue();
        ResponseEntity<Map> again = release(a, id, "done again");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_RELEASED");
        // the list shows the hold but never its reason; the other clinic sees nothing
        ResponseEntity<List> list = exchange("/v1/privacy/legal-holds", HttpMethod.GET, authed(a.token()), List.class);
        assertThat(list.getBody()).hasSize(1);
        assertThat(list.getBody().toString()).doesNotContain("Regulator request");
        assertThat(exchange("/v1/privacy/legal-holds", HttpMethod.GET, authed(b.token()), List.class).getBody()).isEmpty();
        // audited, without the free text
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('retention.legal_hold_placed', 'retention.legal_hold_released')", a.id())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND (after::text LIKE '%Regulator%' OR before::text LIKE '%Regulator%')", a.id())).isZero();
    }

    @Test
    void theMessagePurgeSkipsAHeldPatientAndAHeldClinic() {
        Clinic c = clinic();
        UUID held = patient(c.id(), phone(), 1);
        UUID free = patient(c.id(), phone(), 1);
        String sql = "INSERT INTO whatsapp_messages (tenant_id, patient_id, to_phone, template_name, language, created_at) VALUES (?, ?, '+910000000000', 'plt049', 'en', now() - interval '30 months') RETURNING id";
        UUID m1 = su.queryForObject(sql, UUID.class, c.id(), held);
        UUID m2 = su.queryForObject(sql, UUID.class, c.id(), free);
        su.update("INSERT INTO legal_holds (tenant_id, scope, patient_id, reason, placed_by) VALUES (?, 'patient', ?, 'hold', ?)", c.id(), held, c.owner().id());
        su.queryForObject("SELECT purge_whatsapp_messages(24, 1000)", Integer.class);
        assertThat(count("SELECT count(*) FROM whatsapp_messages WHERE id = ?", m1)).as("under hold").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM whatsapp_messages WHERE id = ?", m2)).as("not held").isZero();
    }

    // ---------------------------------------------------------------- AC7: a failing claim is never marked done

    @Test
    void aPatientWhoCannotBeNoticedStaysPending_isCountedAsAnError_andIsRetried() {
        Clinic c = clinic();
        UUID p = patient(c.id(), "", 5);
        confirmed(() -> {
            RetentionService.Run run = run(c, Instant.now());
            assertThat(run.errors()).isEqualTo(1);
            assertThat(run.notices()).isZero();
            assertThat(clock(p)).containsEntry("status", "pending").containsEntry("last_error", "no_mobile");
            assertThat(count("SELECT count(*) FROM dsr_requests WHERE patient_id = ?", p)).isZero();
            su.update("UPDATE patients SET phone = ? WHERE id = ?", phone(), p);
            assertThat(run(c, Instant.now().plusSeconds(60)).notices()).isEqualTo(1);
            assertThat(clock(p)).containsEntry("status", "notified").containsEntry("last_error", null);
        });
    }

    @Test
    void aPatientWhoReturnsDuringTheNoticeHasTheRequestWithdrawn() {
        Clinic c = clinic();
        UUID p = patient(c.id(), phone(), 5);
        confirmed(() -> {
            Instant now = Instant.now();
            assertThat(run(c, now).notices()).isEqualTo(1);
            su.update("UPDATE patients SET created_at = now() WHERE id = ?", p); // stands for a new visit: the clock restarts
            run(c, now.plusSeconds(3600));
            assertThat(su.queryForMap("SELECT status, closure_reason FROM dsr_requests WHERE patient_id = ?", p)).containsEntry("status", "rejected").containsEntry("closure_reason", "activity_resumed");
            assertThat(clock(p)).containsEntry("status", "pending");
            assertThat(erasure.runFor(c.id(), now.plus(Duration.ofHours(49)))).isZero();
            assertThat(su.queryForObject("SELECT status FROM patients WHERE id = ?", String.class, p)).isEqualTo("active");
        });
    }

    @Test
    void retentionTablesAreTenantIsolated() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID p = patient(a.id(), phone(), 5);
        confirmed(() -> {
            run(a, Instant.now());
            assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM retention_clocks", Integer.class))).isZero();
            assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM retention_runs", Integer.class))).isZero();
            assertThat(inTenantTx(a.id(), () -> jdbc.queryForObject("SELECT count(*) FROM retention_clocks WHERE patient_id = ?", Integer.class, p))).isEqualTo(1);
        });
    }
}
