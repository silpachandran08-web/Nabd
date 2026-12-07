package com.nabd.hms.organization.trial;

import com.nabd.hms.platform.tenant.TrialClockJob;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADM-004 AC4 and DECISIONS #95: an unconverted trial that ends is read-only (SuspendedTenantWriteBlock: reads, auth and export still pass,
 * writes get 423) with a 30-day export window and the trial_expired reason for the banner; a converted clinic that lapses keeps read
 * access with no end and no trial reason; nothing is ever deleted or locked out of reading.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm004ExportWindowApiTest extends ApiTestBase {

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired TrialClockJob job;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private Clinic trial(String endsAtSql) {
        SeededTenant t = seedTenant();
        su.update("UPDATE tenants SET status = 'trialing' WHERE id = ?", t.id());
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@e.test", String.format("+9190%08d", (int) (Math.random() * 99999999)), false);
        UUID plan = seedPlan("ew-" + UUID.randomUUID().toString().substring(0, 8), 1000, "INR", 5);
        su.update("INSERT INTO master.subscriptions (tenant_id, plan_id, mrr_cents, currency, renewal_date, status, trial_ends_at) VALUES (?,?,1000,'INR',current_date + 30,'trialing'," + endsAtSql + ")", t.id(), plan);
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    @Test
    void expiredTrial_isReadOnlyWithA30DayExportWindowAndTheBannerReason_andNothingIsDeleted() {
        Clinic c = trial("now() - interval '1 day'");
        Map before = exchange("/v1/setup/trial", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(before.get("readOnlyReason")).isNull();

        job.run();
        c = new Clinic(c.t(), c.owner(), loginAndGetAccessToken(c.owner())); // sessions end with the suspension; sign-in stays

        Instant ends = su.queryForObject("SELECT trial_ends_at FROM master.subscriptions WHERE tenant_id = ?", java.sql.Timestamp.class, c.t().id()).toInstant();
        Instant until = su.queryForObject("SELECT export_until FROM tenants WHERE id = ?", java.sql.Timestamp.class, c.t().id()).toInstant();
        assertThat(until).isEqualTo(ends.plus(30, ChronoUnit.DAYS));
        assertThat(su.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, c.t().id())).isEqualTo("suspended");

        Map banner = exchange("/v1/setup/trial", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(banner).containsEntry("readOnlyReason", "trial_expired").containsKey("exportUntil");
        // DECISIONS #95: read-only is built (423 on writes, reads and export pass)
        assertThat(exchange("/v1/patients", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "X")), Map.class).getStatusCode()).isEqualTo(HttpStatus.LOCKED);
        assertThat(exchange("/v1/setup/export-jobs", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).as("export is not write-blocked").isNotEqualTo(HttpStatus.LOCKED);

        job.run(); // a second run keeps the same window
        assertThat(su.queryForObject("SELECT export_until FROM tenants WHERE id = ?", java.sql.Timestamp.class, c.t().id()).toInstant()).isEqualTo(until);

        // after the window nothing locks or deletes: sign-in and reads stay
        su.update("UPDATE tenants SET export_until = now() - interval '5 days' WHERE id = ?", c.t().id());
        assertThat(exchange("/v1/patients", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Long.class, c.t().id())).isEqualTo(1);
    }

    @Test
    void convertedClinicThatLapses_keepsReadAccessWithNoWindowAndNoTrialReason() {
        Clinic c = trial("now() + interval '5 days'");
        su.update("UPDATE master.subscriptions SET status = 'active', trial_ends_at = NULL WHERE tenant_id = ?", c.t().id()); // converted
        su.update("UPDATE tenants SET status = 'suspended' WHERE id = ?", c.t().id()); // later non-payment
        job.run();
        assertThat(su.queryForObject("SELECT export_until FROM tenants WHERE id = ?", java.sql.Timestamp.class, c.t().id())).isNull();
        Map banner = exchange("/v1/setup/trial", HttpMethod.GET, authed(c.token()), Map.class).getBody();
        assertThat(banner.get("readOnlyReason")).isNull();
        assertThat(banner.get("exportUntil")).isNull();
        assertThat(exchange("/v1/patients", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void payingClearsTheWindow_soALaterLapseDoesNotLookLikeAnExpiredTrial() {
        Clinic c = trial("now() - interval '1 day'");
        job.run();
        assertThat(su.queryForObject("SELECT export_until FROM tenants WHERE id = ?", java.sql.Timestamp.class, c.t().id())).isNotNull();
        UUID plan = su.queryForObject("SELECT plan_id FROM master.subscriptions WHERE tenant_id = ?", UUID.class, c.t().id());
        su.update("UPDATE tenants SET status = 'active' WHERE id = ?", c.t().id());
        String op = platformLoginAndGetAccessToken(seedOperator("bill-" + UUID.randomUUID() + "@nabd.internal", "billing", false));
        var r = exchange("/v1/platform/billing/subscriptions/" + c.t().id(), HttpMethod.POST, authedJsonBody(op, Map.of("planId", plan, "renewalDate", java.time.LocalDate.now().plusDays(30).toString())), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT export_until FROM tenants WHERE id = ?", java.sql.Timestamp.class, c.t().id())).isNull();
    }
}
