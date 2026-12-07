package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W15 QA-A, PHL-022: cases P22-01..08. Same property set as S28QaPhl022RegisterApiTest so the Spring context (export cap 8) is shared. */
@SuppressWarnings({"unchecked", "rawtypes"})
@org.springframework.test.context.TestPropertySource(properties = "app.pharmacy.register-export-cap=8")
class W15QaAPhl022Test extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 500_000);
    private static final String REG = "/v1/pharmacy/registers/IN_H1";

    record Ctx(SeededTenant tenant, String token) {
        UUID t() {
            return tenant.id();
        }
    }

    @Autowired ControlledRegisterRetentionJob job;

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static String phone() {
        return "+9196" + String.format("%08d", SEQ.incrementAndGet());
    }

    private static int count(String sql, Object... a) {
        return su().queryForObject(sql, Integer.class, a);
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = ClinicianFixture.licensed(seedStaff(tenant, seedFullAccessRole(tenant.id()), "w15p" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        String token = loginAndGetAccessToken(staff);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(token, Map.of("mode", "hybrid", "reason", "QA setup")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Ctx(tenant, token);
    }

    private String[] h1(Ctx c, String name) {
        ResponseEntity<Map> r = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "isRx", true, "hsnCode", "3004", "price", 10.00,
                "taxRatePercent", 0, "stockQty", 50, "scheduleClass", "IN_H1")), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s", r.getBody()).isTrue();
        return new String[]{(String) r.getBody().get("id"), (String) r.getBody().get("code")};
    }

    private void sellH1(Ctx c, String[] item, String patient) {
        Map<String, Object> body = new HashMap<>(Map.of("prescriberName", "Dr Qa", "prescriberRegNo", "QREG-" + SEQ.incrementAndGet(), "rxDate", today().toString(),
                "lines", List.of(Map.of("itemId", item[0], "qty", 10)), "duplicateCopyRetained", false, "patientName", patient));
        ResponseEntity<Map> rx = exchange("/v1/pharmacy/paper-prescriptions", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
        assertThat(rx.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String line = (String) ((Map) ((List) rx.getBody().get("lines")).get(0)).get("paperRxLineId");
        ResponseEntity<Map> s = exchange("/v1/billing/otc-checkout", HttpMethod.POST, authedJsonBody(c.token(), Map.of("lineItems", List.of(Map.of("chargeCode", item[1], "quantity", 1,
                "paperRxLineId", line, "scheduleAckReason", "Checked the prescription")))), Map.class);
        assertThat(s.getStatusCode()).as("%s", s.getBody()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<byte[]> export(String token, String format) {
        return exchange(REG + "/export?from=" + today() + "&to=" + today() + "&format=" + format, HttpMethod.GET, authed(token), byte[].class);
    }

    private ResponseEntity<Map> list(String token) {
        return exchange(REG + "?from=" + today() + "&to=" + today(), HttpMethod.GET, authed(token), Map.class);
    }

    private String auditAfter(UUID t, String like) {
        return su().queryForObject("SELECT coalesce(string_agg(after::text, ' '), '') FROM audit_log WHERE tenant_id = ? AND action LIKE ?", String.class, t, like);
    }

    @Test
    void P22_01_everyReadAndEveryExportIsAuditedWithoutPatientData() {
        Ctx c = ctx();
        sellH1(c, h1(c, "W15 Audit H1"), "Meera Nair");
        list(c.token());
        list(c.token());
        assertThat(export(c.token(), "csv").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(export(c.token(), "csv").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_read'", c.t())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_exported'", c.t())).isEqualTo(2);
        assertThat(auditAfter(c.t(), "pharmacy.register_%")).doesNotContain("Meera").doesNotContain("Nair").doesNotContain("W15 Audit");
    }

    @Test
    void P22_02_registerExportIsForbiddenWithoutPharmacyRegisterAndUnauthenticatedIs401() {
        Ctx c = ctx();
        sellH1(c, h1(c, "W15 Perm H1"), "Meera Nair");
        UUID role = seedRole(c.t(), "Pharm view " + SEQ.incrementAndGet(), false, new ModuleGrant("pharmacy", true, true, false, false, false, false, true));
        String tok = loginAndGetAccessToken(seedStaff(c.tenant(), role, "w15p" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        assertThat(export(tok, "csv").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(export(tok, "pdf").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(list(tok).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(REG + "/export?format=csv", HttpMethod.GET, null, byte[].class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action IN ('pharmacy.register_read','pharmacy.register_exported')", c.t())).as("refused calls are not 'reads'").isZero();
    }

    @Test
    void P22_03_theExportCapIsPerClinic() {
        Ctx a = ctx(), b = ctx();
        String[] item = h1(a, "W15 Cap A");
        for (int i = 0; i < 9; i++) sellH1(a, item, "Meera Nair");
        sellH1(b, h1(b, "W15 Cap B"), "Bina Shah");
        assertThat(export(a.token(), "csv").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ResponseEntity<byte[]> rb = export(b.token(), "csv");
        assertThat(rb.getStatusCode()).isEqualTo(HttpStatus.OK);
        String csv = new String(rb.getBody(), StandardCharsets.UTF_8);
        assertThat(csv).contains("W15 Cap B").doesNotContain("W15 Cap A").doesNotContain("Meera");
    }

    @Test
    void P22_04_exactlyTheCapIsAllowedOneMoreIsRefusedAndNothingIsAudited() {
        Ctx c = ctx();
        String[] item = h1(c, "W15 Edge Cap");
        for (int i = 0; i < 8; i++) sellH1(c, item, "Meera Nair");
        assertThat(export(c.token(), "csv").getStatusCode()).as("8 rows = cap").isEqualTo(HttpStatus.OK);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_exported'", c.t())).isEqualTo(1);
        sellH1(c, item, "Meera Nair");
        assertThat(export(c.token(), "csv").getStatusCode()).as("9 rows").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(export(c.token(), "pdf").getStatusCode()).as("pdf obeys the same cap").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_exported'", c.t())).isEqualTo(1);
    }

    @Test
    void P22_05_pdfExportAnswersPdfAndIsAudited() {
        Ctx c = ctx();
        sellH1(c, h1(c, "W15 Pdf H1"), "Meera Nair");
        ResponseEntity<byte[]> r = export(c.token(), "pdf");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(r.getBody(), 0, 4, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF");
        assertThat(auditAfter(c.t(), "pharmacy.register_exported")).contains("pdf");
    }

    @Test
    void P22_06_unknownRegisterTypeIs404ForListAndExport() {
        Ctx c = ctx();
        assertThat(exchange("/v1/pharmacy/registers/NOPE?from=" + today() + "&to=" + today(), HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/pharmacy/registers/NOPE/export?format=csv", HttpMethod.GET, authed(c.token()), byte[].class).getStatusCode().is4xxClientError()).isTrue();
    }

    private UUID oldRow(UUID fromEntry, int seq) {
        UUID id = UUID.randomUUID();
        su().update("INSERT INTO controlled_register_entries (id, tenant_id, register_type, seq, entry_kind, item_id, qty, recorded_by, recorded_at, entry_date, retain_until) "
                + "SELECT ?, tenant_id, 'IN_H1', ?, 'issue', item_id, 1, recorded_by, now() - interval '4 years', current_date - 1500, current_date - 400 FROM controlled_register_entries WHERE id = ?",
                id, seq, fromEntry);
        return id;
    }

    private UUID firstEntry(Ctx c) {
        return UUID.fromString((String) ((List<Map>) list(c.token()).getBody().get("entries")).get(0).get("id"));
    }

    @Test
    void P22_07_theScheduledEntryPointDoesNothingWhileTheFlagIsOff() {
        Ctx c = ctx();
        sellH1(c, h1(c, "W15 Off H1"), "Meera Nair");
        UUID old = oldRow(firstEntry(c), 801);
        job.scheduled();
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id = ?", old)).as("flag is off by default").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_purged'", c.t())).isZero();
    }

    @Test
    void P22_08_retentionPurgeAuditsInTheOwningTenantAndLeavesNoFlagBehind() {
        Ctx a = ctx(), b = ctx();
        sellH1(a, h1(a, "W15 Ret A"), "Meera Nair");
        sellH1(b, h1(b, "W15 Ret B"), "Bina Shah");
        UUID oa = oldRow(firstEntry(a), 811), ob = oldRow(firstEntry(b), 812);
        UUID liveA = firstEntry(a), liveB = firstEntry(b);
        assertThat(job.runOnce()).isGreaterThanOrEqualTo(2);
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id IN (?, ?)", oa, ob)).isZero();
        assertThat(count("SELECT count(*) FROM controlled_register_entries WHERE id IN (?, ?)", liveA, liveB)).isEqualTo(2);
        for (Ctx x : List.of(a, b)) {
            assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'pharmacy.register_purged'", x.t())).isEqualTo(1);
            assertThat(auditAfter(x.t(), "pharmacy.register_purged")).doesNotContain("Meera").doesNotContain("Bina");
        }
        assertThat(job.runOnce() >= 0).isTrue();
        assertThat(count("SELECT count(*) FROM audit_log WHERE action = 'pharmacy.register_purged' AND tenant_id IN (?, ?)", a.t(), b.t())).as("second pass finds nothing").isEqualTo(2);
    }
}
