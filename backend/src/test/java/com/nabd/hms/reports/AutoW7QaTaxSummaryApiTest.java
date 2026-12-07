package com.nabd.hms.reports;

import com.nabd.hms.common.ModuleGrant;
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

/** W7 QA-A: ADM-050 tax-summary. Cases TS-01..TS-14 in reports/auto-w7-qa-a.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW7QaTaxSummaryApiTest extends ApiTestBase {

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private record Ctx(SeededTenant tenant, SeededStaff staff, String token, String patient) {
    }

    private Ctx ctx(String tz) {
        SeededTenant t = seedTenant();
        if (tz != null) su().update("UPDATE tenants SET timezone = ? WHERE id = ?", tz, t.id());
        SeededStaff s = seedStaff(t, seedFullAccessRole(t.id()), "w7a-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(s);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Zed Quill", "phone", "+9197" + (10000000 + (int) (Math.random() * 89999999)), "dob", "1980-02-02", "gender", "female", "confirmedNotDuplicate", true)), Map.class).getBody().get("id");
        return new Ctx(t, s, token, patient);
    }

    private UUID invoice(Ctx c, String number, String status, String at) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO invoices (id, tenant_id, invoice_number, patient_id, doctor_id, subtotal, tax, total, status, created_by, created_at) "
                        + "VALUES (?,?,?,?::uuid,?,100,0,100,?,?,?)",
                id, c.tenant.id(), number, c.patient, c.staff.id(), status, c.staff.id(), Timestamp.from(Instant.parse(at)));
        return id;
    }

    private UUID line(Ctx c, UUID invoice, String sac, String category, long taxable, long cgst, long sgst) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO invoice_line_items (id, tenant_id, invoice_id, charge_code, charge_name, category, quantity, unit_price, line_total, sac_hsn, tax_category, taxable_minor) "
                + "VALUES (?,?,?,?,?,?,1,1,1,?,?,?)", id, c.tenant.id(), invoice, sac, sac, "consultation", sac, category, taxable);
        if (cgst > 0) su().update("INSERT INTO invoice_line_taxes (tenant_id, line_id, tax_type, rate, taxable_minor, amount_minor) VALUES (?,?,'CGST',9,?,?)", c.tenant.id(), id, taxable, cgst);
        if (sgst > 0) su().update("INSERT INTO invoice_line_taxes (tenant_id, line_id, tax_type, rate, taxable_minor, amount_minor) VALUES (?,?,'SGST',9,?,?)", c.tenant.id(), id, taxable, sgst);
        return id;
    }

    private void creditNote(Ctx c, UUID invoice, UUID line, String number, String at, long taxable, long cgst, long sgst) {
        UUID cn = UUID.randomUUID();
        su().update("INSERT INTO credit_notes (id, tenant_id, invoice_id, number, currency, taxable_minor, tax_minor, total_minor, issued_at, issued_by) VALUES (?,?,?,?,tenant_currency(?),?,?,?,?,?)",
                cn, c.tenant.id(), invoice, number, c.tenant.id(), taxable, cgst + sgst, taxable + cgst + sgst, Timestamp.from(Instant.parse(at)), c.staff.id());
        su().update("INSERT INTO credit_note_lines (tenant_id, credit_note_id, invoice_line_id, quantity, taxable_minor, tax_minor, taxes) VALUES (?,?,?,1,?,?,?::jsonb)",
                c.tenant.id(), cn, line, taxable, cgst + sgst,
                "[{\"type\":\"CGST\",\"ratePercent\":9,\"amountMinor\":" + cgst + "},{\"type\":\"SGST\",\"ratePercent\":9,\"amountMinor\":" + sgst + "}]");
    }

    private ResponseEntity<Map> get(String token, String qs) {
        return exchange("/v1/reports/tax-summary" + qs, HttpMethod.GET, authed(token), Map.class);
    }

    private static long n(Map<String, Object> m, String k) {
        return ((Number) m.get(k)).longValue();
    }

    // TS-01 / TS-02: 401 without a token, 403 without reports:view (read-only queue role)
    @Test
    void anonymousIs401AndRoleWithoutReportsViewIs403() {
        Ctx c = ctx(null);
        assertThat(exchange("/v1/reports/tax-summary?month=2025-09", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        UUID role = seedRole(c.tenant.id(), "Desk", false, new ModuleGrant("queue", true, true, false, false, false, false, false),
                new ModuleGrant("billing", true, true, false, false, false, false, false));
        SeededStaff desk = seedStaff(c.tenant, role, "w7desk-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String t = loginAndGetAccessToken(desk);
        assertThat(get(t, "?month=2025-09").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(c.token, "?month=2025-09").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // TS-03: invalid inputs are 400, never 500
    @Test
    void invalidMonthOrRegistrationIdIsA4xxNever500() {
        Ctx c = ctx(null);
        for (String bad : List.of("2025-9", "2025-00", "2025-13", "abc", "2025-09-01", "2025/09", "%202025-09", "2025-09%20", "99999999999-01")) {
            ResponseEntity<Map> r = get(c.token, "?month=" + bad);
            assertThat(r.getStatusCode()).as("month=" + bad + " -> " + r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        ResponseEntity<Map> empty = get(c.token, "?month=");
        assertThat(empty.getStatusCode().is4xxClientError()).as("month= (empty) -> " + empty.getBody()).isTrue();
        ResponseEntity<Map> badId = get(c.token, "?month=2025-09&taxRegistrationId=not-a-uuid");
        assertThat(badId.getStatusCode().is4xxClientError()).as("bad id -> " + badId.getBody()).isTrue();
        // repeated month param: still not a 500
        assertThat(get(c.token, "?month=2025-09&month=2025-10").getStatusCode().is5xxServerError()).isFalse();
    }

    // TS-04: no month at all must not 500 (the library route shares the path prefix)
    @Test
    void missingMonthIsNot500() {
        Ctx c = ctx(null);
        ResponseEntity<String> r = exchange("/v1/reports/tax-summary", HttpMethod.GET, authed(c.token), String.class);
        assertThat(r.getStatusCode().is5xxServerError()).as("status " + r.getStatusCode() + " " + r.getBody()).isFalse();
    }

    // TS-05: an empty month is 200 with zeros and empty lists
    @Test
    void emptyMonthIsZeroFigures() {
        Ctx c = ctx(null);
        ResponseEntity<Map> r = get(c.token, "?month=2031-02");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> b = r.getBody();
        assertThat(b.get("month")).isEqualTo("2031-02");
        assertThat(n(b, "invoiceCount")).isZero();
        assertThat(n(b, "taxableMinor") + n(b, "exemptMinor") + n(b, "zeroRatedMinor") + n(b, "outputTaxMinor")).isZero();
        assertThat((List) b.get("byRate")).isEmpty();
        assertThat((List) b.get("seriesRanges")).isEmpty();
        assertThat(n((Map) b.get("creditNotes"), "count")).isZero();
    }

    // TS-06: credit note issued in a LATER month nets that month, not the invoice's month
    @Test
    void creditNoteNetsItsIssueMonthNotTheInvoiceMonth() {
        Ctx c = ctx("UTC");
        UUID inv = invoice(c, "W7-1", "paid", "2025-09-10T10:00:00Z");
        UUID l = line(c, inv, "9983", "taxable", 10000, 900, 900);
        creditNote(c, inv, l, "W7CN-1", "2025-10-03T10:00:00Z", 4000, 360, 360);
        Map<String, Object> sep = get(c.token, "?month=2025-09").getBody();
        assertThat(n(sep, "taxableMinor")).isEqualTo(10000L);
        assertThat(n(sep, "outputTaxMinor")).isEqualTo(1800L);
        Map<String, Object> oct = get(c.token, "?month=2025-10").getBody();
        assertThat(n(oct, "invoiceCount")).isZero();
        assertThat(n(oct, "taxableMinor")).isEqualTo(-4000L);
        assertThat(n(oct, "outputTaxMinor")).isEqualTo(-720L);
        assertThat(n((Map) oct.get("creditNotes"), "count")).isEqualTo(1L);
    }

    // TS-07: exempt and zero-rated categories net credit notes; void and cancelled never count
    @Test
    void exemptAndZeroRatedNetAndVoidCancelledExcluded() {
        Ctx c = ctx("UTC");
        UUID i1 = invoice(c, "W7-2", "paid", "2025-09-02T10:00:00Z");
        UUID le = line(c, i1, "9993", "exempt", 30000, 0, 0);
        UUID lz = line(c, i1, "9994", "zero_rated", 5000, 0, 0);
        line(c, i1, "9995", "out_of_scope", 7777, 0, 0);
        creditNote(c, i1, le, "W7CN-2", "2025-09-12T10:00:00Z", 10000, 0, 0);
        creditNote(c, i1, lz, "W7CN-3", "2025-09-13T10:00:00Z", 5000, 0, 0);
        line(c, invoice(c, "W7-3", "cancelled", "2025-09-03T10:00:00Z"), "9983", "taxable", 111111, 1, 1);
        line(c, invoice(c, "W7-4", "void", "2025-09-04T10:00:00Z"), "9983", "taxable", 222222, 1, 1);
        Map<String, Object> b = get(c.token, "?month=2025-09").getBody();
        assertThat(n(b, "invoiceCount")).isEqualTo(1L);
        assertThat(n(b, "exemptMinor")).isEqualTo(20000L);
        assertThat(n(b, "zeroRatedMinor")).isZero();
        assertThat(n(b, "taxableMinor")).isZero();
        assertThat(n(b, "outputTaxMinor")).isZero();
    }

    // TS-08: month boundary uses the clinic zone (IST), not UTC
    @Test
    void monthBoundaryFollowsClinicTimezone() {
        Ctx c = ctx("Asia/Kolkata");
        // 2025-09-30T18:30Z = 2025-10-01 00:00 IST -> October; 18:29:59Z -> still September
        line(c, invoice(c, "W7-5", "paid", "2025-09-30T18:30:00Z"), "9983", "taxable", 1000, 0, 0);
        line(c, invoice(c, "W7-6", "paid", "2025-09-30T18:29:59Z"), "9983", "taxable", 2000, 0, 0);
        assertThat(n(get(c.token, "?month=2025-09").getBody(), "taxableMinor")).isEqualTo(2000L);
        assertThat(n(get(c.token, "?month=2025-10").getBody(), "taxableMinor")).isEqualTo(1000L);
    }

    // TS-09: exact minor-unit arithmetic with values past 2^31 and odd cents
    @Test
    void exactMinorUnitsBeyondIntRange() {
        Ctx c = ctx("UTC");
        UUID inv = invoice(c, "W7-7", "paid", "2025-09-15T10:00:00Z");
        UUID l1 = line(c, inv, "9983", "taxable", 5_000_000_001L, 450_000_001L, 450_000_001L);
        line(c, inv, "9983", "taxable", 3L, 1L, 0L);
        creditNote(c, inv, l1, "W7CN-4", "2025-09-20T10:00:00Z", 1L, 0L, 1L);
        Map<String, Object> b = get(c.token, "?month=2025-09").getBody();
        assertThat(n(b, "taxableMinor")).isEqualTo(5_000_000_001L + 3L - 1L);
        assertThat(n(b, "outputTaxMinor")).isEqualTo(450_000_001L * 2 + 1L - 1L);
    }

    // TS-10: cross-tenant isolation, including another tenant's registration id and the same GSTIN shared by two branches
    @Test
    void otherTenantsFiguresAndRegistrationAreInvisible() {
        Ctx a = ctx("UTC");
        Ctx b = ctx("UTC");
        line(a, invoice(a, "W7-8", "paid", "2025-09-15T10:00:00Z"), "9983", "taxable", 4242, 0, 0);
        assertThat(n(get(b.token, "?month=2025-09").getBody(), "taxableMinor")).isZero();
        UUID owner = UUID.randomUUID(), legal = UUID.randomUUID(), reg = UUID.randomUUID();
        su().update("INSERT INTO owners (id, name, email, status) VALUES (?, 'O', ?, 'active')", owner, "w7-" + owner + "@a.com");
        su().update("INSERT INTO legal_entities (id, owner_id, name, entity_type) VALUES (?, ?, 'LE', 'company')", legal, owner);
        su().update("INSERT INTO tax_registrations (id, legal_entity_id, jurisdiction_code, gstin_or_vat_no, registered) VALUES (?, ?, 'IN', 'W7GSTIN', true)", reg, legal);
        su().update("UPDATE tenants SET tax_registration_id = ? WHERE id = ?", reg, a.tenant.id());
        // B does not own reg: 404 (not 200, not leaking existence differently from a random id)
        assertThat(get(b.token, "?month=2025-09&taxRegistrationId=" + reg).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> own = get(a.token, "?month=2025-09&taxRegistrationId=" + reg);
        assertThat(own.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(own.getBody().get("taxRegistrationId")).isEqualTo(reg.toString());
        assertThat(n(own.getBody(), "taxableMinor")).isEqualTo(4242L);
        // branch B joins the same registration: A's report still shows only A's facility (cross-branch roll-up is an open decision)
        su().update("UPDATE tenants SET tax_registration_id = ? WHERE id = ?", reg, b.tenant.id());
        assertThat(n(get(a.token, "?month=2025-09&taxRegistrationId=" + reg).getBody(), "taxableMinor")).isEqualTo(4242L);
    }

    // TS-11: byRate groups by sac/type/rate; no PHI in the body; currency present
    @Test
    void byRateGroupsAndBodyHasNoPatientData() {
        Ctx c = ctx("UTC");
        UUID inv = invoice(c, "W7-9", "paid", "2025-09-15T10:00:00Z");
        line(c, inv, "9983", "taxable", 1000, 90, 90);
        line(c, inv, "9983", "taxable", 2000, 180, 180);
        line(c, inv, "9984", "taxable", 500, 45, 45);
        ResponseEntity<Map> r = get(c.token, "?month=2025-09");
        List<Map<String, Object>> rows = (List) r.getBody().get("byRate");
        assertThat(rows).hasSize(4); // 2 SAC x CGST/SGST
        Map<String, Object> cg = rows.stream().filter(x -> "9983".equals(x.get("sacHsn")) && "CGST".equals(x.get("taxType"))).findFirst().orElseThrow();
        assertThat(n(cg, "taxMinor")).isEqualTo(270L);
        assertThat(n(cg, "taxableMinor")).isEqualTo(3000L);
        assertThat(r.getBody().get("currency")).isNotNull();
        assertThat(r.getBody().toString()).doesNotContain("Zed").doesNotContain("Quill");
    }
}
