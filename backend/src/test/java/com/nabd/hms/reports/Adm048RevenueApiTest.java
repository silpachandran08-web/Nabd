package com.nabd.hms.reports;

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

/** ADM-048: revenue by service, doctor and payer type reconciles to the invoice ledger to the minor unit. Test tenants are UTC. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm048RevenueApiTest extends ApiTestBase {

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private void invoice(SeededStaff s, String patient, String number, String svc, String lineTotal, String tax, String total, String status, boolean insured, LocalDate day) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO invoices (id, tenant_id, invoice_number, patient_id, doctor_id, subtotal, tax, total, status, created_by, created_at, payer_id, payer_share) "
                        + "VALUES (?,?,?,?::uuid,?,?::numeric,?::numeric,?::numeric,?,?,?,?,?::numeric)",
                id, s.tenantId(), number, patient, s.id(), lineTotal, tax, total, status, s.id(),
                Timestamp.from(day.atTime(12, 0).toInstant(ZoneOffset.UTC)), insured ? UUID.randomUUID() : null, insured ? "50" : "0");
        su().update("INSERT INTO invoice_line_items (tenant_id, invoice_id, charge_code, charge_name, category, quantity, unit_price, line_total) VALUES (?,?,?,?,?,1,?::numeric,?::numeric)",
                s.tenantId(), id, svc, svc, "consultation", lineTotal, lineTotal);
    }

    private Map<String, Object> get(String token, String q) {
        ResponseEntity<Map> r = exchange("/v1/reports/revenue?" + q, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private static long sum(List<Map<String, Object>> rows) {
        return rows.stream().mapToLong(r -> ((Number) r.get("amountMinor")).longValue()).sum();
    }

    @Test
    void groupsReconcileToTheLedgerAndVoidIsExcluded() {
        SeededTenant t = seedTenant();
        SeededStaff s = seedStaff(t, seedFullAccessRole(t.id()), "a48-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(s);
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Asha Rao", "phone", "+9197" + (10000000 + (int) (Math.random() * 89999999)), "dob", "1980-02-02", "gender", "female", "confirmedNotDuplicate", true)), Map.class);
        String patient = (String) p.getBody().get("id");
        LocalDate d = LocalDate.now(ZoneOffset.UTC).minusDays(3);
        invoice(s, patient, "R48-1", "Consult", "500.00", "90.00", "590.00", "paid", false, d);
        invoice(s, patient, "R48-2", "Scaling", "333.33", "0", "333.33", "unpaid", true, d);
        invoice(s, patient, "R48-3", "Consult", "999.00", "0", "999.00", "void", false, d);
        String q = "from=" + d + "&to=" + d;

        Map<String, Object> svc = get(token, q + "&groupBy=service");
        assertThat(((Number) svc.get("totalMinor")).longValue()).isEqualTo(92333L);
        assertThat(sum((List) svc.get("rows"))).isEqualTo(92333L); // lines 83333 + adjustments 9000
        Map<String, Object> doc = get(token, q + "&groupBy=doctor");
        assertThat(sum((List) doc.get("rows"))).isEqualTo(92333L);
        assertThat((List) doc.get("rows")).hasSize(1);
        Map<String, Object> payer = get(token, q + "&groupBy=payer");
        assertThat(sum((List) payer.get("rows"))).isEqualTo(92333L);
        assertThat(((List<Map<String, Object>>) payer.get("rows")).stream().map(r -> r.get("key"))).containsExactlyInAnyOrder("self_pay", "insurer");
        assertThat(payer.get("insurerMixAvailable")).isEqualTo(true);
        assertThat((List) payer.get("rejections")).isEmpty();
        assertThat(exchange("/v1/reports/revenue?groupBy=bogus", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void withoutInsuredInvoicesTheInsurerMixIsOff() {
        SeededTenant t = seedTenant();
        SeededStaff s = seedStaff(t, seedFullAccessRole(t.id()), "a48b-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        Map<String, Object> r = get(loginAndGetAccessToken(s), "groupBy=payer");
        assertThat(r.get("insurerMixAvailable")).isEqualTo(false);
        assertThat((List) r.get("rows")).isEmpty();
    }
}
