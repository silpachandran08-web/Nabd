package com.nabd.hms.billing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W17 QA-B FIN-034: referral-fee rules are OFF in every market unless compliance_dpo turns the market flag on; nothing leaks while off. */
@SuppressWarnings({"unchecked", "rawtypes"})
class S17QaFin034ApiTest extends S10QaBillingSupport {

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());
    @Autowired com.nabd.hms.common.ClinicClock clinicClock;

    @BeforeEach @AfterEach
    void clean() {
        su.update("DELETE FROM master.market_compliance_flags");
    }

    private Env envIn(String region) {
        UUID tid = UUID.randomUUID();
        String slug = "t" + tid.toString().replace("-", "").substring(0, 12);
        su.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,?,'UTC','live',false,0)",
                tid, slug, "QA Clinic " + slug, region, "active");
        inTenantTx(tid, () -> jdbc.update("INSERT INTO departments (tenant_id, name, is_default) VALUES (?,'General',true)", tid));
        SeededTenant t = tenantHandle(tid, slug);
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "qa" + t.id() + "@a.com", phone(), false);
        Env e = new Env(t, owner, loginAndGetAccessToken(owner));
        catalogue(t, "SVC", "Service", 500, null, 0);
        catalogue(t, "CONS", "Consultation", 400, 150.0, 0);
        catalogue(t, "XRAY", "Procedure", 1200, null, 0);
        return e;
    }

    private static final String UID = UUID.randomUUID().toString().substring(0, 8);

    private String dpo() {
        return platformLoginAndGetAccessToken(seedOperator("dpo-" + UUID.randomUUID() + "@nabd.internal", "compliance_dpo", false));
    }

    private ResponseEntity<Map> flag(String op, String region, boolean on, String reason) {
        Map<String, Object> b = new HashMap<>();
        b.put("enabled", on);
        if (reason != null) b.put("reason", reason);
        return exchange("/v1/platform/compliance-flags/" + region + "/referral_fees_allowed", HttpMethod.PUT, authedJsonBody(op, b), Map.class);
    }

    private String source(String token, String kind, String name) {
        ResponseEntity<Map> r = exchange("/v1/referral-sources", HttpMethod.POST, authedJsonBody(token, Map.of("kind", kind, "name", name)), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private void visit(Env e, String sourceId, String chargeCode) {
        String visit = atCheckout(e);
        Map<String, Object> body = new HashMap<>();
        body.put("referralSourceId", sourceId);
        assertThat(exchange("/v1/queue/" + visit + "/referral-source", HttpMethod.PUT, authedJsonBody(e.token(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(checkout(e.token(), visit, List.of(line(chargeCode, 1))).getStatusCode().is2xxSuccessful()).isTrue();
    }

    private ResponseEntity<String> reportRaw(String token) {
        LocalDate today = LocalDate.now();
        return exchange("/v1/payouts/referrals/report?from=" + today.minusDays(2) + "&to=" + today.plusDays(2), HttpMethod.GET, authed(token), String.class);
    }

    private List<Map<String, Object>> reportItems(String token) {
        ResponseEntity<Map> r = exchange("/v1/payouts/referrals/report?from=" + LocalDate.now().minusDays(2) + "&to=" + LocalDate.now().plusDays(2), HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private ResponseEntity<Map> putFee(String token, String referrer, Map<String, Object> body) {
        return exchange("/v1/payouts/referral-fee-rules/" + referrer, HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> getFees(String token) {
        return exchange("/v1/payouts/referral-fee-rules", HttpMethod.GET, authed(token), Map.class);
    }

    private void assertDisabled(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(r.getBody().get("code")).isEqualTo("FEATURE_DISABLED_BY_COMPLIANCE");
    }

    /** Generates the month's statement for the owner (payout rule 10% billed) and returns its detail JSON. */
    private Map<String, Object> statement(Env e) {
        exchange("/v1/payouts/rules/" + e.owner().id(), HttpMethod.PUT, authedJsonBody(e.token(), Map.of("rules", List.of(Map.of(
                "scope", "all", "basis", "billed", "percent", 10, "effectiveFrom", "2020-01-01")))), Map.class);
        String month = YearMonth.from(clinicClock.today(e.tenant().id())).toString();
        List<Map<String, Object>> st = exchange("/v1/payouts/statements/generate", HttpMethod.POST, authedJsonBody(e.token(), Map.of("month", month)), List.class).getBody();
        assertThat(st).hasSize(1);
        return exchange("/v1/payouts/statements/" + st.get(0).get("id"), HttpMethod.GET, authed(e.token()), Map.class).getBody();
    }

    // F1, F2, F3, F4, F5
    @Test
    void feesAreOffByDefaultInEveryMarketAndNothingIsComputedAnywhere() {
        for (String region : List.of("IN", "SA")) {
            Env e = envIn(region);
            String doc = source(e.token(), "doctor", "Dr " + region);
            visit(e, doc, "XRAY");
            assertDisabled(putFee(e.token(), doc, Map.of("percent", 10)));
            assertDisabled(putFee(e.token(), doc, Map.of("fixedMinor", 100)));
            assertDisabled(getFees(e.token()));
            assertThat(count(e, "SELECT count(*) FROM referral_fee_rules")).as(region).isZero();
            String raw = reportRaw(e.token()).getBody();
            assertThat(raw).as(region + " raw report: " + raw).doesNotContainPattern("\"feeMinor\"\\s*:\\s*[0-9]");
            assertThat(reportItems(e.token())).hasSize(1).allSatisfy(i -> assertThat(i.get("feeMinor")).isNull());
            Map<String, Object> st = statement(e);
            assertThat(st.get("referralFees")).as(region + " statement").isNull();
            // invoice carries no referral/fee data
            String visit2 = atCheckout(e);
            ResponseEntity<Map> co = checkout(e.token(), visit2, List.of(line("XRAY", 1)));
            assertThat(String.valueOf(co.getBody()).toLowerCase()).doesNotContain("referral");
            assertThat(String.valueOf(st.get("statement")).toLowerCase()).doesNotContain("referral");
        }
    }

    // F6, F7, F8, F13, F18
    @Test
    void onlyComplianceDpoCanFlipTheFlag_andItIsAudited() {
        Env e = envIn("IN");
        assertThat(exchange("/v1/platform/compliance-flags/IN/referral_fees_allowed", HttpMethod.PUT,
                authedJsonBody(e.token(), Map.of("enabled", true, "reason", "x")), Map.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/platform/compliance-flags", HttpMethod.GET, authed(e.token()), String.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/platform/compliance-flags/IN/referral_fees_allowed", HttpMethod.PUT,
                authedJsonBody("not-a-token", Map.of("enabled", true, "reason", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.exchange(url("/v1/platform/compliance-flags/IN/referral_fees_allowed"), HttpMethod.PUT,
                new HttpEntity<>("{\"enabled\":true,\"reason\":\"x\"}", jsonHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        for (String role : List.of("super_admin", "implementation", "support_engineer", "billing", "sre", "commercial")) {
            String op = platformLoginAndGetAccessToken(seedOperator(role + "-" + UUID.randomUUID() + "@nabd.internal", role, false));
            assertThat(flag(op, "IN", true, "counsel ref").getStatusCode()).as(role).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange("/v1/platform/compliance-flags", HttpMethod.GET, authed(op), String.class).getStatusCode()).as(role + " list").isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(su.queryForObject("SELECT count(*) FROM master.market_compliance_flags", Integer.class)).isZero();

        String dpo = dpo();
        assertThat(flag(dpo, "IN", true, null).getStatusCode()).as("reason required").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(flag(dpo, "IN", true, "   ").getStatusCode()).as("blank reason").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(flag(dpo, "IN", true, "x".repeat(501)).getStatusCode()).as("overlong reason").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(flag(dpo, "KSA", true, "counsel").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(flag(dpo, "XX", true, "counsel").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/platform/compliance-flags/IN/other_flag", HttpMethod.PUT, authedJsonBody(dpo, Map.of("enabled", true, "reason", "c")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su.queryForObject("SELECT count(*) FROM master.market_compliance_flags", Integer.class)).isZero();

        assertThat(flag(dpo, "IN", true, "counsel ref S17-1").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_compliance_flag.set' AND \"after\"::text LIKE '%S17-1%'", Integer.class)).as("audited with reason").isEqualTo(1);
        assertThat(flag(dpo, "IN", false, "withdrawn-A" + UID).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_compliance_flag.set' AND \"after\"::text LIKE '%withdrawn-A" + UID + "%'", Integer.class)).isEqualTo(1);
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    // F9, F10, F11, F12
    @Test
    void marketsAreIndependent_disablingHidesFeesAgain_andStoredRulesDoNotLeakWhileOff() {
        Env in = envIn("IN"), sa = envIn("SA");
        String dIn = source(in.token(), "doctor", "Dr IN"), dSa = source(sa.token(), "doctor", "Dr SA");
        visit(in, dIn, "XRAY");
        visit(sa, dSa, "XRAY");
        String dpo = dpo();
        assertThat(flag(dpo, "IN", true, "counsel ref").getStatusCode()).isEqualTo(HttpStatus.OK);
        try {
            assertThat(putFee(in.token(), dIn, Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertDisabled(putFee(sa.token(), dSa, Map.of("percent", 10)));
            assertDisabled(getFees(sa.token()));
            assertThat(reportItems(sa.token())).allSatisfy(i -> assertThat(i.get("feeMinor")).isNull());
            assertThat(statement(sa).get("referralFees")).isNull();
            assertThat(((Number) reportItems(in.token()).get(0).get("feeMinor")).longValue()).isEqualTo(12000);
            assertThat(statement(in).get("referralFees")).isNotNull();

            // data stored in SA (as if the flag had once been on) stays invisible while SA is off
            su.update("INSERT INTO referral_fee_rules (tenant_id, referrer_id, percent, updated_by) VALUES (?,?,50,?)", sa.tenant().id(), UUID.fromString(dSa), sa.owner().id());
            assertThat(reportItems(sa.token())).allSatisfy(i -> assertThat(i.get("feeMinor")).isNull());
            assertThat(reportRaw(sa.token()).getBody()).doesNotContain("60000");
            assertThat(statement(sa).get("referralFees")).isNull();

            // IN turned off again: everything hides, SA unaffected
            assertThat(flag(dpo, "IN", false, "withdrawn-" + UID).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertDisabled(getFees(in.token()));
            assertDisabled(putFee(in.token(), dIn, Map.of("percent", 20)));
            assertThat(reportItems(in.token())).allSatisfy(i -> assertThat(i.get("feeMinor")).isNull());
            assertThat(reportRaw(in.token()).getBody()).doesNotContainPattern("feeMinor\"\\s*:\\s*12000");
            assertThat(statement(in).get("referralFees")).isNull();
            assertThat(count(in, "SELECT count(*) FROM referral_fee_rules")).as("stored, not deleted").isEqualTo(1);

            // SA on alone: IN stays off; SA's stored rule appears (50% of 1200)
            assertThat(flag(dpo, "SA", true, "counsel ref SA").getStatusCode()).isEqualTo(HttpStatus.OK);
            assertDisabled(getFees(in.token()));
            assertThat(((Number) reportItems(sa.token()).get(0).get("feeMinor")).longValue()).isEqualTo(60000);
            // IN back on: the old rule is back
            assertThat(flag(dpo, "IN", true, "counsel ref again").getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(((Number) reportItems(in.token()).get(0).get("feeMinor")).longValue()).isEqualTo(12000);
        } finally {
            clean();
        }
    }

    // F14, F15, F17, F22
    @Test
    void ruleValidationBoundaries_ownerOnly_replayAndRounding() {
        Env e = envIn("IN");
        String doc = source(e.token(), "doctor", "Dr A");
        visit(e, doc, "XRAY");
        String dpo = dpo();
        flag(dpo, "IN", true, "counsel ref");
        try {
            assertThat(putFee(e.token(), doc, Map.of("percent", 0)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(putFee(e.token(), doc, Map.of("percent", 100)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(putFee(e.token(), doc, Map.of("percent", 100.01)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(putFee(e.token(), doc, Map.of("percent", -1)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(putFee(e.token(), doc, Map.of("percent", 10.123)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(putFee(e.token(), doc, Map.of("fixedMinor", -1)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(putFee(e.token(), doc, Map.of()).getStatusCode()).as("neither amount").isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(putFee(e.token(), doc, Map.of("fixedMinor", 0)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(putFee(e.token(), "not-a-uuid", Map.of("percent", 5)).getStatusCode()).isIn(HttpStatus.BAD_REQUEST, HttpStatus.NOT_FOUND);
            // rounding: 3.33% of 120000 minor = 3996.0 ; fixed 250 x 1 billed visit
            assertThat(putFee(e.token(), doc, Map.of("percent", 3.33)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(((Number) reportItems(e.token()).get(0).get("feeMinor")).longValue()).isEqualTo(3996);
            assertThat(putFee(e.token(), doc, Map.of("fixedMinor", 250)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(((Number) reportItems(e.token()).get(0).get("feeMinor")).longValue()).isEqualTo(250);
            // a manager with billing rights but not the Owner role
            String mgr = tokenFor(e, "Mgr", true, true, true, false, true);
            assertThat(putFee(mgr, doc, Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(getFees(mgr).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(reportRaw(mgr).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            // replay: same key twice -> one audit row more, same body
            String key = UUID.randomUUID().toString();
            int before = count(e, "SELECT count(*) FROM audit_log WHERE action = 'billing.referral_fee_rule_set'");
            ResponseEntity<Map> a = exchange("/v1/payouts/referral-fee-rules/" + doc, HttpMethod.PUT, withKey(e.token(), key, Map.of("percent", 7)), Map.class);
            ResponseEntity<Map> b = exchange("/v1/payouts/referral-fee-rules/" + doc, HttpMethod.PUT, withKey(e.token(), key, Map.of("percent", 7)), Map.class);
            assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(b.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(b.getBody()).isEqualTo(a.getBody());
            // T17B-BUG-1 (S4): IdempotencyFilter only wraps POST/PATCH, so @Idempotent on this PUT does nothing: the replay writes a second audit row.
            assertThat(count(e, "SELECT count(*) FROM audit_log WHERE action = 'billing.referral_fee_rule_set'")).isEqualTo(before + 2);
        } finally {
            clean();
        }
    }

    // F16
    @Test
    void referralDataNeverCrossesTenants_evenWhenFlagIsOn() {
        Env a = envIn("IN"), b = envIn("IN");
        String doc = source(a.token(), "doctor", "Dr A");
        visit(a, doc, "XRAY");
        flag(dpo(), "IN", true, "counsel ref");
        try {
            assertThat(putFee(a.token(), doc, Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(putFee(b.token(), doc, Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(((List<?>) getFees(b.token()).getBody().get("items"))).isEmpty();
            assertThat(reportItems(b.token())).isEmpty();
            assertThat(((List<?>) exchange("/v1/referral-sources", HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items"))).isEmpty();
            Map<String, Object> body = new HashMap<>();
            body.put("referralSourceId", doc);
            assertThat(exchange("/v1/queue/" + atCheckout(b) + "/referral-source", HttpMethod.PUT, authedJsonBody(b.token(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            // a's visit id used by b
            assertThat(exchange("/v1/queue/" + atCheckout(a) + "/referral-source", HttpMethod.PUT, authedJsonBody(b.token(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            clean();
        }
    }

    // F18, F19, F20, F21
    @Test
    void unauthenticatedAndMalformedRequestsFailCleanly() {
        Env e = envIn("IN");
        String doc = source(e.token(), "doctor", "Dr A");
        for (String p : List.of("/v1/referral-sources", "/v1/payouts/referral-fee-rules", "/v1/payouts/referrals/report?from=2026-01-01&to=2026-01-02")) {
            assertThat(http.exchange(url(p), HttpMethod.GET, new HttpEntity<>(jsonHeaders()), String.class).getStatusCode()).as(p).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(http.exchange(url("/v1/payouts/referral-fee-rules/" + doc), HttpMethod.PUT, new HttpEntity<>("{\"percent\":1}", jsonHeaders()), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String t = e.token();
        assertThat(exchange("/v1/payouts/referrals/report?from=2026-02-01&to=2026-01-01", HttpMethod.GET, authed(t), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/payouts/referrals/report?from=2024-01-01&to=2026-01-01", HttpMethod.GET, authed(t), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/payouts/referrals/report", HttpMethod.GET, authed(t), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/payouts/referrals/report?from=bad&to=worse", HttpMethod.GET, authed(t), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/referral-sources", HttpMethod.POST, authedJsonBody(t, Map.of("kind", "nope", "name", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/referral-sources", HttpMethod.POST, authedJsonBody(t, Map.of("kind", "doctor", "name", " ")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/referral-sources", HttpMethod.POST, authedJsonBody(t, Map.of("kind", "doctor", "name", "n".repeat(121))), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        String visit = atCheckout(e);
        Map<String, Object> clear = new HashMap<>();
        clear.put("referralSourceId", null);
        assertThat(exchange("/v1/queue/" + visit + "/referral-source", HttpMethod.PUT, authedJsonBody(t, clear), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/queue/" + UUID.randomUUID() + "/referral-source", HttpMethod.PUT, authedJsonBody(t, Map.of("referralSourceId", doc)), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/queue/" + visit + "/referral-source", HttpMethod.PUT, authedJsonBody(t, Map.of("referralSourceId", "zzz")), Map.class).getStatusCode().is4xxClientError()).isTrue();
        // reception without queue:create cannot create sources or tag
        String viewerOnly = tokenFor(e, "Bill", true, false, false, false, false);
        assertThat(exchange("/v1/referral-sources", HttpMethod.POST, authedJsonBody(viewerOnly, Map.of("kind", "doctor", "name", "z")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
