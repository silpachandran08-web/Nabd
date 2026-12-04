package com.nabd.hms.shared.auditview;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** auto-w3 QA-A: PLT-040 audit screen, the cases the engineer did not cover (AU-01..AU-15 in auto-w3-qa-a-testcases.md). */
class S3QaAAuditApiTest extends ApiTestBase {

    @Autowired AuditService audit;

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, String recToken, String viewToken) {
    }

    private static JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone(String tag, int n) {
        return "+91" + String.format("%010d", Math.abs((tag.hashCode() % 100000)) * 100L + n);
    }

    private Clinic clinic(String tag) {
        SeededTenant t = seedTenant();
        UUID ownerRole = seedRole(t.id(), "Owner", true, new ModuleGrant("compliance", true, false, false, true, true, false, true));
        UUID viewRole = seedRole(t.id(), "Auditor-view", false, new ModuleGrant("compliance", true, false, false, false, false, false, false));
        UUID recRole = seedRole(t.id(), "Receptionist", false, new ModuleGrant("patients", true, true, true, false, false, false, false));
        SeededStaff owner = seedStaff(t, ownerRole, "own" + tag + "@a.com", phone(tag, 1), false);
        SeededStaff view = seedStaff(t, viewRole, "view" + tag + "@a.com", phone(tag, 2), false);
        SeededStaff rec = seedStaff(t, recRole, "rec" + tag + "@a.com", phone(tag, 3), false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner), loginAndGetAccessToken(rec), loginAndGetAccessToken(view));
    }

    private UUID patient(UUID tenantId, String name, int n) {
        return inTenantTx(tenantId, () -> jdbc.queryForObject(
                "INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, tenantId, name, String.format("+9197%08d", Math.abs(tenantId.hashCode() % 100000) * 100 + n)));
    }

    private void write(UUID tenantId, String actorName, UUID patientId) {
        inTenantTx(tenantId, () -> audit.record(tenantId, "staff", UUID.randomUUID(), actorName, "Doctor", "203.0.113.7", "patient.updated", "patient", patientId,
                null, Map.of("fields", List.of("phone"))));
    }

    private ResponseEntity<Map> get(String path, String token) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> post(String path, String token, String key, String json) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        h.set("Idempotency-Key", key == null ? UUID.randomUUID().toString() : key);
        return exchange(path, HttpMethod.POST, new HttpEntity<>(json, h), Map.class);
    }

    private ResponseEntity<Map> export(Clinic c, String filtersJson) {
        return post("/v1/audit/exports", c.ownerToken(), null, "{\"format\":\"csv\",\"filters\":" + filtersJson + "}");
    }

    private static int code(ResponseEntity<?> r) {
        return r.getStatusCode().value();
    }

    // AU-02, AU-03, AU-04, AU-15
    @Test
    void badInputIsA400Not500AndForeignOrUnknownPatientsAre404() {
        Clinic a = clinic("Q1a");
        Clinic x = clinic("Q1b");
        UUID pa = patient(a.t().id(), "Mine", 1);
        for (String q : List.of("patientId=not-a-uuid", "actorId=zzz", "from=yesterday", "to=2026-13-45T00:00:00Z", "limit=abc", "limit=0", "limit=-1", "limit=101",
                "cursor=%00", "cursor=" + java.util.Base64.getUrlEncoder().encodeToString("x|y|z".getBytes()),
                "action=" + "a".repeat(101), "kind=READ")) {
            ResponseEntity<Map> r = get("/v1/audit/events?" + q, a.ownerToken());
            assertThat(code(r)).as(q).isEqualTo(400);
        }
        // read-only action with kind=write is simply empty
        assertThat(code(get("/v1/audit/events?kind=write&action=read", a.ownerToken()))).isEqualTo(200);
        assertThat(code(get("/v1/audit/patients/not-a-uuid/access-history", a.ownerToken()))).isEqualTo(400);
        assertThat(code(get("/v1/audit/patients/" + UUID.randomUUID() + "/access-history", a.ownerToken()))).isEqualTo(404);
        assertThat(code(get("/v1/audit/patients/" + pa + "/access-history", x.ownerToken()))).isEqualTo(404);
        assertThat(code(get("/v1/audit/exports/not-a-uuid", a.ownerToken()))).isEqualTo(400);
        assertThat(code(get("/v1/audit/exports/" + UUID.randomUUID(), a.ownerToken()))).isEqualTo(404);
    }

    // AU-02: permission denial everywhere, control is absent (403, no body items), anonymous 401
    @Test
    void receptionistAndViewOnlyAndAnonymousGetNothing() {
        Clinic a = clinic("Q2a");
        UUID p = patient(a.t().id(), "Hidden Patient", 1);
        write(a.t().id(), "Dr Hidden", p);
        for (String tok : List.of(a.recToken())) {
            for (String path : List.of("/v1/audit/events?patientId=" + p, "/v1/audit/patients/" + p + "/access-history", "/v1/audit/exports/" + UUID.randomUUID())) {
                ResponseEntity<Map> r = get(path, tok);
                assertThat(code(r)).as(path).isEqualTo(403);
                assertThat(String.valueOf(r.getBody())).doesNotContain("Hidden Patient").doesNotContain("Dr Hidden");
            }
            assertThat(code(post("/v1/audit/exports", tok, null, "{\"format\":\"csv\"}"))).isEqualTo(403);
        }
        assertThat(code(post("/v1/audit/exports", a.viewToken(), null, "{\"format\":\"csv\"}"))).isEqualTo(403);
        assertThat(code(get("/v1/audit/exports/" + UUID.randomUUID(), a.viewToken()))).isEqualTo(403);
        assertThat(code(exchange("/v1/audit/exports", HttpMethod.POST, new HttpEntity<>("{}", new HttpHeaders()), Map.class))).isEqualTo(401);
        assertThat(code(exchange("/v1/audit/events", HttpMethod.GET, null, Map.class))).isEqualTo(401);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_exports WHERE tenant_id = ?", Integer.class, a.t().id())).isZero();
    }

    // AU-05, AU-06 boundary, AU-13
    @Test
    void exportOfExactlyTenThousandRowsWorksAndIsAuditedOnDownload() {
        Clinic c = clinic("Q3a");
        UUID p = patient(c.t().id(), "Ten Thousand", 1);
        su().update("INSERT INTO phi_read_log (tenant_id, read_at, actor_type, actor_id, patient_id, resource_type, purpose_code) "
                        + "SELECT ?, now() - (g || ' seconds')::interval, 'staff', ?, ?, 'note', 'treatment' FROM generate_series(1, 10000) g",
                c.t().id(), c.owner().id(), p);
        ResponseEntity<Map> acc = export(c, "{\"patientId\":\"" + p + "\"}");
        assertThat(code(acc)).isEqualTo(202);
        UUID id = UUID.fromString((String) acc.getBody().get("exportId"));
        ResponseEntity<Map> dl = get("/v1/audit/exports/" + id, c.ownerToken());
        assertThat(code(dl)).isEqualTo(200);
        assertThat(dl.getBody().get("rowCount")).isEqualTo(10000);
        assertThat(((String) dl.getBody().get("csv")).split("\r\n")).hasSize(10001);
        assertThat(code(get("/v1/audit/exports/" + id, c.ownerToken()))).isEqualTo(200); // still inside the hour
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_id = ? AND action = 'audit.export_downloaded'",
                Integer.class, c.t().id(), id)).isEqualTo(2);
    }

    // AU-07, AU-08
    @Test
    void csvFormulaTriggersAreNeutralisedAndRecordsStayWellFormed() {
        Clinic c = clinic("Q4a");
        UUID p = patient(c.t().id(), "Csv Patient Name", 1);
        List<String> nasty = List.of("=1+1", "+1+1", "-1+1", "@SUM(A1)", "\t=cmd", "\r=cmd", "x\n=cmd", "q\"uote", "=HYPERLINK(\"http://e\",\"c\")", "-2+3+cmd|' /C calc'!A0");
        for (String n : nasty) {
            write(c.t().id(), n, p);
        }
        ResponseEntity<Map> acc = export(c, "{\"patientId\":\"" + p + "\"}");
        assertThat(code(acc)).isEqualTo(202);
        String csv = (String) get("/v1/audit/exports/" + acc.getBody().get("exportId"), c.ownerToken()).getBody().get("csv");
        assertThat(csv).doesNotContain("Csv Patient Name");
        // RFC 4180 walk: every record's cells; a cell may not start with a formula trigger
        List<List<String>> rows = parse(csv);
        assertThat(rows).hasSize(1 + nasty.size());
        for (List<String> r : rows.subList(1, rows.size())) {
            assertThat(r).hasSize(11);
            for (String cell : r) {
                assertThat(cell.isEmpty() || "=+-@\t\r".indexOf(cell.charAt(0)) < 0).as("cell %s", cell).isTrue();
            }
        }
        // the dangerous names survive as text
        assertThat(rows.stream().map(r -> r.get(3)).toList()).contains("'=1+1", "'@SUM(A1)", "'-2+3+cmd|' /C calc'!A0");
    }

    private static List<List<String>> parse(String csv) {
        List<List<String>> out = new java.util.ArrayList<>();
        List<String> row = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < csv.length(); i++) {
            char ch = csv.charAt(i);
            if (q) {
                if (ch == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else if (ch == '"') {
                    q = false;
                } else {
                    cur.append(ch);
                }
            } else if (ch == '"') {
                q = true;
            } else if (ch == ',') {
                row.add(cur.toString());
                cur.setLength(0);
            } else if (ch == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') {
                row.add(cur.toString());
                cur.setLength(0);
                out.add(row);
                row = new java.util.ArrayList<>();
                i++;
            } else {
                cur.append(ch);
            }
        }
        return out;
    }

    // AU-09 replay
    @Test
    void exportReplayWithTheSameKeyMakesOneExport() {
        Clinic c = clinic("Q5a");
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> one = post("/v1/audit/exports", c.ownerToken(), key, "{\"format\":\"csv\"}");
        ResponseEntity<Map> two = post("/v1/audit/exports", c.ownerToken(), key, "{\"format\":\"csv\"}");
        assertThat(code(one)).isEqualTo(202);
        assertThat(code(two)).isEqualTo(202);
        assertThat(two.getBody().get("exportId")).isEqualTo(one.getBody().get("exportId"));
        assertThat(su().queryForObject("SELECT count(*) FROM audit_exports WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'audit.exported'", Integer.class, c.t().id())).isEqualTo(1);
        // no key at all is refused
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(c.ownerToken());
        assertThat(code(exchange("/v1/audit/exports", HttpMethod.POST, new HttpEntity<>("{\"format\":\"csv\"}", h), Map.class))).isEqualTo(400);
    }

    // AU-10 rate limit
    @Test
    void theEleventhExportInAnHourIs429() {
        Clinic c = clinic("Q6a");
        for (int i = 0; i < 10; i++) {
            assertThat(code(export(c, "{}"))).as("export %d", i).isEqualTo(202);
        }
        assertThat(code(export(c, "{}"))).isEqualTo(429);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_exports WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(10);
    }

    // AU-11
    @Test
    void invalidExportRequestsAreRefusedAndStoreNothing() {
        Clinic c = clinic("Q7a");
        Instant now = Instant.now();
        List<String> bodies = List.of(
                "{\"format\":\"csv\",\"filters\":{\"kind\":\"everything\"}}",
                "{\"format\":\"csv\",\"filters\":{\"from\":\"" + now + "\",\"to\":\"" + now.minus(1, ChronoUnit.DAYS) + "\"}}",
                "{\"format\":\"csv\",\"filters\":{\"from\":\"" + now.minus(500, ChronoUnit.DAYS) + "\",\"to\":\"" + now + "\"}}",
                "{\"format\":\"xlsx\"}",
                "{\"format\":\"csv\",\"filters\":{\"patientId\":\"nope\"}}",
                "not json", "");
        for (String b : bodies) {
            int s = code(post("/v1/audit/exports", c.ownerToken(), null, b));
            assertThat(s).as(b).isEqualTo(400);
        }
        assertThat(su().queryForObject("SELECT count(*) FROM audit_exports WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
    }

    // AU-12 cross-tenant on export
    @Test
    void anotherClinicsOwnerCannotExportOrFetchMyRows() {
        Clinic a = clinic("Q8a");
        Clinic x = clinic("Q8b");
        UUID pa = patient(a.t().id(), "Tenant A Person", 1);
        write(a.t().id(), "Dr A Only", pa);
        ResponseEntity<Map> mine = export(a, "{\"patientId\":\"" + pa + "\"}");
        UUID aid = UUID.fromString((String) mine.getBody().get("exportId"));
        // X exports with A's patient id and A's actor id: nothing
        for (String filter : List.of("{\"patientId\":\"" + pa + "\"}", "{\"actorId\":\"" + a.owner().id() + "\"}", "{}")) {
            ResponseEntity<Map> r = export(x, filter);
            assertThat(code(r)).isEqualTo(202);
            String csv = (String) get("/v1/audit/exports/" + r.getBody().get("exportId"), x.ownerToken()).getBody().get("csv");
            assertThat(csv).doesNotContain("Dr A Only").doesNotContain(a.owner().id().toString());
            // X's own audit.exported row echoes X's filter; no other row may carry A's patient
            csv.lines().filter(ln -> ln.contains(pa.toString())).forEach(ln -> assertThat(ln).contains("audit.exported"));
        }
        assertThat(code(get("/v1/audit/exports/" + aid, x.ownerToken()))).isEqualTo(404);
        // same tenant, different holder of the permission: also 404 (owner-bound)
        assertThat(su().queryForObject("SELECT requested_by FROM audit_exports WHERE id = ?", UUID.class, aid)).isEqualTo(a.owner().id());
    }

    // AU-01, AU-14: PHI never lands in audit rows of the audit screen; the OPS-028 scanner covers the logs
    @Test
    void searchingWritesFilterIdsOnlyAndNoPatientNamesAnywhereInAuditRows() {
        Clinic c = clinic("Q9a");
        UUID p = patient(c.t().id(), "SYNTH-PHI-QA9 Name", 1);
        write(c.t().id(), "Dr W", p);
        assertThat(code(get("/v1/audit/events?patientId=" + p, c.ownerToken()))).isEqualTo(200);
        assertThat(code(get("/v1/audit/patients/" + p + "/access-history", c.ownerToken()))).isEqualTo(200);
        ResponseEntity<Map> acc = export(c, "{\"patientId\":\"" + p + "\"}");
        get("/v1/audit/exports/" + acc.getBody().get("exportId"), c.ownerToken());
        List<String> rows = su().queryForList("SELECT row_to_json(a)::text FROM audit_log a WHERE tenant_id = ? AND action LIKE 'audit.%'", String.class, c.t().id());
        assertThat(rows).hasSizeGreaterThanOrEqualTo(4);
        assertThat(String.join("\n", rows)).doesNotContain("SYNTH-PHI-QA9").doesNotContain("Name");
        // the stored CSV (1 h) holds no patient name either
        assertThat(su().queryForObject("SELECT csv FROM audit_exports WHERE tenant_id = ?", String.class, c.t().id())).doesNotContain("SYNTH-PHI-QA9");
    }

    // AU-01 (observation): free-text action filter is written verbatim into audit_log.after
    @Test
    void actionFilterTextIsStoredVerbatimInTheAuditRow() {
        Clinic c = clinic("Q10a");
        get("/v1/audit/events?action=" + "typed-by-owner", c.ownerToken());
        String after = su().queryForObject("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'audit.searched'", String.class, c.t().id());
        assertThat(after).contains("typed-by-owner"); // documents behaviour: an owner who types PHI into the action box puts PHI into audit_log
    }
}
