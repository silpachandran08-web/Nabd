package com.nabd.hms.qa;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 5 QA-A, ADM-048: permission denial, tenant isolation, boundaries, bad input, group totals. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW5QaARevenueApiTest extends ApiTestBase {

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String ph() {
        return "+9198" + (10000000 + (int) (Math.random() * 89999999));
    }

    private SeededStaff owner(SeededTenant t) {
        return seedStaff(t, seedFullAccessRole(t.id()), "w5a-" + UUID.randomUUID() + "@a.com", ph(), false);
    }

    private String patient(String token) {
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Asha Rao", "phone", "+9197" + (10000000 + (int) (Math.random() * 89999999)),
                "dob", "1980-02-02", "gender", "female", "confirmedNotDuplicate", true)), Map.class).getBody().get("id");
    }

    private void invoice(SeededStaff s, String patient, String number, String svc, String lineTotal, String total, String status, Timestamp at, String payerShare) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO invoices (id, tenant_id, invoice_number, patient_id, doctor_id, subtotal, tax, total, status, created_by, created_at, payer_id, payer_share) "
                        + "VALUES (?,?,?,?::uuid,?,?::numeric,0,?::numeric,?,?,?,?,?::numeric)",
                id, s.tenantId(), number, patient, s.id(), lineTotal, total, status, s.id(), at, payerShare == null ? null : UUID.randomUUID(), payerShare == null ? "0" : payerShare);
        su().update("INSERT INTO invoice_line_items (tenant_id, invoice_id, charge_code, charge_name, category, quantity, unit_price, line_total) VALUES (?,?,?,?,?,1,?::numeric,?::numeric)",
                s.tenantId(), id, svc, svc, "consultation", lineTotal, lineTotal);
    }

    private static Timestamp at(LocalDate d, int h, int m) {
        return Timestamp.from(d.atTime(h, m).toInstant(ZoneOffset.UTC));
    }

    private ResponseEntity<Map> get(String token, String q) {
        return exchange("/v1/reports/revenue?" + q, HttpMethod.GET, authed(token), Map.class);
    }

    @Test
    void permissionDenied_withoutReportsView() {
        SeededTenant t = seedTenant();
        SeededStaff s = seedStaff(t, seedRole(t.id(), "NoReports", false, fullGrant("patients")), "nr-" + UUID.randomUUID() + "@a.com", ph(), false);
        assertThat(get(loginAndGetAccessToken(s), "groupBy=service").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/reports/revenue", HttpMethod.GET, authed("garbage"), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void tenantIsolation_otherClinicSeesNothing() {
        SeededTenant a = seedTenant(), b = seedTenant();
        SeededStaff sa = owner(a), sb = owner(b);
        String ta = loginAndGetAccessToken(sa), tb = loginAndGetAccessToken(sb);
        LocalDate d = LocalDate.now(ZoneOffset.UTC).minusDays(2);
        invoice(sa, patient(ta), "ISO-1", "Consult", "700.00", "700.00", "paid", at(d, 10, 0), null);
        for (String g : new String[]{"service", "doctor", "payer"}) {
            Map<String, Object> r = get(tb, "groupBy=" + g + "&from=" + d + "&to=" + d).getBody();
            assertThat(((Number) r.get("totalMinor")).longValue()).as(g).isZero();
            assertThat((List) r.get("rows")).as(g).isEmpty();
        }
        assertThat(((Number) get(ta, "groupBy=doctor&from=" + d + "&to=" + d).getBody().get("totalMinor")).longValue()).isEqualTo(70000L);
    }

    @Test
    void boundaryDaysInclusive_andBadInputIs4xx() {
        SeededTenant t = seedTenant();
        SeededStaff s = owner(t);
        String tok = loginAndGetAccessToken(s);
        String p = patient(tok);
        LocalDate d = LocalDate.now(ZoneOffset.UTC).minusDays(5);
        invoice(s, p, "B-1", "Consult", "100.00", "100.00", "paid", at(d, 0, 0), null);       // first minute of from
        invoice(s, p, "B-2", "Consult", "200.00", "200.00", "paid", at(d, 23, 59), null);     // last minute of to
        invoice(s, p, "B-3", "Consult", "400.00", "400.00", "paid", at(d.plusDays(1), 0, 0), null); // next day: excluded
        invoice(s, p, "B-4", "Consult", "800.00", "800.00", "paid", at(d.minusDays(1), 23, 59), null); // previous day: excluded
        assertThat(((Number) get(tok, "groupBy=service&from=" + d + "&to=" + d).getBody().get("totalMinor")).longValue()).isEqualTo(30000L);
        assertThat(get(tok, "groupBy=service&from=2026-13-45").getStatusCode().value()).isBetween(400, 499);
        assertThat(get(tok, "groupBy=service&from=abc&to=def").getStatusCode().value()).isBetween(400, 499);
        assertThat(get(tok, "groupBy=SERVICE").getStatusCode().value()).isLessThan(500);
        assertThat(get(tok, "groupBy=").getStatusCode().value()).isLessThan(500);
        ResponseEntity<Map> inverted = get(tok, "groupBy=service&from=" + d + "&to=" + d.minusDays(3));
        assertThat(inverted.getStatusCode().value()).as("from after to").isLessThan(500);
        ResponseEntity<Map> huge = get(tok, "groupBy=service&from=1900-01-01&to=2999-12-31");
        assertThat(huge.getStatusCode().value()).as("huge range").isLessThan(500);
        assertThat(get(tok, "groupBy=service' OR '1'='1").getStatusCode().value()).isLessThan(500);
    }

    @Test
    void zeroLinesInvoiceAndOddAmountsStillReconcile() {
        SeededTenant t = seedTenant();
        SeededStaff s = owner(t);
        String tok = loginAndGetAccessToken(s);
        String p = patient(tok);
        LocalDate d = LocalDate.now(ZoneOffset.UTC).minusDays(4);
        invoice(s, p, "Z-1", "Consult", "0.10", "0.10", "paid", at(d, 9, 0), null);
        invoice(s, p, "Z-2", "Consult", "0.20", "0.20", "paid", at(d, 9, 1), "0.07");
        invoice(s, p, "Z-3", "Consult", "1234567.89", "1234567.89", "partial", at(d, 9, 2), null);
        // an invoice with no line items at all
        su().update("INSERT INTO invoices (id, tenant_id, invoice_number, patient_id, doctor_id, subtotal, tax, total, status, created_by, created_at) VALUES (?,?,?,?::uuid,?,5,0,5,'paid',?,?)",
                UUID.randomUUID(), s.tenantId(), "Z-4", p, s.id(), s.id(), at(d, 9, 3));
        long expect = 10 + 20 + 123456789 + 500;
        for (String g : new String[]{"service", "doctor", "payer"}) {
            Map<String, Object> r = get(tok, "groupBy=" + g + "&from=" + d + "&to=" + d).getBody();
            long sum = ((List<Map<String, Object>>) r.get("rows")).stream().mapToLong(x -> ((Number) x.get("amountMinor")).longValue()).sum();
            assertThat(((Number) r.get("totalMinor")).longValue()).as("total " + g).isEqualTo(expect);
            assertThat(sum).as("rows sum " + g).isEqualTo(expect);
        }
    }
}
