package com.nabd.hms.platform.trial;

import com.nabd.hms.common.TrialOtpSender;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** QA-B wave 6 / ADM-003 gaps: cross-tenant demo data, synthetic flag, event hygiene, tenantId on trial.started, SA end to end, replay, job failure. */
@SuppressWarnings({"unchecked", "rawtypes"})
@Import(AutoW6QaBTrialApiTest.Cfg.class)
class AutoW6QaBTrialApiTest extends ApiTestBase {

    static final Map<String, String> CODES = new ConcurrentHashMap<>();
    private static final AtomicInteger NUMBERS = new AtomicInteger((int) (System.nanoTime() % 2_000_000) + 3_000_000);

    @TestConfiguration
    static class Cfg {
        @Bean
        @org.springframework.context.annotation.Primary
        TrialOtpSender qaSender() {
            return (mobile, code, channel) -> CODES.put(mobile, code);
        }
    }

    @DynamicPropertySource
    static void pepper(DynamicPropertyRegistry r) {
        r.add("app.trial.hash-pepper", () -> "qa-pepper-" + UUID.randomUUID());
    }

    private JdbcTemplate admin() {
        return new JdbcTemplate(superuserDataSource());
    }

    @BeforeEach
    void clean() {
        await().atMost(Duration.ofSeconds(90)).until(() -> admin().queryForObject(
                "SELECT count(*) FROM master.provisioning_jobs WHERE trial_signup_id IS NOT NULL AND status IN ('queued','running')", Integer.class) == 0);
        admin().update("DELETE FROM master.provisioning_job_steps WHERE job_id IN (SELECT id FROM master.provisioning_jobs WHERE trial_signup_id IS NOT NULL)");
        admin().update("DELETE FROM master.provisioning_jobs WHERE trial_signup_id IS NOT NULL");
        admin().update("DELETE FROM master.trial_signups");
        CODES.clear();
    }

    private static String inMobile() {
        return "+9198" + String.format("%08d", 10_000_000 + NUMBERS.getAndIncrement());
    }

    private ResponseEntity<Map> start(String mobile) {
        return http.postForEntity(url("/v1/public/trials"), jsonBody(Map.of("clinicName", "Zebra Qa Clinic", "specialty", "dental", "mobile", mobile, "consentToContact", true)), Map.class);
    }

    private ResponseEntity<Map> verify(Object id, String otp) {
        return http.postForEntity(url("/v1/public/trials/" + id + "/verify"), jsonBody(Map.of("otp", otp)), Map.class);
    }

    private String status(UUID id) {
        return (String) http.getForEntity(url("/v1/public/trials/" + id + "/status"), Map.class).getBody().get("status");
    }

