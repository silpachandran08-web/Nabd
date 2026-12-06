package com.nabd.hms.billing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ConcurrencyHarness;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** QA (independent) for FIN-033: payout rules, statements, owner approval with single-use step-up, exact decimals, immutability, tenancy, no 5xx. Cases F-01..F-17 in auto-w13-qa-b-testcases.md. */
class Fin033QaTest extends S10QaBillingSupport {

    @Autowired JwtEncoder encoder;
    @Autowired com.nabd.hms.common.ClinicClock clinicClock;

    // ---- helpers ----

    private String stepUp(String access, String target, String subOverride, long ttl) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now.minusSeconds(Math.max(0, -ttl) + 1)).expiresAt(now.plusSeconds(ttl)).id(UUID.randomUUID().toString())
                .subject(subOverride != null ? subOverride : (String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private String stepUp(String access, String target) throws Exception {
        return stepUp(access, target, null, 300);
    }

    private static Map<String, Object> rule(String scope, String ref, String basis, Object percent, Object fixed, String from, String to) {
        Map<String, Object> m = new HashMap<>();
        m.put("scope", scope);
        if (ref != null) m.put("ref", ref);
        m.put("basis", basis);
        if (percent != null) m.put("percent", percent);
        if (fixed != null) m.put("fixedMinor", fixed);
        m.put("effectiveFrom", from);
        if (to != null) m.put("effectiveTo", to);
        return m;
    }

    private static Map<String, Object> rule(String scope, String ref, String basis, Object percent) {
        return rule(scope, ref, basis, percent, null, "2020-01-01", null);
    }

    private ResponseEntity<Map> putRules(String token, Object doctor, Object rules) {
        return exchange("/v1/payouts/rules/" + doctor, HttpMethod.PUT, authedJsonBody(token, Map.of("rules", rules)), Map.class);
    }

    private ResponseEntity<List> generate(String token, String month) {
        return exchange("/v1/payouts/statements/generate", HttpMethod.POST, authedJsonBody(token, Map.of("month", month)), List.class);
    }

    private ResponseEntity<String> generateRaw(String token, String month) {
        return exchange("/v1/payouts/statements/generate", HttpMethod.POST, authedJsonBody(token, Map.of("month", month)), String.class);
    }

    private ResponseEntity<Map> approve(String token, Object id, String su, Object body) {
        return exchange("/v1/payouts/statements/" + id + "/approve", HttpMethod.POST,
                su == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "X-Step-Up-Token", su, body), Map.class);
    }

    private String month(Env e) {
        return YearMonth.from(clinicClock.today(e.tenant().id())).toString();
    }

    private static void no5xx(ResponseEntity<?> r, String what) {
        assertThat(r.getStatusCode().value()).as("%s -> %s %s", what, r.getStatusCode(), r.getBody()).isLessThan(500);
    }

    private static long l(Object o) {
        return ((Number) o).longValue();
    }

    private Map<?, ?> paid(Env e, String amountPaid, String code, int qty) {
        ResponseEntity<Map> r = checkout(e.token(), atCheckout(e), List.of(line(code, qty)));
        assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
        String id = (String) r.getBody().get("id");
        assertThat(pay(e.token(), id, "cash", amountPaid != null ? amountPaid : r.getBody().get("total")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return getInvoice(e.token(), id).getBody();
    }

    /** Owner = doctor of every invoice; rules set; one paid SVC invoice (500.00); returns the draft statement. */
    private Map<?, ?> draft(Env e, Object percent) {
        assertThat(putRules(e.token(), e.owner().id(), List.of(rule("all", null, "collected", percent))).getStatusCode()).isEqualTo(HttpStatus.OK);
        paid(e, null, "SVC", 1);
        List<?> st = generate(e.token(), month(e)).getBody();
        assertThat(st).hasSize(1);
        return (Map<?, ?>) st.get(0);
    }

    private static BigDecimal halfUp(BigDecimal v) {
        return v.setScale(0, RoundingMode.HALF_UP);
    }

    // ---- F-01, F-02: access ----

    @Test
    void f01f02_accessMatrix_noToken401_desk403_customRoleNotOwner() throws Exception {
        Env e = env();
        Map<?, ?> st = draft(e, 10);
        Object id = st.get("id");
        String doc = e.owner().id().toString();
        for (String[] ep : new String[][]{{"GET", "/v1/payouts/rules/" + doc}, {"GET", "/v1/payouts/statements"}, {"GET", "/v1/payouts/statements/" + id},
                {"GET", "/v1/payouts/statements/" + id + "/export"}}) {
            ResponseEntity<String> anon = exchange(ep[1], HttpMethod.valueOf(ep[0]), new HttpEntity<>(new HttpHeaders()), String.class);
            assertThat(anon.getStatusCode()).as(ep[1]).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        String desk = tokenFor(e, "Desk", true, true, true, false, true);
        assertThat(exchange("/v1/payouts/rules/" + doc, HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/payouts/statements", HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(putRules(desk, doc, List.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(generateRaw(desk, month(e)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(approve(desk, id, stepUp(desk, "payout:approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/payouts/statements/" + id + "/export", HttpMethod.GET, authed(desk), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        UUID mgrRole = seedRole(e.tenant().id(), "Mgr", false, new ModuleGrant("billing", true, false, false, false, true, true, false));
        String mgr = loginAndGetAccessToken(seedStaff(e.tenant(), mgrRole, "mgr" + UUID.randomUUID() + "@a.com", phone(), false));
        ResponseEntity<Map> put = putRules(mgr, doc, List.of(rule("all", null, "collected", 5)));
        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put.getBody().get("code")).isEqualTo("OWNER_REQUIRED");
        ResponseEntity<Map> ap = approve(mgr, id, stepUp(mgr, "payout:approve:" + id), Map.of());
        assertThat(ap.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // the draft is untouched and still approvable by the owner
        assertThat(((Map<?, ?>) exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody().get("statement")).get("status")).isEqualTo("draft");
    }

    // ---- F-03, F-04: validation never 5xx ----

    @Test
    void f03f04_validationReturns4xxNeverFiveHundred() {
        Env e = env();
        String doc = e.owner().id().toString();
        List<Object> bad = List.of(
                List.of(rule("all", null, "collected", "100.01")), List.of(rule("all", null, "collected", "12.345")), List.of(rule("all", null, "collected", -1)),
                List.of(rule("all", null, "collected", null, -1, "2020-01-01", null)), List.of(rule("all", null, "collected", 10, 5, "2020-01-01", null)),
                List.of(rule("all", null, "collected", null)), List.of(rule("bogus", null, "collected", 10)), List.of(rule("all", null, "bogus", 10)),
                List.of(rule("all", "SVC", "collected", 10)), List.of(rule("head", null, "collected", 10)),
                List.of(rule("all", null, "collected", 10, null, "2025-02-01", "2025-01-01")), List.of(rule("all", null, "collected", 10, null, "not-a-date", null)),
                java.util.Collections.nCopies(51, rule("all", null, "collected", 10)));
        for (Object b : bad) {
            ResponseEntity<Map> r = putRules(e.token(), doc, b);
            assertThat(r.getStatusCode().value()).as("%s -> %s", b.toString().substring(0, Math.min(90, b.toString().length())), r.getBody()).isBetween(400, 422);
        }
        assertThat(putRules(e.token(), UUID.randomUUID(), List.of(rule("all", null, "collected", 10))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/payouts/rules/" + doc, HttpMethod.PUT, authedJsonBody(e.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/payouts/rules/not-a-uuid", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        for (String m : new String[]{"2026-13", "", "abc", "2026-1", "99999-01"}) {
            no5xx(generateRaw(e.token(), m), "generate " + m);
            assertThat(generateRaw(e.token(), m).getStatusCode().is4xxClientError()).as("generate '%s'", m).isTrue();
        }
        for (String m : new String[]{"0000-01", "9999-12", "1900-01"}) {
            no5xx(generateRaw(e.token(), m), "generate " + m);
        }
        assertThat(exchange("/v1/payouts/statements?month=2026-13", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/payouts/statements?cursor=zzz", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/payouts/statements?doctorId=xyz", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/payouts/statements/" + UUID.randomUUID(), HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/payouts/statements/" + UUID.randomUUID() + "/export", HttpMethod.GET, authed(e.token()), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- F-05..F-08: exact decimals ----

    @Test
    void f05_roundingIsHalfUpPerLine_andStatementTotalIsTheSumOfLines() {
        Env e = env();
        assertThat(putRules(e.token(), e.owner().id(), List.of(rule("all", null, "collected", "0.01"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        // CONS 400.00 paid 50.00: basis 5000 minor, 0.01% = 0.5 minor -> half-up 1; two such invoices -> 2 (rounded per line, not on the sum)
        paid(e, "50", "CONS", 1);
        paid(e, "50", "CONS", 1);
        Map<?, ?> st = (Map<?, ?>) generate(e.token(), month(e)).getBody().get(0);
        assertThat(l(st.get("grossMinor"))).isEqualTo(10000);
        assertThat(l(st.get("shareMinor"))).isEqualTo(2);
        List<?> lines = (List<?>) ((Map<?, ?>) exchange("/v1/payouts/statements/" + st.get("id"), HttpMethod.GET, authed(e.token()), Map.class).getBody()).get("lines");
        assertThat(lines).hasSize(2);
        assertThat(lines.stream().mapToLong(x -> l(((Map<?, ?>) x).get("shareMinor"))).sum()).isEqualTo(l(st.get("shareMinor")));
        assertThat(lines.stream().mapToLong(x -> l(((Map<?, ?>) x).get("basisMinor"))).sum()).isEqualTo(l(st.get("grossMinor")));
    }

    @Test
    void f06_f07_percentAndFixedOnAThirdCollected_matchBigDecimalHalfUp() {
        Env e = env();
        assertThat(putRules(e.token(), e.owner().id(), List.of(rule("head", "XRAY", "collected", "33.33"), rule("head", "SVC", "collected", null, 333, "2020-01-01", null),
                rule("head", "CONS", "collected", "0"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        paid(e, "400", "XRAY", 1);       // 1200.00 total, 400.00 paid: fraction 1/3
        paid(e, "500", "SVC", 3);        // 1500.00 total fully paid: fixed 333 x 3
        paid(e, null, "CONS", 1);        // 0% rule
        BigDecimal frac = BigDecimal.valueOf(40000).divide(BigDecimal.valueOf(120000), 12, RoundingMode.HALF_UP);
        BigDecimal basis = halfUp(BigDecimal.valueOf(120000).multiply(frac));
        BigDecimal share = BigDecimal.valueOf(basis.longValue()).multiply(new BigDecimal("33.33")).divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP);
        // SVC x3 at 500 each = 1500.00, paid 500.00 -> fraction 1/3 as well: 333 * 3 / 3 = 333
        List<?> out = generate(e.token(), month(e)).getBody();
        assertThat(out).hasSize(1);
        Map<?, ?> st = (Map<?, ?>) out.get(0);
        Map<?, ?> d = exchange("/v1/payouts/statements/" + st.get("id"), HttpMethod.GET, authed(e.token()), Map.class).getBody();
        Map<String, Long> byCode = new HashMap<>();
        for (Object o : (List<?>) d.get("lines")) byCode.merge((String) ((Map<?, ?>) o).get("chargeCode"), l(((Map<?, ?>) o).get("shareMinor")), Long::sum);
        assertThat(byCode.get("XRAY")).isEqualTo(share.longValue());
        assertThat(byCode.get("SVC")).as("fixed 333 x qty 3 x fraction 1/3").isEqualTo(333L);
        assertThat(byCode.getOrDefault("CONS", 0L)).as("a 0% rule pays nothing").isZero();
        assertThat(l(st.get("shareMinor"))).isEqualTo(byCode.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void f08_mostSpecificRuleWins_andOutOfDateRulesPayNothing() {
        Env e = env();
        String y = String.valueOf(LocalDate.now().getYear());
        assertThat(putRules(e.token(), e.owner().id(), List.of(rule("all", null, "collected", 10), rule("category", "Consultation", "collected", 60),
                rule("head", "CONS", "collected", 70), rule("head", "SVC", "collected", 90, null, "2000-01-01", "2000-12-31"),
                rule("head", "XRAY", "collected", 90, null, (Integer.parseInt(y) + 1) + "-01-01", null))).getStatusCode()).isEqualTo(HttpStatus.OK);
        paid(e, null, "CONS", 1);
        paid(e, null, "XRAY", 1);
        Map<?, ?> st = (Map<?, ?>) generate(e.token(), month(e)).getBody().get(0);
        // CONS 400.00: head 70% = 28000; XRAY 1200.00: future head rule is not active, falls to "all" 10% = 12000; SVC not sold
        assertThat(l(st.get("shareMinor"))).isEqualTo(28000 + 12000);
        // doctor whose only rule starts next year gets no statement at all
        Env f = env();
        assertThat(putRules(f.token(), f.owner().id(), List.of(rule("all", null, "collected", 10, null, (Integer.parseInt(y) + 1) + "-01-01", null))).getStatusCode()).isEqualTo(HttpStatus.OK);
        paid(f, null, "CONS", 1);
        assertThat(generate(f.token(), month(f)).getBody()).isEmpty();
    }

    // ---- F-09, F-14: overflow boundaries ----

    @Test
    void f09_hugeFixedRuleTimesQuantityDoesNotCrash() {
        Env e = env();
        assertThat(putRules(e.token(), e.owner().id(), List.of(rule("all", null, "billed", null, Long.MAX_VALUE, "2020-01-01", null))).getStatusCode().value()).isLessThan(500);
        paid(e, null, "SVC", 2);
        ResponseEntity<String> g = generateRaw(e.token(), month(e));
        assertThat(g.getStatusCode().value()).as("generate with fixedMinor=Long.MAX x qty 2 -> %s", g.getBody()).isLessThan(500);
    }

    @Test
    void f14_adjustmentsThatOverflowAreRejectedNotWrapped() throws Exception {
        Env e = env();
        Map<?, ?> st = draft(e, 10);
        Object id = st.get("id");
        String su = stepUp(e.token(), "payout:approve:" + id);
        ResponseEntity<Map> r = approve(e.token(), id, su, Map.of("adjustments", List.of(
                Map.of("amountMinor", Long.MAX_VALUE, "reason", "a"), Map.of("amountMinor", Long.MAX_VALUE, "reason", "b"))));
        assertThat(r.getStatusCode().value()).as("two adjustments of Long.MAX -> %s %s", r.getStatusCode(), r.getBody()).isBetween(400, 422);
    }

    // ---- F-10, F-11, F-12: approval ----

    @Test
    void f10_approvalWithoutAValidBoundStepUpIsRefusedAndLeavesNoTrace() throws Exception {
        Env e = env();
        Object id = draft(e, 10).get("id");
        String desk = tokenFor(e, "Desk2", true, true, true, false, true);
        Map<String, Object> noAdj = Map.of();
        assertThat(approve(e.token(), id, null, noAdj).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(approve(e.token(), id, "garbage", noAdj).getStatusCode().value()).isIn(401, 403);
        assertThat(approve(e.token(), id, e.token(), noAdj).getStatusCode().value()).as("an access token is not a step-up").isIn(401, 403);
        assertThat(approve(e.token(), id, stepUp(desk, "payout:approve:" + id), noAdj).getStatusCode().value()).as("another staff member's step-up").isIn(401, 403);
        assertThat(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + id, e.owner().id().toString(), -120), noAdj).getStatusCode().value()).as("expired").isIn(401, 403);
        assertThat(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + UUID.randomUUID()), noAdj).getStatusCode()).as("bound to another statement").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(approve(e.token(), id, stepUp(e.token(), "some-other-action"), noAdj).getStatusCode()).as("bound to another action").isEqualTo(HttpStatus.FORBIDDEN);
        UUID ghost = UUID.randomUUID();
        assertThat(approve(e.token(), ghost, stepUp(e.token(), "payout:approve:" + ghost), noAdj).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count(e, "SELECT count(*) FROM payout_statements WHERE tenant_id = ? AND status = 'approved'", e.tenant().id())).isZero();
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.payout_statement_approved'", e.tenant().id())).isZero();
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payout_statement.approved.v1'", e.tenant().id())).isZero();
    }

    @Test
    void f11_badAdjustmentsAre400_andRollBackCompletely() throws Exception {
        Env e = env();
        Object id = draft(e, 10).get("id");
        String su = stepUp(e.token(), "payout:approve:" + id);
        List<Object> bads = new ArrayList<>();
        bads.add(List.of(Map.of("amountMinor", 0, "reason", "zero")));
        Map<String, Object> noAmount = new HashMap<>();
        noAmount.put("reason", "x");
        bads.add(List.of(noAmount));
        bads.add(List.of(Map.of("amountMinor", 5, "reason", "")));
        bads.add(List.of(Map.of("amountMinor", 5, "reason", "x".repeat(501))));
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) many.add(Map.of("amountMinor", 1, "reason", "r" + i));
        bads.add(many);
        // a valid one first then an invalid one: nothing of the first may persist
        bads.add(List.of(Map.of("amountMinor", 7, "reason", "valid"), Map.of("amountMinor", 5, "reason", " ")));
        for (Object adj : bads) {
            ResponseEntity<Map> r = approve(e.token(), id, su, Map.of("adjustments", adj));
            assertThat(r.getStatusCode().value()).as(String.valueOf(r.getBody())).isBetween(400, 422);
        }
        assertThat(count(e, "SELECT count(*) FROM payout_statement_adjustments WHERE tenant_id = ?", e.tenant().id())).as("no adjustment row survives a refused approval").isZero();
        assertThat(count(e, "SELECT count(*) FROM payout_statements WHERE tenant_id = ? AND status = 'draft'", e.tenant().id())).isEqualTo(1);
        // the step-up was not spent by the refusals
        assertThat(approve(e.token(), id, su, Map.of("adjustments", List.of(Map.of("amountMinor", -500, "reason", "Equipment fee")))).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void f12_approvalOnce_replayRefused_auditAndEventOnce_eventHasNoMoney() throws Exception {
        Env e = env();
        Map<?, ?> st = draft(e, 10);
        Object id = st.get("id");
        String su = stepUp(e.token(), "payout:approve:" + id);
        ResponseEntity<Map> ok = approve(e.token(), id, su, Map.of("adjustments", List.of(Map.of("amountMinor", -1000, "reason", "Lab recovery"))));
        assertThat(ok.getStatusCode()).as(String.valueOf(ok.getBody())).isEqualTo(HttpStatus.OK);
        Map<?, ?> s = (Map<?, ?>) ok.getBody().get("statement");
        assertThat(s.get("status")).isEqualTo("approved");
        assertThat(s.get("approvedAt")).isNotNull();
        assertThat(l(s.get("payableMinor"))).isEqualTo(l(s.get("shareMinor")) + l(s.get("adjustmentsMinor")));
        // replay of the same token on the same statement: 409 not 500; on a statement it is not bound to: 403
        ResponseEntity<Map> replay = approve(e.token(), id, su, Map.of());
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(replay.getBody().get("code")).isEqualTo("ALREADY_APPROVED");
        assertThat(approve(e.token(), UUID.randomUUID(), su, Map.of()).getStatusCode().value()).isIn(403, 404);
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.payout_statement_approved'", e.tenant().id())).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payout_statement.approved.v1'", e.tenant().id())).isEqualTo(1);
        String payload = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payout_statement.approved.v1'", String.class, e.tenant().id()));
        assertThat(payload).contains(String.valueOf(id)).doesNotContain("shareMinor").doesNotContain("1000").doesNotContain("Lab recovery");
        assertThat(count(e, "SELECT count(*) FROM payout_statement_adjustments WHERE tenant_id = ?", e.tenant().id())).isEqualTo(1);
    }

    @Test
    void f13_parallelApprovalsWithDifferentStepUps_oneWins() throws Exception {
        Env e = env();
        Object id = draft(e, 10).get("id");
        List<Callable<ResponseEntity<Map>>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String su = stepUp(e.token(), "payout:approve:" + id);
            tasks.add(() -> approve(e.token(), id, su, Map.of()));
        }
        List<Integer> codes = ConcurrencyHarness.race(tasks).stream().map(r -> r.getStatusCode().value()).toList();
        assertThat(codes.stream().filter(c -> c == 200).count()).as("%s", codes).isEqualTo(1);
        assertThat(codes.stream().filter(c -> c == 409).count()).as("%s", codes).isEqualTo(3);
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payout_statement.approved.v1'", e.tenant().id())).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.payout_statement_approved'", e.tenant().id())).isEqualTo(1);
    }

    // ---- F-15: immutability ----

    @Test
    void f15_approvedStatementDoesNotMoveWhenRulesChangeOrItIsRegenerated_andExportMatchesToTheCent() throws Exception {
        Env e = env();
        Map<?, ?> st = draft(e, 10);
        Object id = st.get("id");
        assertThat(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        // the rule the statement used is replaced; more money comes in; regenerate
        assertThat(putRules(e.token(), e.owner().id(), List.of(rule("all", null, "collected", 99))).getStatusCode()).isEqualTo(HttpStatus.OK);
        paid(e, null, "XRAY", 1);
        List<?> again = generate(e.token(), month(e)).getBody();
        assertThat(again).hasSize(1);
        Map<?, ?> back = (Map<?, ?>) again.get(0);
        assertThat(back.get("id")).isEqualTo(id);
        assertThat(back.get("status")).isEqualTo("approved");
        assertThat(l(back.get("shareMinor"))).isEqualTo(l(st.get("shareMinor")));
        Map<?, ?> d = exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat((List<?>) d.get("lines")).hasSize(1);
        assertThat(l(((Map<?, ?>) ((List<?>) d.get("lines")).get(0)).get("shareMinor"))).isEqualTo(5000);
        String csv = exchange("/v1/payouts/statements/" + id + "/export?format=csv", HttpMethod.GET, authed(e.token()), String.class).getBody();
        assertThat(csv).contains("total,,,,500.00,50.00");
        // direct SQL
        UUID sid = UUID.fromString((String) id);
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE payout_statements SET status = 'draft' WHERE id = ?", sid)));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> inTenantTx(e.tenant().id(), () -> jdbc.update("DELETE FROM payout_statements WHERE id = ?", sid)));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE payout_statement_lines SET share_minor = 1 WHERE statement_id = ?", sid)));
    }

    // ---- F-16: tenancy ----

    @Test
    void f16_anotherClinicCannotSeeRulesStatementsApproveOrExport() throws Exception {
        Env a = env();
        Env b = env();
        Map<?, ?> st = draft(a, 10);
        Object id = st.get("id");
        String docA = a.owner().id().toString();
        assertThat(putRules(b.token(), docA, List.of(rule("all", null, "collected", 50))).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> rules = exchange("/v1/payouts/rules/" + docA, HttpMethod.GET, authed(b.token()), Map.class);
        if (rules.getStatusCode().is2xxSuccessful()) assertThat((List<?>) rules.getBody().get("rules")).isEmpty();
        assertThat(exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(b.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/payouts/statements/" + id + "/export?format=csv", HttpMethod.GET, authed(b.token()), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(approve(b.token(), id, stepUp(b.token(), "payout:approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List<?>) exchange("/v1/payouts/statements?doctorId=" + docA, HttpMethod.GET, authed(b.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat(generate(b.token(), month(b)).getBody()).isEmpty();
        // A is intact
        assertThat(((Map<?, ?>) exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(a.token()), Map.class).getBody().get("statement")).get("status")).isEqualTo("draft");
        assertThat((List<?>) exchange("/v1/payouts/rules/" + docA, HttpMethod.GET, authed(a.token()), Map.class).getBody().get("rules")).hasSize(1);
    }

    // ---- F-17: export ----

    @Test
    void f17_exportRefusalsAndFormulaInjectionGuard() throws Exception {
        Env e = env();
        Object id = draft(e, 10).get("id");
        assertThat(exchange("/v1/payouts/statements/" + id + "/export?format=csv", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange("/v1/payouts/statements/" + id + "/export?format=xml", HttpMethod.GET, authed(e.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        String reason = "=HYPERLINK(\"http://evil\")";
        assertThat(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + id), Map.of("adjustments", List.of(Map.of("amountMinor", -100, "reason", reason)))).getStatusCode()).isEqualTo(HttpStatus.OK);
        String csv = exchange("/v1/payouts/statements/" + id + "/export?format=csv", HttpMethod.GET, authed(e.token()), String.class).getBody();
        assertThat(csv).as("a cell starting with = is neutralised").doesNotContain(",=HYPERLINK").contains("'=HYPERLINK");
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.payout_statement_exported'", e.tenant().id())).isEqualTo(1);
    }
}
