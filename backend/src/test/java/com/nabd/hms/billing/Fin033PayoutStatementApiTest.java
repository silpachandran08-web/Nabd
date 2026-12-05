package com.nabd.hms.billing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.time.YearMonth;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-033: revenue-share rules, monthly statements net of refunds, approval (owner, step-up once, reason for adjustments), immutability, export. */
class Fin033PayoutStatementApiTest extends S10QaBillingSupport {

    @Autowired JwtEncoder encoder;
    @Autowired com.nabd.hms.common.ClinicClock clinicClock;

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private static Map<String, Object> rule(String scope, String ref, String basis, Object percent, Object fixed) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("scope", scope);
        if (ref != null) m.put("ref", ref);
        m.put("basis", basis);
        if (percent != null) m.put("percent", percent);
        if (fixed != null) m.put("fixedMinor", fixed);
        m.put("effectiveFrom", "2020-01-01");
        return m;
    }

    private ResponseEntity<Map> putRules(String token, Object doctor, List<Map<String, Object>> rules) {
        return exchange("/v1/payouts/rules/" + doctor, HttpMethod.PUT, authedJsonBody(token, Map.of("rules", rules)), Map.class);
    }

    private ResponseEntity<List> generate(String token, String month) {
        return exchange("/v1/payouts/statements/generate", HttpMethod.POST, authedJsonBody(token, Map.of("month", month)), List.class);
    }

    private ResponseEntity<Map> approve(String token, Object id, String stepUp, Object body) {
        return exchange("/v1/payouts/statements/" + id + "/approve", HttpMethod.POST,
                stepUp == null ? authedJsonBody(token, body) : authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private static String code(ResponseEntity<Map> r) {
        return String.valueOf(r.getBody().get("code"));
    }

    private static long l(Object o) {
        return ((Number) o).longValue();
    }

    private Map<?, ?> paid(Env e, String amountPaid, String... codes) {
        List<Map<String, Object>> lines = new java.util.ArrayList<>();
        for (String c : codes) lines.add(line(c, 1));
        ResponseEntity<Map> r = checkout(e.token(), atCheckout(e), lines);
        assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
        String id = (String) r.getBody().get("id");
        assertThat(pay(e.token(), id, "cash", amountPaid != null ? amountPaid : r.getBody().get("total")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return getInvoice(e.token(), id).getBody();
    }

    @Test
    void rulesStatementsRefundsApprovalImmutabilityAndExport() throws Exception {
        Env e = env();
        UUID tenant = e.tenant().id();
        String doctor = e.owner().id().toString();
        String month = YearMonth.from(clinicClock.today(tenant)).toString();
        String next = YearMonth.parse(month).plusMonths(1).toString();

        // AC5: a doctor with no rules gets no statement
        assertThat(generate(e.token(), month).getBody()).isEmpty();

        // rules: overlap refused; owner only; others have no payouts permission
        assertThat(code(putRules(e.token(), doctor, List.of(rule("all", null, "collected", 10, null), rule("all", null, "collected", 20, null)))))
                .isEqualTo("OVERLAPPING_RULES");
        assertThat(putRules(e.token(), doctor, List.of(rule("all", null, "collected", 10, 5))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        String desk = tokenFor(e, "Desk", true, true, true, false, true);
        assertThat(putRules(desk, doctor, List.of(rule("all", null, "collected", 10, null))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID mgrRole = seedRole(tenant, "Mgr", false, new ModuleGrant("billing", true, false, false, false, true, true, false));
        String mgr = loginAndGetAccessToken(seedStaff(e.tenant(), mgrRole, "mgr" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(code(putRules(mgr, doctor, List.of(rule("all", null, "collected", 10, null))))).as("a custom role with the flag is still not the owner").isEqualTo("OWNER_REQUIRED");

        // AC1: 60% of collected consultation fees, 40% of procedures, SVC billed 10%
        ResponseEntity<Map> set = putRules(e.token(), doctor, List.of(rule("category", "Consultation", "collected", 60, null),
                rule("category", "Procedure", "collected", 40, null), rule("head", "SVC", "billed", 10, null)));
        assertThat(set.getStatusCode()).as(String.valueOf(set.getBody())).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) set.getBody().get("rules")).hasSize(3);
        assertThat(((List<?>) putRules(e.token(), doctor, List.of(rule("category", "Consultation", "collected", 60, null),
                rule("category", "Procedure", "collected", 40, null), rule("head", "SVC", "billed", 10, null))).getBody().get("rules"))).as("same set again is a no-op").hasSize(3);

        Map<?, ?> full = paid(e, null, "CONS", "XRAY");   // 400 + 1200 fully paid
        Map<?, ?> half = paid(e, "200", "CONS");           // 400 paid 200
        Map<?, ?> svc = paid(e, null, "SVC");              // billed rule, 500
        List<?> statements = generate(e.token(), month).getBody();
        assertThat(statements).hasSize(1);
        Map<?, ?> st = (Map<?, ?>) statements.get(0);
        // collected: CONS 40000*60% + XRAY 120000*40% = 24000 + 48000; half: 20000*60% = 12000; billed SVC 50000*10% = 5000
        assertThat(l(st.get("shareMinor"))).isEqualTo(24000 + 48000 + 12000 + 5000);
        assertThat(l(st.get("grossMinor"))).isEqualTo(40000 + 120000 + 20000 + 50000);
        assertThat(st.get("status")).isEqualTo("draft");
        Object id = st.get("id");
        Map<?, ?> detail = exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat((List<?>) detail.get("lines")).hasSize(4);
        List<?> rebuilt = generate(e.token(), month).getBody();
        assertThat(rebuilt).as("a rebuild of a draft is idempotent").hasSize(1);
        id = ((Map<?, ?>) rebuilt.get(0)).get("id"); // a rebuilt draft is a new row
        assertThat(count(e, "SELECT count(*) FROM payout_statements WHERE tenant_id = ?", tenant)).isEqualTo(1);

        // AC2: a refund in the next month appears as a negative line on the next statement (payment row kind=refund, credit note for the billed rule)
        String fullId = (String) full.get("id");
        String svcId = (String) svc.get("id");
        String svcLine = (String) ((Map<?, ?>) ((List<?>) svc.get("lineItems")).get(0)).get("id");
        Instant nextStart = clinicClock.dayStart(tenant, YearMonth.parse(next).atDay(2));
        inTenantTx(tenant, () -> {
            jdbc.update("INSERT INTO invoice_payments (tenant_id, invoice_id, method, amount, kind, recorded_by, recorded_at) VALUES (?,?::uuid,'cash',-400,'refund',?,?)",
                    tenant, fullId, e.owner().id(), java.sql.Timestamp.from(nextStart));
            UUID cn = jdbc.queryForObject("INSERT INTO credit_notes (tenant_id, invoice_id, number, currency, taxable_minor, tax_minor, total_minor, issued_at, issued_by) "
                    + "VALUES (?,?::uuid,?,'INR',20000,0,20000,?,?) RETURNING id", UUID.class, tenant, svcId, "CN-T-" + UUID.randomUUID(), java.sql.Timestamp.from(nextStart), e.owner().id());
            jdbc.update("INSERT INTO credit_note_lines (tenant_id, credit_note_id, invoice_line_id, quantity, taxable_minor, tax_minor) VALUES (?,?,?::uuid,1,20000,0)", tenant, cn, svcLine);
        });
        Map<?, ?> nextSt = (Map<?, ?>) generate(e.token(), next).getBody().get(0);
        // refund 40000 of 160000 = 25%: CONS -10000 (60% = -6000), XRAY -30000 (40% = -12000); credit note -20000 at 10% = -2000
        assertThat(l(nextSt.get("shareMinor"))).isEqualTo(-6000 - 12000 - 2000);
        assertThat(l(nextSt.get("grossMinor"))).isEqualTo(-10000 - 30000 - 20000);
        assertThat(l(st.get("shareMinor"))).as("this month is not touched").isEqualTo(89000);

        // AC3: adjustments need a reason; approval needs the owner and a step-up for this statement, used once
        assertThat(approve(e.token(), id, null, Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(code(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + nextSt.get("id")), Map.of()))).as("bound to the statement").isEqualTo("STEP_UP_REQUIRED");
        assertThat(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + id), Map.of("adjustments", List.of(Map.of("amountMinor", -1000, "reason", " ")))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(approve(mgr, id, stepUp(mgr, "payout:approve:" + id), Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/payouts/statements/" + id + "/export?format=csv", HttpMethod.GET, authed(e.token()), String.class).getStatusCode())
                .as("a draft cannot be exported").isEqualTo(HttpStatus.CONFLICT);
        String su = stepUp(e.token(), "payout:approve:" + id);
        ResponseEntity<Map> ok = approve(e.token(), id, su, Map.of("adjustments", List.of(Map.of("amountMinor", -1000, "reason", "Lab fee recovered"))));
        assertThat(ok.getStatusCode()).as(String.valueOf(ok.getBody())).isEqualTo(HttpStatus.OK);
        Map<?, ?> approved = (Map<?, ?>) ok.getBody().get("statement");
        assertThat(approved.get("status")).isEqualTo("approved");
        assertThat(l(approved.get("payableMinor"))).isEqualTo(89000 - 1000);
        assertThat((List<?>) ok.getBody().get("adjustments")).hasSize(1);
        assertThat(code(approve(e.token(), id, stepUp(e.token(), "payout:approve:" + id), Map.of()))).isEqualTo("ALREADY_APPROVED");
        assertThat(approve(e.token(), nextSt.get("id"), su, Map.of()).getStatusCode()).as("the same step-up cannot approve another statement").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'billing.payout_statement_approved'", tenant)).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'billing.payout_statement.approved.v1'", tenant)).isEqualTo(1);

        // AC4: immutable (even by SQL) and exportable; a rebuild leaves it alone
        UUID stId = UUID.fromString((String) id);
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> inTenantTx(tenant, () -> jdbc.update("UPDATE payout_statements SET share_minor = 1 WHERE id = ?", stId)));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> inTenantTx(tenant, () -> jdbc.update("DELETE FROM payout_statement_lines WHERE statement_id = ?", stId)));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> inTenantTx(tenant, () -> jdbc.update("INSERT INTO payout_statement_adjustments (tenant_id, statement_id, amount_minor, reason, created_by) VALUES (?,?,5,'x',?)",
                        tenant, stId, e.owner().id())));
        assertThat(generate(e.token(), month).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(l(((Map<?, ?>) exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(e.token()), Map.class).getBody().get("statement")).get("shareMinor"))).isEqualTo(89000);
        ResponseEntity<String> csv = exchange("/v1/payouts/statements/" + id + "/export?format=csv", HttpMethod.GET, authed(e.token()), String.class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv.getBody()).contains("kind,invoice,charge_code,charge_name,basis,share").contains("adjustment").contains("Lab fee recovered").contains("total,,,,2300.00,880.00");
        ResponseEntity<byte[]> pdf = exchange("/v1/payouts/statements/" + id + "/export?format=pdf", HttpMethod.GET, authed(e.token()), byte[].class);
        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(pdf.getBody(), 0, 4)).isEqualTo("%PDF");

        // list + filters, and another clinic sees none of it
        Map<?, ?> list = exchange("/v1/payouts/statements?month=" + month + "&doctorId=" + doctor, HttpMethod.GET, authed(e.token()), Map.class).getBody();
        assertThat((List<?>) list.get("items")).hasSize(1);
        Env other = env();
        assertThat((List<?>) exchange("/v1/payouts/statements", HttpMethod.GET, authed(other.token()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(other.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/payouts/statements/" + id, HttpMethod.GET, authed(desk), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
