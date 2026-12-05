package com.nabd.hms.billing;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-034: referral source on a visit, revenue by referrer, and referral-fee rules that exist only where the market compliance flag is on. */
class Fin034ReferralApiTest extends S10QaBillingSupport {

    private String source(String token, String kind, String name) {
        ResponseEntity<Map> r = exchange("/v1/referral-sources", HttpMethod.POST, authedJsonBody(token, Map.of("kind", kind, "name", name)), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private ResponseEntity<Map> tag(String token, String visit, String sourceId) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("referralSourceId", sourceId);
        return exchange("/v1/queue/" + visit + "/referral-source", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> report(String token) {
        LocalDate today = LocalDate.now();
        return exchange("/v1/payouts/referrals/report?from=" + today.minusDays(2) + "&to=" + today.plusDays(2), HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> putFee(String token, String referrer, Map<String, Object> body) {
        return exchange("/v1/payouts/referral-fee-rules/" + referrer, HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private void flag(String op, boolean on) {
        ResponseEntity<Map> r = exchange("/v1/platform/compliance-flags/IN/referral_fees_allowed", HttpMethod.PUT,
                authedJsonBody(op, Map.of("enabled", on, "reason", "counsel sign-off ref TEST-1")), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
    }

    private String visitWithInvoice(Env e, String sourceId, String chargeCode) {
        String visit = atCheckout(e);
        assertThat(tag(e.token(), visit, sourceId).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = checkout(e.token(), visit, List.of(line(chargeCode, 1)));
        assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
        return visit;
    }

    @Test
    void reportBySourceAndFeesAreOffByDefault() {
        Env e = env();
        String doc = source(e.token(), "doctor", "Dr Referrer");
        String camp = source(e.token(), "camp", "Health camp");
        visitWithInvoice(e, doc, "CONS");   // 400
        visitWithInvoice(e, doc, "XRAY");   // 1200
        visitWithInvoice(e, camp, "SVC");   // 500
        assertThat(tag(e.token(), atCheckout(e), UUID.randomUUID().toString()).getStatusCode()).as("unknown source").isEqualTo(HttpStatus.NOT_FOUND);

        // AC1/AC2: visits and revenue per referrer, no fee anywhere
        ResponseEntity<Map> r = report(e.token());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> items = (List<Map<String, Object>>) r.getBody().get("items");
        assertThat(items).hasSize(2);
        Map<String, Object> d = items.stream().filter(i -> doc.equals(i.get("referrerId"))).findFirst().orElseThrow();
        assertThat(((Number) d.get("visits")).longValue()).isEqualTo(2);
        assertThat(((Number) d.get("revenueMinor")).longValue()).isEqualTo(160000);
        assertThat(d.get("source")).isEqualTo("doctor");
        assertThat(items).allSatisfy(i -> assertThat(i.get("feeMinor")).isNull());

        // AC3: flag absent = off: fee rule APIs answer 403 FEATURE_DISABLED_BY_COMPLIANCE, even for the owner
        ResponseEntity<Map> put = putFee(e.token(), doc, Map.of("percent", 10));
        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put.getBody().get("code")).isEqualTo("FEATURE_DISABLED_BY_COMPLIANCE");
        assertThat(exchange("/v1/payouts/referral-fee-rules", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(e, "SELECT count(*) FROM referral_fee_rules")).isZero();

        // the desk (no billing) can tag a visit but not read revenue
        String desk = tokenFor(e, "Desk", false, false, false, false, true);
        assertThat(report(desk).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/referral-sources", HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void enablingTheFlagShowsFeeRulesAndAStatementSection() {
        Env e = env();
        String op = platformLoginAndGetAccessToken(seedOperator("dpo-" + UUID.randomUUID() + "@nabd.internal", "compliance_dpo", false));
        String doc = source(e.token(), "doctor", "Dr Referrer");
        visitWithInvoice(e, doc, "XRAY");   // 1200
        // a clinic cannot flip the flag; a non-compliance operator cannot either
        assertThat(exchange("/v1/platform/compliance-flags/IN/referral_fees_allowed", HttpMethod.PUT,
                authedJsonBody(e.token(), Map.of("enabled", true, "reason", "x")), Map.class).getStatusCode()).isIn(HttpStatus.FORBIDDEN, HttpStatus.UNAUTHORIZED);
        String sre = platformLoginAndGetAccessToken(seedOperator("sre-" + UUID.randomUUID() + "@nabd.internal", "sre", false));
        assertThat(exchange("/v1/platform/compliance-flags/IN/referral_fees_allowed", HttpMethod.PUT,
                authedJsonBody(sre, Map.of("enabled", true, "reason", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        flag(op, true);
        try {
            assertThat(putFee(e.token(), doc, Map.of("percent", 10, "fixedMinor", 5)).getStatusCode()).as("exactly one amount").isEqualTo(HttpStatus.BAD_REQUEST);
            ResponseEntity<Map> put = putFee(e.token(), doc, Map.of("percent", 10));
            assertThat(put.getStatusCode()).as(String.valueOf(put.getBody())).isEqualTo(HttpStatus.OK);
            assertThat(putFee(tokenFor(e, "Mgr", true, true, true, false, true), doc, Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(putFee(e.token(), UUID.randomUUID().toString(), Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(count(e, "SELECT count(*) FROM audit_log WHERE action = 'billing.referral_fee_rule_set'")).isEqualTo(1);

            // AC4: report shows the fee (10% of 1200 = 120.00 -> 12000 minor of 120000) and the statement has a separate section
            List<Map<String, Object>> items = (List<Map<String, Object>>) report(e.token()).getBody().get("items");
            assertThat(((Number) items.get(0).get("feeMinor")).longValue()).isEqualTo(12000);
            String month = java.time.YearMonth.from(clinicClock.today(e.tenant().id())).toString();
            assertThat(putRule(e, month)).isTrue();
        } finally {
            flag(op, false);
        }
        // off again: fee rule API refused, report has no fee, rules stay stored but unreachable
        assertThat(putFee(e.token(), doc, Map.of("percent", 10)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        List<Map<String, Object>> after = (List<Map<String, Object>>) report(e.token()).getBody().get("items");
        assertThat(after.get(0).get("feeMinor")).isNull();
    }

    @org.springframework.beans.factory.annotation.Autowired com.nabd.hms.common.ClinicClock clinicClock;

    /** Generates the doctor's statement for the month and checks the referral-fee section is present (flag on) with the fee. */
    private boolean putRule(Env e, String month) {
        exchange("/v1/payouts/rules/" + e.owner().id(), HttpMethod.PUT, authedJsonBody(e.token(), Map.of("rules", List.of(Map.of(
                "scope", "all", "basis", "billed", "percent", 10, "effectiveFrom", "2020-01-01")))), Map.class);
        List<Map<String, Object>> st = exchange("/v1/payouts/statements/generate", HttpMethod.POST, authedJsonBody(e.token(), Map.of("month", month)), List.class).getBody();
        assertThat(st).hasSize(1);
        Map<String, Object> detail = exchange("/v1/payouts/statements/" + st.get(0).get("id"), HttpMethod.GET, authed(e.token()), Map.class).getBody();
        List<Map<String, Object>> fees = (List<Map<String, Object>>) detail.get("referralFees");
        assertThat(fees).hasSize(1);
        assertThat(((Number) fees.get(0).get("feeMinor")).longValue()).isEqualTo(12000);
        return true;
    }

    @Test
    void statementHasNoReferralSectionWhenFlagOff() {
        Env e = env();
        String doc = source(e.token(), "doctor", "Dr Referrer");
        visitWithInvoice(e, doc, "XRAY");
        exchange("/v1/payouts/rules/" + e.owner().id(), HttpMethod.PUT, authedJsonBody(e.token(), Map.of("rules", List.of(Map.of(
                "scope", "all", "basis", "billed", "percent", 10, "effectiveFrom", "2020-01-01")))), Map.class);
        String month = java.time.YearMonth.from(clinicClock.today(e.tenant().id())).toString();
        List<Map<String, Object>> st = exchange("/v1/payouts/statements/generate", HttpMethod.POST, authedJsonBody(e.token(), Map.of("month", month)), List.class).getBody();
        Map<String, Object> detail = exchange("/v1/payouts/statements/" + st.get(0).get("id"), HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat(detail.get("referralFees")).isNull();
    }

    @Test
    void anotherClinicCannotTagOrSeeTheSource() {
        Env a = env(), b = env();
        String doc = source(a.token(), "doctor", "Dr A");
        assertThat(tag(b.token(), atCheckout(b), doc).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(((List<?>) exchange("/v1/referral-sources", HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items"))).isEmpty();
        assertThat(count(b, "SELECT count(*) FROM referral_sources")).isZero();
    }
}