    /** Signs up and verifies; returns {signupId}. */
    private UUID signUpVerified(String mobile) {
        UUID id = UUID.fromString((String) start(mobile).getBody().get("signupId"));
        assertThat(verify(id, CODES.get(mobile)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return id;
    }

    private UUID tenantOf(UUID signupId) {
        return admin().queryForObject("SELECT created_tenant_id FROM master.provisioning_jobs WHERE trial_signup_id = ?", UUID.class, signupId);
    }

    private UUID readyTenant(UUID signupId) {
        await().atMost(Duration.ofSeconds(90)).until(() -> "ready".equals(status(signupId)));
        return tenantOf(signupId);
    }

    @Test
    void twoTrialTenantsNeverSeeEachOthersDemoData() {
        UUID a = readyTenant(signUpVerified(inMobile()));
        UUID b = readyTenant(signUpVerified(inMobile()));
        assertThat(a).isNotEqualTo(b);
        for (String table : new String[]{"patients", "queue_entries", "staff"}) {
            // as the application role, scoped to tenant A: only A's rows are visible, B's are not
            int own = inTenantTx(a, () -> jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, a));
            int other = inTenantTx(a, () -> jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, b));
            int all = inTenantTx(a, () -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class));
            assertThat(own).as(table + " own").isPositive();
            assertThat(other).as(table + " other tenant visible").isZero();
            assertThat(all).as(table + " total under tenant A scope").isEqualTo(own);
        }
        assertThat(inTenantTx(a, () -> jdbc.queryForObject("SELECT count(*) FROM patients", Integer.class))).isEqualTo(120);
        assertThat(inTenantTx(b, () -> jdbc.queryForObject("SELECT count(*) FROM patients", Integer.class))).isEqualTo(120);
        // queue rows only reference patients and doctors of the same tenant
        assertThat(admin().queryForObject("SELECT count(*) FROM queue_entries q WHERE q.tenant_id IN (?,?) AND (" +
                "NOT EXISTS (SELECT 1 FROM patients p WHERE p.id = q.patient_id AND p.tenant_id = q.tenant_id) OR " +
                "NOT EXISTS (SELECT 1 FROM staff s WHERE s.id = q.doctor_id AND s.tenant_id = q.tenant_id))", Integer.class, a, b)).isZero();
    }

    @Test
    void everySeededPatientIsSyntheticAndCarriesNoRealLookingIdentity() {
        UUID t = readyTenant(signUpVerified(inMobile()));
        assertThat(admin().queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ? AND is_synthetic IS NOT TRUE", Integer.class, t)).isZero();
        assertThat(admin().queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ? AND name NOT LIKE 'Demo Patient %'", Integer.class, t)).isZero();
        assertThat(admin().queryForObject("SELECT count(DISTINCT phone) FROM patients WHERE tenant_id = ?", Integer.class, t)).isEqualTo(120);
        // demo data must not leak onto the sign-up mobile, and doctors cannot sign in (no PIN) nor use a real mailbox
        assertThat(admin().queryForObject("SELECT count(*) FROM staff WHERE tenant_id = ? AND is_clinician AND email NOT LIKE '%@demo.invalid'", Integer.class, t)).isZero();
        assertThat(admin().queryForObject("SELECT count(*) FROM staff WHERE tenant_id = ? AND is_clinician AND pin_hash IS NOT NULL", Integer.class, t)).isZero();
        // the tenant is gated to demo data only
        assertThat(admin().queryForObject("SELECT data_gate FROM tenants WHERE id = ?", String.class, t)).isEqualTo("demo_only");
    }

    @Test
    void eventsCarryTenantIdAndNoMobileClinicNameOrHash() {
        String mobile = inMobile();
        UUID signup = signUpVerified(mobile);
        UUID t = readyTenant(signup);
        String hash = admin().queryForObject("SELECT mobile_hash FROM master.trial_signups WHERE id = ?", String.class, signup);
        for (String type : new String[]{"provisioning.trial.started.v1", "provisioning.job.completed.v1"}) {
            Map row = admin().queryForMap("SELECT tenant_id, payload::text AS p FROM outbox_events WHERE tenant_id = ? AND event_type = ?", t, type);
            String p = (String) row.get("p");
            assertThat(row.get("tenant_id")).isEqualTo(t);
            assertThat(p).as(type).contains(t.toString()).doesNotContain("Zebra").doesNotContain(mobile).doesNotContain(mobile.substring(3))
                    .doesNotContain(hash).doesNotContainIgnoringCase("mobile\"").doesNotContainIgnoringCase("phone").doesNotContainIgnoringCase("otp");
        }
        String started = admin().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'provisioning.trial.started.v1'", String.class, t);
        assertThat(started).contains("\"tenantId\"").contains(signup.toString());
        // no patient/staff event leaked demo identities to the outbox either
        assertThat(admin().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND payload::text LIKE '%Demo Patient%'", Integer.class, t)).isZero();
    }

    @Test
    void aSaudiTrialProvisionsEndToEndInSa() {
        String mobile = "+9665" + String.format("%08d", 10_000_000 + NUMBERS.getAndIncrement());
        UUID signup = signUpVerified(mobile);
        UUID t = readyTenant(signup);
        assertThat(admin().queryForObject("SELECT region_code FROM tenants WHERE id = ?", String.class, t)).isEqualTo("SA");
        assertThat(admin().queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ? AND is_synthetic", Integer.class, t)).isEqualTo(120);
    }

    @Test
    void anOtpFromAnotherSignupCannotVerifyAndAVerifiedSignupCannotBeReprovisioned() {
        String m1 = inMobile(), m2 = inMobile();
        UUID s1 = UUID.fromString((String) start(m1).getBody().get("signupId"));
        UUID s2 = UUID.fromString((String) start(m2).getBody().get("signupId"));
        String c1 = CODES.get(m1), c2 = CODES.get(m2);
        if (c1.equals(c2)) return; // 1-in-a-million collision: nothing to prove
        assertThat(verify(s2, c1).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // replayed code of another signup
        assertThat(verify(s1, c1).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(verify(s1, c1).getStatusCode()).isEqualTo(HttpStatus.CREATED);     // replay: same job, not a second one
        assertThat(admin().queryForObject("SELECT count(*) FROM master.provisioning_jobs WHERE trial_signup_id = ?", Integer.class, s1)).isEqualTo(1);
        readyTenant(s1);
        assertThat(verify(s1, c1).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(admin().queryForObject("SELECT count(*) FROM master.provisioning_jobs WHERE trial_signup_id = ?", Integer.class, s1)).isEqualTo(1);
        // an expired, unverified signup cannot be revived by the right code, and malformed input is a 4xx, never 500
        admin().update("UPDATE master.trial_signups SET created_at = now() - interval '11 minutes' WHERE id = ?", s2);
        assertThat(verify(s2, c2).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(http.postForEntity(url("/v1/public/trials/not-a-uuid/verify"), jsonBody(Map.of("otp", "123456")), Map.class).getStatusCode().is5xxServerError()).isFalse();
        assertThat(http.postForEntity(url("/v1/public/trials/" + s1 + "/verify"), jsonBody(Map.of()), Map.class).getStatusCode().is5xxServerError()).isFalse();
    }

    @Test
    void aSeedDemoFailureEndsInFailedStatusLeavesNoDemoRowsAndEmitsNoTrialStarted() {
        JdbcTemplate adm = admin();
        adm.execute("CREATE OR REPLACE FUNCTION qa_w6_block_demo() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN " +
                "IF NEW.email LIKE '%@demo.invalid' THEN RAISE EXCEPTION 'qa injected seed_demo failure'; END IF; RETURN NEW; END $$");
        adm.execute("CREATE TRIGGER qa_w6_block_demo BEFORE INSERT ON staff FOR EACH ROW EXECUTE FUNCTION qa_w6_block_demo()");
        try {
            String mobile = inMobile();
            UUID signup = signUpVerified(mobile);
            await().atMost(Duration.ofSeconds(90)).until(() -> "failed".equals(status(signup)));
            String jobStatus = adm.queryForObject("SELECT status FROM master.provisioning_jobs WHERE trial_signup_id = ?", String.class, signup);
            assertThat(jobStatus).isIn("failed", "rolled_back");
            assertThat(adm.queryForObject("SELECT count(*) FROM master.provisioning_job_steps s JOIN master.provisioning_jobs j ON j.id = s.job_id " +
                    "WHERE j.trial_signup_id = ? AND s.step_name = 'go_live' AND s.status = 'done'", Integer.class, signup)).isZero();
            UUID t = tenantOf(signup);
            if (t != null) {
                assertThat(adm.queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ?", Integer.class, t)).as("demo rows left behind").isZero();
                assertThat(adm.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type IN ('provisioning.trial.started.v1','provisioning.job.completed.v1')", Integer.class, t)).isZero();
            }
            // the visitor can poll again and still gets a clean "failed", never a 5xx
            assertThat(http.getForEntity(url("/v1/public/trials/" + signup + "/status"), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(status(signup)).isEqualTo("failed");
        } finally {
            adm.execute("DROP TRIGGER IF EXISTS qa_w6_block_demo ON staff");
            adm.execute("DROP FUNCTION IF EXISTS qa_w6_block_demo()");
        }
    }
}
