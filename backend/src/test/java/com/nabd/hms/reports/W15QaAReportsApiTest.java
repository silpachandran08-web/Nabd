package com.nabd.hms.reports;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.files.ObjectStorage;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W15 QA-A, ADM-047: cases A47-01..10 (see auto-w15-qa-a-testcases.md). Independent of Adm047ReportsLibraryApiTest. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W15QaAReportsApiTest extends ApiTestBase {

    @Autowired ObjectStorage storage;

    record Clinic(SeededTenant tenant, SeededStaff owner, String token) {
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String today() {
        return LocalDate.now(ZoneOffset.UTC).toString();
    }

    private Clinic clinic(String patientName) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "w15a-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(owner);
        if (patientName != null) {
            String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", patientName, "phone", "+9199" + (10000000 + (int) (Math.random() * 89999999)),
                    "dob", "1971-01-01", "gender", "male")), Map.class).getBody().get("id");
            String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", owner.id().toString())), Map.class).getBody().get("id");
            for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
                exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", s)), Map.class);
            }
            String invoice = (String) exchange("/v1/billing/checkout/" + entry, HttpMethod.POST, authedJsonBody(token, Map.of("lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"),
                    "chargeCode", "X", "chargeName", "X", "category", "Service", "quantity", 1, "unitPrice", 500, "taxRatePercent", 0)))), Map.class).getBody().get("id");
            exchange("/v1/billing/invoices/" + invoice + "/payments", HttpMethod.POST, authedJsonBody(token, Map.of("method", "cash", "amount", 500)), Map.class);
        }
        return new Clinic(t, owner, token);
    }

    private String staffWith(Clinic c, String name, ModuleGrant... g) {
        UUID role = seedRole(c.tenant().id(), name + UUID.randomUUID(), false, g);
        return loginAndGetAccessToken(seedStaff(c.tenant(), role, name.toLowerCase() + UUID.randomUUID() + "@a.com", "+9197" + (10000000 + (int) (Math.random() * 89999999)), false));
    }

    private ResponseEntity<Map> export(String token, String report, Object body) {
        return exchange("/v1/reports/" + report + "/exports", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> csv(String token) {
        return export(token, "takings", Map.of("format", "csv", "from", today(), "to", today()));
    }

    private ResponseEntity<byte[]> file(String token, String id) {
        return exchange("/v1/reports/exports/" + id + "/file", HttpMethod.GET, authed(token), byte[].class);
    }

    private int audits(UUID tenant, String action) {
        return su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, tenant, action);
    }

    @Test
    void A47_01_happyPathLinkAndDownloadHeaders() {
        Clinic c = clinic("Nadia Happy");
        ResponseEntity<Map> r = csv(c.token());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody()).containsEntry("status", "ready").containsKeys("exportId", "downloadPath", "expiresAt").doesNotContainKey("contentBase64");
        ResponseEntity<byte[]> d = file(c.token(), (String) r.getBody().get("exportId"));
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(d.getHeaders().getCacheControl()).contains("no-store");
        assertThat(d.getHeaders().getFirst("Content-Disposition")).startsWith("attachment");
        assertThat(new String(d.getBody(), StandardCharsets.UTF_8)).isNotBlank();
    }

    @Test
    void A47_02_exportControlsAreAbsentWithoutReportsExport() {
        Clinic c = clinic("Perm Pat");
        String viewOnly = staffWith(c, "ViewOnly", new ModuleGrant("reports", true, false, false, false, false, false, false));
        assertThat(exchange("/v1/reports/takings", HttpMethod.GET, authed(viewOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv(viewOnly).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String id = (String) csv(c.token()).getBody().get("exportId");
        assertThat(file(viewOnly, id).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/reports/takings/exports", HttpMethod.POST, jsonBody(Map.of("format", "csv")), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/reports/exports/" + id + "/file", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(su().queryForObject("SELECT count(*) FROM report_exports WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    @Test
    void A47_03_anotherTenantCannotOpenTheLinkAndSeesTheSame404AsAnUnknownId() {
        Clinic a = clinic("Iso A"), b = clinic(null);
        String id = (String) csv(a.token()).getBody().get("exportId");
        assertThat(file(b.token(), id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(file(b.token(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su().queryForObject("SELECT downloads FROM report_exports WHERE id = ?::uuid", Integer.class, id)).isZero();
        assertThat(audits(a.tenant().id(), "report.export_downloaded")).isZero();
    }

    @Test
    void A47_04_malformedExportIdIsA4xxNever500() {
        Clinic c = clinic(null);
        ResponseEntity<Map> r = exchange("/v1/reports/exports/not-a-uuid/file", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(r.getStatusCode().is4xxClientError()).as("%s", r.getBody()).isTrue();
    }

    @Test
    void A47_05_aColleagueWithTheSamePermissionCannotUseSomeoneElsesLink() {
        Clinic c = clinic("Colleague Pat");
        String colleague = staffWith(c, "Colleague", new ModuleGrant("reports", true, false, false, false, false, false, true));
        String id = (String) csv(c.token()).getBody().get("exportId");
        for (int i = 0; i < 4; i++) assertThat(file(colleague, id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(file(c.token(), id).getStatusCode()).as("requester still has all 3 downloads").isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT downloads FROM report_exports WHERE id = ?::uuid", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void A47_06_invalidRequestsAreRefusedAs4xx() {
        Clinic c = clinic("Bound Pat");
        assertThat(export(c.token(), "takings", Map.of("from", today())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(export(c.token(), "takings", Map.of("format", "docx")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(export(c.token(), "takings", Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(export(c.token(), "no-such-report", Map.of("format", "csv")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> inverted = export(c.token(), "takings", Map.of("format", "csv", "from", today(), "to", LocalDate.now(ZoneOffset.UTC).minusDays(5).toString()));
        assertThat(inverted.getStatusCode().is4xxClientError()).as("from after to: %s", inverted.getBody()).isTrue();
        assertThat(su().queryForObject("SELECT count(*) FROM report_exports WHERE tenant_id = ?", Integer.class, c.tenant().id())).isZero();
        assertThat(audits(c.tenant().id(), "report.export")).isZero();
    }

    @Test
    void A47_07_xlsxAndPdfCarryTheirMagicBytes() {
        Clinic c = clinic("Fmt Pat");
        for (String[] f : new String[][]{{"xlsx", "PK"}, {"pdf", "%PDF"}}) {
            ResponseEntity<Map> r = export(c.token(), "takings", Map.of("format", f[0], "from", today(), "to", today()));
            assertThat(r.getStatusCode()).as(f[0]).isEqualTo(HttpStatus.ACCEPTED);
            ResponseEntity<byte[]> d = file(c.token(), (String) r.getBody().get("exportId"));
            assertThat(d.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(new String(d.getBody(), 0, f[1].length(), StandardCharsets.ISO_8859_1)).isEqualTo(f[1]);
        }
    }

    @Test
    void A47_08_everyExportIsItsOwnLinkAndTheFourthDownloadIsGoneAndNotAudited() {
        Clinic c = clinic("Replay Pat");
        String id1 = (String) csv(c.token()).getBody().get("exportId"), id2 = (String) csv(c.token()).getBody().get("exportId");
        assertThat(id1).isNotEqualTo(id2);
        for (int i = 0; i < 3; i++) assertThat(file(c.token(), id1).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(file(c.token(), id1).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(file(c.token(), id1).getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(audits(c.tenant().id(), "report.export_downloaded")).isEqualTo(3);
        assertThat(file(c.token(), id2).getStatusCode()).as("second link untouched").isEqualTo(HttpStatus.OK);
        assertThat(audits(c.tenant().id(), "report.export")).isEqualTo(2);
    }

    @Test
    void A47_09_auditRowsCarryNoPatientDataOrFileContent() {
        Clinic c = clinic("Zainab Phi Check");
        String id = (String) csv(c.token()).getBody().get("exportId");
        file(c.token(), id);
        String after = su().queryForObject("SELECT string_agg(coalesce(after::text,'') || coalesce(before::text,''), ' ') FROM audit_log WHERE tenant_id = ? AND action LIKE 'report.export%'", String.class, c.tenant().id());
        assertThat(after).contains("takings").doesNotContain("Zainab").doesNotContain("Phi Check").doesNotContain("1971");
        String ev = su().queryForObject("SELECT coalesce(string_agg(envelope::text, ' '), '') FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' LIKE 'reporting.export%'", String.class, c.tenant().id());
        assertThat(ev).doesNotContain("Zainab");
    }

    @Test
    void A47_10_theStoredFileIsEncryptedAtRest() {
        Clinic c = clinic("Zainab Rest");
        String id = (String) csv(c.token()).getBody().get("exportId");
        String key = su().queryForObject("SELECT object_key FROM report_exports WHERE id = ?::uuid", String.class, id);
        byte[] raw = storage.get(ObjectStorage.Bucket.CLEAN, key).orElseThrow();
        String s = new String(raw, StandardCharsets.ISO_8859_1);
        assertThat(s).doesNotContain("Zainab").doesNotContain("Takings").doesNotContain("takings");
        assertThat(key).startsWith("tenant/" + c.tenant().id() + "/");
    }
}
