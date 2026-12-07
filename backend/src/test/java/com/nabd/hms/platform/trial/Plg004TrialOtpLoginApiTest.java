package com.nabd.hms.platform.trial;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.TrialOtpSender;
import com.nabd.hms.platform.provisioning.TrialProvisioner;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** PLG-OTP: edition, 3 codes per mobile per 24 h, fail-closed captcha, specialty mapping, and the owner's one-time first-login code. */
@SuppressWarnings({"unchecked", "rawtypes"})
@Import(Plg004TrialOtpLoginApiTest.Cfg.class)
class Plg004TrialOtpLoginApiTest extends ApiTestBase {

    static final Map<String, String> CODES = new ConcurrentHashMap<>();
    private static final AtomicInteger NUMBERS = new AtomicInteger((int) (System.nanoTime() % 2_000_000) + 6_000_000);

    @TestConfiguration
    static class Cfg {
        @Bean
        @Primary
        TrialOtpSender plgSender() {
            return (mobile, code, channel) -> CODES.put(mobile, code);
        }
    }

    @DynamicPropertySource
    static void pepper(DynamicPropertyRegistry r) {
        r.add("app.trial.hash-pepper", () -> "plg-pepper-" + UUID.randomUUID());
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

    private static String mobile() {
        return "+9198" + String.format("%08d", 10_000_000 + NUMBERS.getAndIncrement());
    }

    private ResponseEntity<Map> start(String mobile, String specialty, String edition) {
        Map<String, Object> b = new HashMap<>(Map.of("clinicName", "Plg Skin Clinic", "specialty", specialty, "mobile", mobile, "consentToContact", true));
        if (edition != null) b.put("edition", edition);
        return http.postForEntity(url("/v1/public/trials"), jsonBody(b), Map.class);
    }

    private ResponseEntity<Map> verify(Object id, String otp) {
        return http.postForEntity(url("/v1/public/trials/" + id + "/verify"), jsonBody(Map.of("otp", otp)), Map.class);
    }

    private Map status(UUID id, String claim) {
        HttpHeaders h = new HttpHeaders();
        if (claim != null) h.set("X-Signup-Claim", claim);
        return http.exchange(url("/v1/public/trials/" + id + "/status"), HttpMethod.GET, new HttpEntity<>(h), Map.class).getBody();
    }

    private ResponseEntity<Map> login(UUID id, String code) {
        return http.postForEntity(url("/v1/public/trials/" + id + "/login"), jsonBody(Map.of("code", code)), Map.class);
    }

    /** Signs up, verifies and waits for ready; returns {signupId, claimToken}. */
    private Object[] readySignup(String mobile, String specialty, String edition) {
        UUID id = UUID.fromString((String) start(mobile, specialty, edition).getBody().get("signupId"));
        ResponseEntity<Map> v = verify(id, CODES.get(mobile));
        assertThat(v.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        await().atMost(Duration.ofSeconds(90)).until(() -> "ready".equals(status(id, null).get("status")));
        return new Object[]{id, v.getBody().get("claimToken")};
    }

    @Test
    void aMobileGetsThreeCodesPer24HoursThenA429() {
        String m = mobile();
        for (int i = 0; i < 3; i++) {
            assertThat(start(m, "dental", null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            admin().update("UPDATE master.trial_signups SET created_at = created_at - interval '2 minutes'"); // past the 60 s cool-down, still inside 24 h
        }
        ResponseEntity<Map> fourth = start(m, "dental", null);
        assertThat(fourth.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Long.parseLong(fourth.getHeaders().getFirst("Retry-After"))).isBetween(1L, 86_401L);
        assertThat(admin().queryForObject("SELECT count(*) FROM master.trial_signups", Integer.class)).isEqualTo(3);
        admin().update("UPDATE master.trial_signups SET created_at = created_at - interval '25 hours'");
        assertThat(start(m, "dental", null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED); // the window moved on
    }

    @Test
    void theCaptchaIsFailClosedUnlessTheTestSwitchIsOn() {
        assertThatThrownBy(() -> new FailClosedTrialCaptchaVerifier().verify("anything", "203.0.113.9")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void editionIsStoredDefaultsToClinicAndAnUnknownOneIsRefused() {
        UUID a = UUID.fromString((String) start(mobile(), "dental", "polyclinic").getBody().get("signupId"));
        UUID b = UUID.fromString((String) start(mobile(), "dental", null).getBody().get("signupId"));
        assertThat(admin().queryForObject("SELECT edition FROM master.trial_signups WHERE id = ?", String.class, a)).isEqualTo("polyclinic");
        assertThat(admin().queryForObject("SELECT edition FROM master.trial_signups WHERE id = ?", String.class, b)).isEqualTo("clinic");
        assertThat(start(mobile(), "dental", "hospital").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void sandboxSpecialtyNamesAreMappedToTheCodesPricingAndTheStarterListsUse() {
        assertThat(TrialProvisioner.SPECIALTY_CODES).containsEntry("dermatology", "derma").containsEntry("general_practice", "gp").containsEntry("paediatrics", "paediatric");
        Object[] s = readySignup(mobile(), "dermatology", "polyclinic");
        assertThat(admin().queryForObject("SELECT demo_specialty FROM master.provisioning_jobs WHERE trial_signup_id = ?", String.class, s[0])).isEqualTo("derma");
        assertThat(admin().queryForObject("SELECT edition FROM master.provisioning_jobs WHERE trial_signup_id = ?", String.class, s[0])).isEqualTo("clinic");
    }

    @Test
    void theOwnerGetsOneSingleUseShortLivedCodeThatExchangesForASession() {
        Object[] s = readySignup(mobile(), "dental", null);
        UUID id = (UUID) s[0];
        String claim = (String) s[1];
        assertThat(claim).isNotBlank();

        assertThat(status(id, null).toString()).doesNotContain("loginCode");              // no claim: nothing
        assertThat(status(id, "not-the-claim").toString()).doesNotContain("loginCode");   // wrong claim: nothing
        Map issued = status(id, claim);
        String code = (String) issued.get("loginCode");
        assertThat(code).isNotBlank();
        assertThat(((Number) issued.get("loginCodeExpiresInSeconds")).longValue()).isEqualTo(120L);
        String stored = admin().queryForObject("SELECT login_code_hash FROM master.trial_signups WHERE id = ?", String.class, id);
        assertThat(stored).hasSize(64).doesNotContain(code); // only an HMAC is stored
        assertThat(admin().queryForMap("SELECT * FROM master.trial_signups WHERE id = ?", id).toString()).doesNotContain(code).doesNotContain(claim);

        assertThat(login(id, "wrong").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<Map> ok = login(id, code);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        String access = (String) ok.getBody().get("accessToken");
        assertThat(access).isNotBlank();
        assertThat(http.exchange(url("/v1/setup/trial"), HttpMethod.GET, authed(access), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(login(id, code).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);   // single use
        assertThat(status(id, claim).toString()).doesNotContain("loginCode");              // and no new code once the login happened
        UUID tenant = admin().queryForObject("SELECT created_tenant_id FROM master.provisioning_jobs WHERE trial_signup_id = ?", UUID.class, id);
        assertThat(admin().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'trial.owner_first_login'", Integer.class, tenant)).isEqualTo(1);
    }

    @Test
    void anExpiredCodeAndTooManyWrongTriesAreRefused() {
        Object[] s = readySignup(mobile(), "dental", null);
        UUID id = (UUID) s[0];
        String code = (String) status(id, (String) s[1]).get("loginCode");
        admin().update("UPDATE master.trial_signups SET login_code_expires_at = now() - interval '1 second' WHERE id = ?", id);
        assertThat(login(id, code).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String fresh = (String) status(id, (String) s[1]).get("loginCode");
        for (int i = 0; i < 5; i++) assertThat(login(id, "bad" + i).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login(id, fresh).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS); // locked even for the right code
        assertThat(login(UUID.randomUUID(), "x").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED); // an unknown sign-up looks the same
    }
}
