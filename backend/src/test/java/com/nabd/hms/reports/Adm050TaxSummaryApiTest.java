package com.nabd.hms.reports;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADM-050: the month's return figures equal finalised invoices minus credit notes to the minor unit; void invoices, other months and
 * other facilities do not count. The rates here are test data, not tax rules. Test tenants are UTC.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm050TaxSummaryApiTest extends ApiTestBase {

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private UUID invoice(SeededStaff s, String patient, String number, String status, String at) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO invoices (id, tenant_id, invoice_number, patient_id, doctor_id, subtotal, tax, total, status, created_by, created_at) "
                        + "VALUES (?,?,?,?::uuid,?,100,0,100,?,?,?)",
                id, s.tenantId(), number, patient, s.id(), status, s.id(), Timestamp.from(Instant.parse(at)));
        return id;
    }

    private UUID line(SeededStaff s, UUID invoice, String sac, String category, long taxable, long tax) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO invoice_line_items (id, tenant_id, invoice_id, charge_code, charge_name, category, quantity, unit_price, line_total, sac_hsn, tax_category, taxable_minor) "
                + "VALUES (?,?,?,?,?,?,1,1,1,?,?,?)", id, s.tenantId(), invoice, sac, sac, "consultation", sac, category, taxable);
        if (tax > 0) {
            for (String type : List.of("CGST", "SGST")) {
                su().update("INSERT INTO invoice_line_taxes (tenant_id, line_id, tax_type, rate, taxable_minor, amount_minor) VALUES (?,?,?,9,?,?)", s.tenantId(), id, type, taxable, tax / 2);
            }
        }
        return id;
    }

    @Test
    void figuresAreNetOfCreditNotesAndScopedToTheMonthAndFacility() {
        SeededTenant t = seedTenant();
        SeededStaff s = seedStaff(t, seedFullAccessRole(t.id()), "a50-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(s);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Asha Rao", "phone", "+9197" + (10000000 + (int) (Math.random() * 89999999)), "dob", "1980-02-02", "gender", "female", "confirmedNotDuplicate", true)), Map.class).getBody().get("id");

        UUID a = invoice(s, patient, "T50-1", "paid", "2025-09-05T10:00:00Z");
        line(s, a, "9993", "exempt", 100000, 0);
        line(s, a, "9983", "taxable", 50000, 9000);
        UUID b = invoice(s, patient, "T50-2", "unpaid", "2025-09-20T10:00:00Z");
        UUID l3 = line(s, b, "9983", "taxable", 20000, 3600);
        UUID v = invoice(s, patient, "T50-3", "void", "2025-09-21T10:00:00Z");
        line(s, v, "9983", "taxable", 999999, 0);
        UUID other = invoice(s, patient, "T50-4", "paid", "2025-10-02T10:00:00Z");
        line(s, other, "9983", "taxable", 777777, 0);

        UUID cn = UUID.randomUUID();
        su().update("INSERT INTO credit_notes (id, tenant_id, invoice_id, number, currency, taxable_minor, tax_minor, total_minor, issued_at, issued_by) VALUES (?,?,?,?,tenant_currency(?),20000,3600,23600,?,?)",
                cn, s.tenantId(), b, "CN50-1", s.tenantId(), Timestamp.from(Instant.parse("2025-09-25T10:00:00Z")), s.id());
        su().update("INSERT INTO credit_note_lines (tenant_id, credit_note_id, invoice_line_id, quantity, taxable_minor, tax_minor, taxes) VALUES (?,?,?,1,20000,3600,"
                + "'[{\"type\":\"CGST\",\"ratePercent\":9,\"amountMinor\":1800},{\"type\":\"SGST\",\"ratePercent\":9,\"amountMinor\":1800}]'::jsonb)", s.tenantId(), cn, l3);

        ResponseEntity<Map> r = exchange("/v1/reports/tax-summary?month=2025-09", HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = r.getBody();
        assertThat(((Number) body.get("invoiceCount")).intValue()).isEqualTo(2);
        assertThat(((Number) body.get("taxableMinor")).longValue()).isEqualTo(50000L); // 50000 + 20000 - 20000
        assertThat(((Number) body.get("exemptMinor")).longValue()).isEqualTo(100000L);
        assertThat(((Number) body.get("zeroRatedMinor")).longValue()).isZero();
        assertThat(((Number) body.get("outputTaxMinor")).longValue()).isEqualTo(9000L); // 9000 + 3600 - 3600
        List<Map<String, Object>> rates = (List) body.get("byRate");
        assertThat(rates).hasSize(2);
        assertThat(rates).allSatisfy(x -> assertThat(((Number) x.get("taxMinor")).longValue()).isEqualTo(4500L));
        Map<String, Object> notes = (Map) body.get("creditNotes");
        assertThat(((Number) notes.get("count")).intValue()).isEqualTo(1);
        assertThat(((Number) notes.get("totalMinor")).longValue()).isEqualTo(23600L);
        List<Map<String, Object>> ranges = (List) body.get("seriesRanges");
        Map<String, Object> inv = ranges.stream().filter(x -> "invoice".equals(x.get("kind"))).findFirst().orElseThrow();
        assertThat(inv.get("firstNumber")).isEqualTo("T50-1");
        assertThat(inv.get("lastNumber")).isEqualTo("T50-2");
        assertThat(body.toString()).doesNotContain("Asha");

        // another facility sees nothing of it
        SeededTenant t2 = seedTenant();
        SeededStaff s2 = seedStaff(t2, seedFullAccessRole(t2.id()), "a50b-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        Map<String, Object> empty = exchange("/v1/reports/tax-summary?month=2025-09", HttpMethod.GET, authed(loginAndGetAccessToken(s2)), Map.class).getBody();
        assertThat(((Number) empty.get("invoiceCount")).intValue()).isZero();
        assertThat((List) empty.get("byRate")).isEmpty();

        assertThat(exchange("/v1/reports/tax-summary?month=2025-13", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/reports/tax-summary?month=2025-09&taxRegistrationId=" + UUID.randomUUID(), HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
