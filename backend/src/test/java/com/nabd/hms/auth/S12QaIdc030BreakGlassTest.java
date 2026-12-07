package com.nabd.hms.auth;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 12 QA-A, IDC-030 independent break-glass v2 checks (security + clinical safety). Test ids BG-nn: see
 * kanban/sprint-kit/reports/auto-w12-qa-a-testcases.md. Written independently of Idc030BreakGlassV2ApiTest.
 */
@ExtendWith(OutputCaptureExtension.class)
class S12QaIdc030BreakGlassTest extends ApiTestBase {

    private static final String REASON = "ZZREASONMARK collapsed in lobby unknown history";
    private static final String NOTE = "ZZNOTEMARK hiv status discussed";

    @Autowired private BreakGlassReminderJob reminderJob;
    @Autowired private org.springframework.security.oauth2.jwt.JwtEncoder encoder;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, SeededStaff doc, String docToken, String p1, String p2) {
    }

    private static String uniq() {
        return Long.toString(System.nanoTime() % 100_000_000_000L);
    }

    private static String phone() {
        return "+919" + String.format("%09d", System.nanoTime() % 1_000_000_000L);
    }

    private UUID ownerRole(UUID tid) {
        return ownerRole(tid, "Owner");
    }

    private UUID ownerRole(UUID tid, String name) {
        return seedRole(tid, name, true, fullGrant("staff"), fullGrant("clinical"), fullGrant("patients"), fullGrant("queue"),
                new ModuleGrant("compliance", true, false, false, true, true, false, true));
    }

    private UUID docRole(UUID tid, boolean compliance) {
        return docRole(tid, compliance, "Doctor");
    }

    private UUID docRole(UUID tid, boolean compliance, String name) {
        ModuleGrant clin = new ModuleGrant("clinical", true, true, true, false, false, false, false, true);
        return compliance
                ? seedRole(tid, name, false, new ModuleGrant("queue", true, true, false, false, false, false, false), clin,
                new ModuleGrant("compliance", true, false, false, false, true, false, false))
                : seedRole(tid, name, false, new ModuleGrant("queue", true, true, false, false, false, false, false), clin);
    }

    private String register(String token, String name) {
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("register " + r.getBody()).isTrue();
        return (String) r.getBody().get("id");
    }

    private Clinic clinic(boolean docCompliance) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, ownerRole(t.id()), "o" + uniq() + "@q.com", phone(), false);
        String ot = loginAndGetAccessToken(owner);
        SeededStaff doc = seedStaff(t, docRole(t.id(), docCompliance), "d" + uniq() + "@q.com", phone(), false);
        su.update("UPDATE staff SET scope = 'own_patients_only' WHERE id = ?", doc.id());
        String p1 = register(ot, "Alpha Pat");
        String p2 = register(ot, "Beta Pat");
        return new Clinic(t, owner, ot, doc, loginAndGetAccessToken(doc), p1, p2);
    }

    private String stepUp(String accessToken) {
        try {
            Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), Map.class);
            java.time.Instant now = java.time.Instant.now();
            var b = org.springframework.security.oauth2.jwt.JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now)
                    .expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString()).subject((String) c.get("sub"))
                    .claim("purpose", "break_glass").claim("sid", c.get("sid"));
            com.nabd.hms.shared.security.TokenType.STEP_UP.stamp(b, com.nabd.hms.shared.security.Audience.STEP_UP);
            return encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(b.build())).getTokenValue();
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private ResponseEntity<Map> open(String token, String stepUp, Map<String, Object> body) {
        return exchange("/v1/auth/break-glass/activate", HttpMethod.POST,
                stepUp == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private Map<String, Object> body(String patient, String reason) {
        return Map.of("reasonCode", "unconscious_patient", "reasonText", reason, "patientId", patient);
    }

    private ResponseEntity<Map> bgOpen(Clinic c, String patient) {
        ResponseEntity<Map> r = open(c.docToken(), stepUp(c.docToken()), body(patient, REASON));
        assertThat(r.getStatusCode()).as("activate " + r.getBody()).isEqualTo(HttpStatus.CREATED);
        return r;
    }

    private int get(String token, String path) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class).getStatusCode().value();
    }

    private String timeline(String patient) {
        return "/v1/clinical/patients/" + patient + "/timeline";
    }

    private ResponseEntity<Map> review(String token, String grant, Map<String, Object> body) {
        return exchange("/v1/break-glass/grants/" + grant + "/review", HttpMethod.POST, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUpToken(token, "step_up"), body), Map.class);
    }

    private void end(String token, String grant) {
        exchange("/v1/auth/break-glass/" + grant + "/deactivate", HttpMethod.POST, authedJsonBody(token, Map.of()), Void.class);
    }

    private String grantOf(ResponseEntity<Map> r) {
        return (String) r.getBody().get("grantId");
    }

    private void age(UUID grant, int endedHoursAgo) {
        su.update("UPDATE break_glass_grants SET activated_at = now() - make_interval(hours => ?), expires_at = now() - make_interval(hours => ?) + interval '30 minutes', "
                + "deactivated_at = now() - make_interval(hours => ?) WHERE id = ?", endedHoursAgo + 2, endedHoursAgo, endedHoursAgo, grant);
    }

    private int alerts(UUID tid, String grant, String kind) {
        return su.queryForObject("SELECT count(*) FROM break_glass_alerts WHERE tenant_id = ? AND grant_id = ?::uuid AND kind = ?", Integer.class, tid, grant, kind);
    }

    // ---- BG-01..05: one patient, expiry, early end ----

    @Test
    void bg01_02_03_grantReadsOnePatientOnly() {
        Clinic c = clinic(false);
        // before the grant: own_patients_only doctor cannot read the stranger
        assertThat(get(c.docToken(), timeline(c.p1()))).isEqualTo(404);
        ResponseEntity<Map> g = bgOpen(c, c.p1());
        String bg = (String) g.getBody().get("accessToken");
        assertThat(get(bg, timeline(c.p1()))).isEqualTo(200);
        assertThat(get(bg, timeline(c.p2()))).isEqualTo(404);
        assertThat(get(bg, "/v1/clinical/patients/" + c.p2() + "/conditions")).isIn(404, 403);
        // the pre-grant token carries no bg claim: nothing lifted
        assertThat(get(c.docToken(), timeline(c.p1()))).isEqualTo(404);
    }

    @Test
    void bg02b_clinicWideListsUnderGrantShowOnlyThePatient() {
        Clinic c = clinic(false);
        for (String[] pc : new String[][]{{c.p1(), "CondAlphaMark"}, {c.p2(), "CondBetaMark"}}) {
            exchange("/v1/clinical/patients/" + pc[0] + "/conditions", HttpMethod.POST,
                    authedJsonBody(c.ownerToken(), Map.of("condition", pc[1], "reviewDueDate", "2020-01-01")), Map.class);
        }
        String bg = (String) bgOpen(c, c.p1()).getBody().get("accessToken");
        for (String path : List.of("/v1/clinical/conditions/due", "/v1/clinical/encounters")) {
            ResponseEntity<String> r = exchange(path, HttpMethod.GET, authed(bg), String.class);
            assertThat(r.getBody()).as(path).doesNotContain("CondBetaMark").doesNotContain("Beta Pat");
        }
    }

    @Test
    void bg04_expiredGrantDeniedOnNextRequestWithSameToken() {
        Clinic c = clinic(false);
        ResponseEntity<Map> g = bgOpen(c, c.p1());
        String bg = (String) g.getBody().get("accessToken");
        assertThat(get(bg, timeline(c.p1()))).isEqualTo(200);
        su.update("UPDATE break_glass_grants SET expires_at = now() - interval '1 second' WHERE id = ?::uuid", grantOf(g));
        assertThat(get(bg, timeline(c.p1()))).isNotEqualTo(200);
    }

    @Test
    void bg05_endedGrantDenied_andHolderCanOpenANewOneAfterwards() {
        Clinic c = clinic(false);
        ResponseEntity<Map> g = bgOpen(c, c.p1());
        String bg = (String) g.getBody().get("accessToken");
        end(c.docToken(), grantOf(g));
        assertThat(get(bg, timeline(c.p1()))).isNotEqualTo(200);
        assertThat(open(c.docToken(), stepUp(c.docToken()), body(c.p2(), REASON)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // ---- BG-06..13: activation guards ----

    @Test
    void bg06_07_crossTenant() {
        Clinic a = clinic(false);
        Clinic b = clinic(false);
        ResponseEntity<Map> r = open(a.docToken(), stepUp(a.docToken()), body(b.p1(), REASON));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su.queryForObject("SELECT count(*) FROM break_glass_grants WHERE tenant_id = ?", Integer.class, a.t().id())).isZero();
        String grant = grantOf(bgOpen(a, a.p1()));
        end(a.docToken(), grant);
        assertThat(review(b.ownerToken(), grant, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/auth/break-glass/" + grant + "/deactivate", HttpMethod.POST, authedJsonBody(b.ownerToken(), Map.of()), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(b.ownerToken(), "/v1/break-glass/grants/" + grant + "/reads")).isEqualTo(404);
    }

    @Test
    void bg08_09_10_inputValidation() {
        Clinic c = clinic(false);
        assertThat(open(c.docToken(), stepUp(c.docToken()), Map.of("reasonCode", "unconscious_patient", "reasonText", REASON)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        for (String reason : List.of("short", "          ", "x".repeat(501), "")) {
            assertThat(open(c.docToken(), stepUp(c.docToken()), body(c.p1(), reason)).getStatusCode()).as("reason len " + reason.length())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(open(c.docToken(), stepUp(c.docToken()), Map.of("reasonCode", "whatever", "reasonText", REASON, "patientId", c.p1())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(open(c.docToken(), stepUp(c.docToken()), body("not-a-uuid", REASON)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(su.queryForObject("SELECT count(*) FROM break_glass_grants WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
    }

    @Test
    void bg11_stepUpMissingOrReplayed() {
        Clinic c = clinic(false);
        assertThat(open(c.docToken(), null, body(c.p1(), REASON)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String su1 = stepUp(c.docToken());
        ResponseEntity<Map> g = open(c.docToken(), su1, body(c.p1(), REASON));
        assertThat(g.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        end(c.docToken(), grantOf(g));
        ResponseEntity<Map> replay = open(c.docToken(), su1, body(c.p2(), REASON));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a step-up minted for another staff member / purpose
        assertThat(open(c.docToken(), stepUp(c.ownerToken()), body(c.p1(), REASON)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void bg12_13_roleAndAlreadyActive() {
        Clinic c = clinic(false);
        SeededStaff rec = seedStaff(c.t(), seedRole(c.t().id(), "Receptionist", false, new ModuleGrant("patients", true, true, true, false, false, false, false),
                new ModuleGrant("queue", true, true, true, false, false, false, false)), "r" + uniq() + "@q.com", phone(), false);
        String rt = loginAndGetAccessToken(rec);
        assertThat(open(rt, stepUp(rt), body(c.p1(), REASON)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        bgOpen(c, c.p1());
        assertThat(open(c.docToken(), stepUp(c.docToken()), body(c.p2(), REASON)).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void bg14_grantTokenIsReadOnly() {
        Clinic c = clinic(false);
        String bg = (String) bgOpen(c, c.p1()).getBody().get("accessToken");
        ResponseEntity<Map> w = exchange("/v1/clinical/patients/" + c.p1() + "/conditions", HttpMethod.POST,
                authedJsonBody(bg, Map.of("condition", "Injected", "reviewDueDate", "2030-01-01")), Map.class);
        assertThat(w.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> reg = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(bg, Map.of("name", "Zed", "phone", phone(),
                "dob", "1990-01-01", "gender", "female")), Map.class);
        assertThat(reg.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---- BG-15..20: review ----

    @Test
    void bg15_16_17_18_19_reviewRules() {
        Clinic c = clinic(true); // the doctor also holds compliance:approve, to attempt self-review through the real flow
        ResponseEntity<Map> g = bgOpen(c, c.p1());
        String grant = grantOf(g);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "justified")).getStatusCode()).as("active").isEqualTo(HttpStatus.CONFLICT);
        end(c.docToken(), grant);
        assertThat(review(c.docToken(), grant, Map.of("outcome", "justified")).getStatusCode()).as("self-review").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su.queryForObject("SELECT reviewed_at IS NULL FROM break_glass_grants WHERE id = ?::uuid", Boolean.class, grant)).isTrue();
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "escalated")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "escalated", "note", "   ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "bogus")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "justified", "revokePermission", true)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "justified")).getStatusCode()).as("replay").isEqualTo(HttpStatus.CONFLICT);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "not_justified", "note", NOTE)).getStatusCode()).as("flip outcome").isEqualTo(HttpStatus.CONFLICT);
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'exchange.break_glass.reviewed.v1'",
                Integer.class, c.t().id())).isEqualTo(1);
    }

    @Test
    void bg16_reviewerWithoutPermissionAndUnknownGrant() {
        Clinic c = clinic(false);
        String grant = grantOf(bgOpen(c, c.p1()));
        end(c.docToken(), grant);
        assertThat(review(c.docToken(), grant, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(review(c.ownerToken(), UUID.randomUUID().toString(), Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // another doctor without staff:edit cannot end the holder's grant
        SeededStaff other = seedStaff(c.t(), docRole(c.t().id(), false, "Doctor2"), "x" + uniq() + "@q.com", phone(), false);
        String g2 = grantOf(bgOpen(c, c.p2()));
        assertThat(exchange("/v1/auth/break-glass/" + g2 + "/deactivate", HttpMethod.POST, authedJsonBody(loginAndGetAccessToken(other), Map.of()), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void bg20_notJustifiedOpensIncidentAndRemovesPermission() {
        Clinic c = clinic(false);
        String grant = grantOf(bgOpen(c, c.p1()));
        end(c.docToken(), grant);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "not_justified")).getStatusCode()).as("note required").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "not_justified", "note", NOTE, "revokePermission", true)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'auth.break_glass_incident_opened'", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(open(c.docToken(), stepUp(c.docToken()), body(c.p1(), REASON)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---- BG-21/22/28: PHI hygiene and audit trail ----

    @Test
    void bg21_22_28_noPhiInEventsAuditAlertsOrLogs_andTheTrailIsComplete(CapturedOutput out) throws Exception {
        Clinic c = clinic(false);
        ResponseEntity<Map> g = bgOpen(c, c.p1());
        String grant = grantOf(g);
        String bg = (String) g.getBody().get("accessToken");
        assertThat(get(bg, timeline(c.p1()))).isEqualTo(200);
        assertThat(get(bg, timeline(c.p2()))).isEqualTo(404); // a denied read must leave a trace
        end(c.docToken(), grant);
        assertThat(review(c.ownerToken(), grant, Map.of("outcome", "escalated", "note", NOTE)).getStatusCode()).isEqualTo(HttpStatus.OK);

        UUID tid = c.t().id();
        for (String marker : List.of("ZZREASONMARK", "ZZNOTEMARK", "Alpha", "Beta Pat")) {
            assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND payload::text LIKE ?", Integer.class, tid, "%" + marker + "%"))
                    .as("outbox " + marker).isZero();
            assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND (coalesce(before::text,'') || coalesce(after::text,'')) LIKE ?",
                    Integer.class, tid, "%" + marker + "%")).as("audit " + marker).isZero();
            assertThat(su.queryForObject("SELECT count(*) FROM break_glass_alerts WHERE tenant_id = ? AND message LIKE ?", Integer.class, tid, "%" + marker + "%"))
                    .as("alerts " + marker).isZero();
        }
        assertThat(out.getAll()).doesNotContain("ZZREASONMARK").doesNotContain("ZZNOTEMARK");

        for (String action : List.of("auth.break_glass_activated", "auth.break_glass_deactivated", "auth.break_glass_reviewed")) {
            assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ? AND entity_id = ?::uuid", Integer.class, tid, action, grant))
                    .as(action).isEqualTo(1);
        }
        // events carry opaque ids only
        String opened = su.queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'exchange.break_glass.opened.v1'", String.class, tid);
        assertThat(opened).contains(c.p1()).doesNotContain("reason");
        String reviewed = su.queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'exchange.break_glass.reviewed.v1'", String.class, tid);
        assertThat(reviewed).contains("escalated").doesNotContain("note");

        // phi_read_log is written asynchronously
        Thread.sleep(3000);
        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND break_glass_grant_id = ?::uuid AND patient_id = ?::uuid",
                Integer.class, tid, grant, c.p1())).as("allowed read logged against the grant").isGreaterThanOrEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND patient_id = ?::uuid AND purpose_code = 'break_glass'",
                Integer.class, tid, c.p2())).as("denied read of another patient is logged").isGreaterThanOrEqualTo(1);
        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND patient_id = ?::uuid AND purpose_code = 'break_glass' AND break_glass_grant_id = ?::uuid",
                Integer.class, tid, c.p2(), grant)).as("denied attempt is tied to the grant so the reviewer sees it").isGreaterThanOrEqualTo(1);
    }

    // ---- BG-23..25: 72 h escalation ----

    @Test
    void bg23_24_25_escalationBoundaryAndTenantBinding() {
        Clinic a = clinic(false);
        Clinic b = clinic(false);
        SeededStaff owner2 = seedStaff(a.t(), ownerRole(a.t().id(), "Owner2"), "o2" + uniq() + "@q.com", phone(), false);
        String young = grantOf(bgOpen(a, a.p1()));
        end(a.docToken(), young);
        age(UUID.fromString(young), 71);
        String old = grantOf(bgOpen(a, a.p1()));
        end(a.docToken(), old);
        age(UUID.fromString(old), 73);
        String reviewedOld = grantOf(bgOpen(a, a.p1()));
        end(a.docToken(), reviewedOld);
        assertThat(review(a.ownerToken(), reviewedOld, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.OK);
        age(UUID.fromString(reviewedOld), 90);
        String active = grantOf(bgOpen(a, a.p2()));

        reminderJob.sweep();
        reminderJob.sweep();

        assertThat(alerts(a.t().id(), young, "review_escalation")).as("71h: not yet").isZero();
        assertThat(alerts(a.t().id(), old, "review_escalation")).as("73h: one per owner, once").isEqualTo(2);
        assertThat(alerts(a.t().id(), reviewedOld, "review_escalation")).as("reviewed: none").isZero();
        assertThat(alerts(a.t().id(), active, "review_escalation")).as("still active: none").isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM break_glass_alerts WHERE tenant_id = ? AND kind = 'review_escalation'", Integer.class, b.t().id()))
                .as("other clinic untouched").isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'auth.break_glass_review_escalated' AND entity_id = ?::uuid",
                Integer.class, a.t().id(), old)).isEqualTo(1);
        // the red alert is what the owner's compliance card reads
        ResponseEntity<Map> al = exchange("/v1/auth/break-glass/alerts", HttpMethod.GET, authed(a.ownerToken()), Map.class);
        assertThat(String.valueOf(al.getBody())).contains("review_escalation");
        // an escalated-but-unreviewed grant can still be reviewed afterwards
        assertThat(review(a.ownerToken(), old, Map.of("outcome", "justified")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(owner2.id()).isNotNull();
    }

    // ---- BG-26/27: spec gaps recorded as tests of the current behaviour ----

    @Test
    void bg26_reviewShouldNeedStepUpPerSpec() {
        Clinic c = clinic(false);
        String grant = grantOf(bgOpen(c, c.p1()));
        end(c.docToken(), grant);
        // IDC-030 api: POST /break-glass/{id}/review auth = "permission privacy:review + step-up"
        assertThat(exchange("/v1/break-glass/grants/" + grant + "/review", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("outcome", "justified")), Map.class).getStatusCode())
                .as("review without any step-up token").isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void bg27_soleReviewerHolderCannotBeReviewedByAnyoneElse() {
        SeededTenant t = seedTenant();
        UUID role = seedRole(t.id(), "Owner", true, fullGrant("staff"), fullGrant("clinical"), fullGrant("patients"),
                new ModuleGrant("compliance", true, false, false, true, true, false, true),
                new ModuleGrant("clinical", true, true, true, false, false, false, false, true));
        SeededStaff solo = seedStaff(t, role, "s" + uniq() + "@q.com", phone(), false);
        String tok = loginAndGetAccessToken(solo);
        String p = register(tok, "Solo Pat");
        ResponseEntity<Map> g = open(tok, stepUp(tok), body(p, REASON));
        if (g.getStatusCode() != HttpStatus.CREATED) { // built-in Owner may not be eligible at all: then there is no deadlock
            assertThat(g.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            return;
        }
        end(tok, grantOf(g));
        ResponseEntity<Map> r = review(tok, grantOf(g), Map.of("outcome", "justified"));
        assertThat(r.getStatusCode()).as("self-review is refused; the 72 h escalation can only alert the same person").isEqualTo(HttpStatus.FORBIDDEN);
    }
}
