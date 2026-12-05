package com.nabd.hms.auth;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-030: a break-glass grant names one patient, the opener cannot review it, escalation after 72 h, exchange events. */
class Idc030BreakGlassV2ApiTest extends ApiTestBase {

    private static final String REASON = "Collapsed in waiting room, unknown history";

    @Autowired
    private BreakGlassReminderJob reminderJob;

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, UUID doctorRole) {
    }

    private Clinic clinic(String tag) {
        SeededTenant t = seedTenant();
        UUID ownerRole = seedRole(t.id(), "Owner", true, new ModuleGrant("staff", true, true, true, true, true, true, true),
                new ModuleGrant("compliance", true, false, false, true, true, false, true),
                new ModuleGrant("clinical", true, false, false, false, false, false, false, true));
        SeededStaff owner = seedStaff(t, ownerRole, "own" + tag + "@a.com", "+91" + String.format("%010d", Math.abs(tag.hashCode() % 100000) * 100L + 1), false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner), seedBreakGlassDoctorRole(t.id()));
    }

    private String doctorToken(Clinic c, String tag) {
        return loginAndGetAccessToken(seedStaff(c.t(), c.doctorRole(), "doc" + tag + "@a.com",
                "+91" + String.format("%010d", Math.abs(tag.hashCode() % 100000) * 100L + 2), false));
    }

    private ResponseEntity<Map> review(String token, UUID grantId, Map<String, Object> body) {
        return exchange("/v1/break-glass/grants/" + grantId + "/review", HttpMethod.POST, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUpToken(token, "step_up"), body), Map.class);
    }

    private int outbox(UUID tenantId, String type) {
        return inTenantTx(tenantId, () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = ?", Integer.class, type));
    }

    @Test
    void openingNeedsAPatientOfThisClinicAndPublishesAnExchangeEvent() {
        Clinic c = clinic("o1");
        String token = doctorToken(c, "o1");
        Clinic other = clinic("o2");
        UUID foreign = seedBreakGlassPatient(other.ownerToken());

        assertThat(activateBreakGlass(token, REASON, null, foreign).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map> ok = activateBreakGlass(token, REASON, null);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID grantId = UUID.fromString((String) ok.getBody().get("grantId"));
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT patient_id IS NOT NULL FROM break_glass_grants WHERE id = ?", Boolean.class, grantId))).isTrue();
        assertThat(outbox(c.t().id(), "exchange.break_glass.opened.v1")).isEqualTo(1);
        // payload never carries the reason text
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT payload::text FROM outbox_events WHERE event_type = 'exchange.break_glass.opened.v1'", String.class)))
                .doesNotContain(REASON);
    }

    @Test
    void theOpenerCannotReviewTheirOwnGrantButAnotherReviewerCan() {
        Clinic c = clinic("sr");
        String token = doctorToken(c, "sr");
        UUID grantId = UUID.fromString((String) activateBreakGlass(token, REASON, null).getBody().get("grantId"));
        exchange("/v1/auth/break-glass/" + grantId + "/deactivate", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of()), Void.class);

        // make the owner the opener: self-review must be refused
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE break_glass_grants SET staff_id = ? WHERE id = ?", c.owner().id(), grantId));
        assertThat(review(c.ownerToken(), grantId, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(outbox(c.t().id(), "exchange.break_glass.reviewed.v1")).isZero();

        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE break_glass_grants SET staff_id = (SELECT id FROM staff WHERE email = ?) WHERE id = ?",
                "docsr@a.com", grantId));
        assertThat(review(c.ownerToken(), grantId, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(outbox(c.t().id(), "exchange.break_glass.reviewed.v1")).isEqualTo(1);
    }

    @Test
    void escalatedOutcomeNeedsANote() {
        Clinic c = clinic("es");
        String token = doctorToken(c, "es");
        UUID grantId = UUID.fromString((String) activateBreakGlass(token, REASON, null).getBody().get("grantId"));
        exchange("/v1/auth/break-glass/" + grantId + "/deactivate", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of()), Void.class);

        assertThat(review(c.ownerToken(), grantId, Map.of("outcome", "escalated")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(review(c.ownerToken(), grantId, Map.of("outcome", "escalated", "note", "Refer to DPO")).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void unreviewedGrantIsEscalatedOnceAfter72Hours() {
        Clinic c = clinic("72");
        String token = doctorToken(c, "72");
        UUID grantId = UUID.fromString((String) activateBreakGlass(token, REASON, null).getBody().get("grantId"));
        exchange("/v1/auth/break-glass/" + grantId + "/deactivate", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of()), Void.class);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE break_glass_grants SET activated_at = now() - interval '80 hours', "
                + "expires_at = now() - interval '79 hours', deactivated_at = now() - interval '75 hours' WHERE id = ?", grantId));

        reminderJob.sweep();
        reminderJob.sweep();

        List<String> msgs = inTenantTx(c.t().id(), () -> jdbc.queryForList(
                "SELECT message FROM break_glass_alerts WHERE grant_id = ? AND kind = 'review_escalation'", String.class, grantId));
        assertThat(msgs).hasSize(1);
        assertThat(msgs.get(0)).doesNotContain(REASON);
    }
}
