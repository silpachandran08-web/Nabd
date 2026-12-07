package com.nabd.hms.shared.auditview;

import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.staff.presets.RolePresets;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLT-040: the Owner's audit screen: combined writes and reads, per-patient history, keyset paging, 13-month cap, tenant isolation,
 * who may call it, CSV export (cap, formula safety, audited, owner-bound, expiry) and that looking is itself audited. */
class Plt040AuditScreenApiTest extends ApiTestBase {

    @Autowired AuditService audit;

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, String receptionistToken, String viewOnlyToken) {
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

    private void write(UUID tenantId, String actorName, String action, String entityType, UUID entityId, Object after) {
        inTenantTx(tenantId, () -> audit.record(tenantId, "staff", UUID.randomUUID(), actorName, "Doctor", "203.0.113.7", action, entityType, entityId, null, after));
    }

    private void read(UUID tenantId, UUID actorId, UUID patientId, Instant at, String purpose) {
        inTenantTx(tenantId, () -> jdbc.update("INSERT INTO phi_read_log (tenant_id, read_at, actor_type, actor_id, patient_id, resource_type, purpose_code, ip) "
                + "VALUES (?, ?, 'staff', ?, ?, 'note', ?, '203.0.113.8'::inet)", tenantId, java.sql.Timestamp.from(at), actorId, patientId, purpose));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(ResponseEntity<Map> r) {
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private ResponseEntity<Map> get(String path, String token) {
        return exchange(path, HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> post(String path, String token, Object body) {
        return exchange(path, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    @Test
    void combinedSearchShowsWritesAndReadsNewestFirstWithActorPurposeAndTime() {
        Clinic c = clinic("A40a");
        UUID p = patient(c.t().id(), "Seen Patient", 1);
        UUID other = patient(c.t().id(), "Other Patient", 2);
        Instant now = Instant.now();
        write(c.t().id(), "Dr Writer", "patient.updated", "patient", p, Map.of("fields", List.of("phone")));
        write(c.t().id(), "Dr Writer", "invoice.created", "invoice", UUID.randomUUID(), Map.of("patientId", p.toString()));
        write(c.t().id(), "Dr Writer", "patient.updated", "patient", other, Map.of("fields", List.of("phone")));
        UUID reader = c.owner().id();
        read(c.t().id(), reader, p, now.plus(5, ChronoUnit.SECONDS), "treatment");
        read(c.t().id(), reader, other, now.plus(6, ChronoUnit.SECONDS), "billing");

        String future = "&to=" + Instant.now().plus(10, ChronoUnit.MINUTES); // the seeded reads are a few seconds ahead
        ResponseEntity<Map> r = get("/v1/audit/events?patientId=" + p + future, c.ownerToken());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> its = items(r);
        assertThat(its).extracting(i -> i.get("kind")).containsExactly("read", "write", "write");
        assertThat(its.get(0).get("purpose")).isEqualTo("treatment");
        assertThat(its.get(0).get("patientName")).isEqualTo("Seen Patient");
        assertThat(((Map<?, ?>) its.get(1).get("actor")).get("name")).isEqualTo("Dr Writer");
        assertThat(((Map<?, ?>) its.get(1).get("actor")).get("role")).isEqualTo("Doctor");
        assertThat(its.get(1).get("ip")).isEqualTo("203.0.113.7");
        assertThat(its).extracting(i -> i.get("patientId")).containsOnly(p.toString());
        assertThat(its.toString()).doesNotContain("fields"); // no before/after payload

        ResponseEntity<Map> rr = get("/v1/audit/events?patientId=" + p + "&kind=read" + future, c.ownerToken());
        assertThat(rr.getStatusCode()).as(String.valueOf(rr.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(items(rr)).hasSize(1);
        assertThat(items(get("/v1/audit/events?patientId=" + p + "&kind=write&action=invoice.created" + future, c.ownerToken()))).hasSize(1);
        assertThat(items(get("/v1/audit/events?patientId=" + p + "&action=read" + future, c.ownerToken()))).extracting(i -> i.get("kind")).containsOnly("read");
        assertThat(items(get("/v1/audit/events?actorId=" + reader + "&kind=read" + future, c.ownerToken()))).hasSize(2);
    }

    @Test
    void pagingWalksEveryRowOnceEvenWhenTimestampsTie() {
        Clinic c = clinic("A40b");
        UUID p = patient(c.t().id(), "Paged Patient", 1);
        Instant same = Instant.now().plus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS);
        for (int i = 0; i < 4; i++) {
            read(c.t().id(), c.owner().id(), p, same, "treatment"); // four reads at one instant
        }
        for (int i = 0; i < 3; i++) {
            write(c.t().id(), "Dr W", "patient.updated", "patient", p, Map.of("fields", List.of("phone")));
        }
        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            ResponseEntity<Map> r = get("/v1/audit/events?patientId=" + p + "&limit=2&to=" + Instant.now().plus(10, ChronoUnit.MINUTES) + (cursor == null ? "" : "&cursor=" + cursor), c.ownerToken());
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            items(r).stream().filter(i -> !String.valueOf(i.get("action")).startsWith("audit.")).forEach(i -> seen.add(i.get("kind") + "@" + i.get("at") + "#" + seen.size()));
            cursor = (String) r.getBody().get("nextCursor");
            pages++;
        } while (cursor != null && pages < 10);
        assertThat(seen).hasSize(7);
        assertThat(pages).isEqualTo(4);
        long reads = seen.stream().filter(s -> s.startsWith("read")).count();
        assertThat(reads).isEqualTo(4);
    }

    @Test
    void rangeLimitKindAndCursorAreValidated() {
        Clinic c = clinic("A40c");
        Instant to = Instant.now();
        ResponseEntity<Map> big = get("/v1/audit/events?from=" + to.minus(400, ChronoUnit.DAYS) + "&to=" + to, c.ownerToken());
        assertThat(big.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(big.getBody().get("code")).isEqualTo("RANGE_TOO_LARGE");
        assertThat(get("/v1/audit/events?from=" + to.minus(390, ChronoUnit.DAYS) + "&to=" + to, c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/v1/audit/events?limit=101", c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/v1/audit/events?kind=everything", c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/v1/audit/events?cursor=garbage", c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/v1/audit/events?from=" + to + "&to=" + to.minus(1, ChronoUnit.DAYS), c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void onlyHoldersOfCompliancePermissionsGetIn() {
        Clinic c = clinic("A40d");
        UUID p = patient(c.t().id(), "Guarded", 1);
        for (String path : List.of("/v1/audit/events", "/v1/audit/patients/" + p + "/access-history")) {
            assertThat(get(path, c.receptionistToken()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(get(path, c.viewOnlyToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(post("/v1/audit/exports", c.receptionistToken(), Map.of("format", "csv")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post("/v1/audit/exports", c.viewOnlyToken(), Map.of("format", "csv")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/v1/audit/exports/" + UUID.randomUUID(), c.receptionistToken()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/audit/events", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void anotherClinicSeesNothingAndItsPatientIsA404() {
        Clinic a = clinic("A40e");
        Clinic b = clinic("B40e");
        UUID pa = patient(a.t().id(), "Clinic A Patient", 1);
        write(a.t().id(), "Dr A", "patient.updated", "patient", pa, Map.of("fields", List.of("phone")));
        read(a.t().id(), a.owner().id(), pa, Instant.now(), "treatment");
        assertThat(items(get("/v1/audit/events?patientId=" + pa, b.ownerToken()))).isEmpty();
        assertThat(items(get("/v1/audit/events?actorId=" + a.owner().id(), b.ownerToken()))).isEmpty();
        assertThat(get("/v1/audit/patients/" + pa + "/access-history", b.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(items(get("/v1/audit/events", b.ownerToken())).toString()).doesNotContain("Clinic A Patient").doesNotContain("Dr A");
    }

    @Test
    void lookingIsAuditedAndAccessHistoryIsAReadOfThatPatient() throws Exception {
        Clinic c = clinic("A40f");
        UUID p = patient(c.t().id(), "Watched", 1);
        assertThat(get("/v1/audit/events?patientId=" + p, c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/v1/audit/patients/" + p + "/access-history", c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 100 && su().queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND resource_type = 'access_history'", Integer.class, c.t().id()) == 0; i++) Thread.sleep(100); // the read row is written asynchronously
        List<String> actions = su().queryForList("SELECT action FROM audit_log WHERE tenant_id = ? AND actor_id = ? ORDER BY id", String.class, c.t().id(), c.owner().id());
        assertThat(actions).contains("audit.searched", "audit.patient_history_viewed");
        assertThat(su().queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND patient_id = ? AND resource_type = 'access_history' AND actor_id = ?",
                Integer.class, c.t().id(), p, c.owner().id())).isEqualTo(1);
        // the history now shows the owner's own look
        assertThat(items(get("/v1/audit/patients/" + p + "/access-history", c.ownerToken())))
                .anyMatch(i -> "access_history".equals(i.get("resourceType")) && "directory".equals(i.get("purpose")));
    }

    @Test
    void exportIsFormulaSafeAuditedOwnerBoundAndExpires() throws Exception {
        Clinic c = clinic("A40g");
        UUID p = patient(c.t().id(), "Exported", 1);
        write(c.t().id(), "=HYPERLINK(\"http://evil\")", "patient.updated", "patient", p, Map.of("fields", List.of("phone")));
        write(c.t().id(), "@SUM(1)", "patient.updated", "patient", p, Map.of("fields", List.of("phone")));
        write(c.t().id(), "Dr, Comma", "patient.updated", "patient", p, Map.of("fields", List.of("phone")));
        ResponseEntity<Map> acc = post("/v1/audit/exports", c.ownerToken(), Map.of("format", "csv", "filters", Map.of("patientId", p.toString())));
        assertThat(acc.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        UUID id = UUID.fromString((String) acc.getBody().get("exportId"));
        ResponseEntity<Map> dl = get("/v1/audit/exports/" + id, c.ownerToken());
        assertThat(dl.getStatusCode()).isEqualTo(HttpStatus.OK);
        String csv = (String) dl.getBody().get("csv");
        assertThat(dl.getBody().get("rowCount")).isEqualTo(3);
        for (int i = 0; i < 100 && su().queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND resource_type = 'audit_export'", Integer.class, c.t().id()) == 0; i++) Thread.sleep(100);
        assertThat(su().queryForList("SELECT patient_id FROM phi_read_log WHERE tenant_id = ? AND resource_type = 'audit_export' AND resource_id = ?", UUID.class, c.t().id(), id))
                .as("PLT-039: the export download reads each patient in the file").containsExactly(p);
        assertThat(csv).startsWith("time,kind,actor_id,actor_name");
        assertThat(csv).contains("'=HYPERLINK(\"\"http://evil\"\")").contains(",'@SUM(1),").contains("\"Dr, Comma\"");
        assertThat(csv.lines().skip(1)).noneMatch(l -> l.matches(".*(^|,)[=+@-].*") && !l.contains("'")).allMatch(l -> !l.contains(",=") && !l.contains(",@"));
        assertThat(csv).doesNotContain("Exported"); // no patient name in the file
        assertThat(su().queryForList("SELECT action FROM audit_log WHERE tenant_id = ? AND entity_id = ? ORDER BY id", String.class, c.t().id(), id))
                .containsExactly("audit.exported", "audit.export_downloaded");

        // another holder of the permission cannot fetch it
        UUID role2 = seedRole(c.t().id(), "Owner2", false, new ModuleGrant("compliance", true, false, false, true, true, false, true));
        String second = loginAndGetAccessToken(seedStaff(c.t(), role2, "second40g@a.com", phone("second40g", 9), false));
        assertThat(get("/v1/audit/exports/" + id, second).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        su().update("UPDATE audit_exports SET expires_at = now() - interval '1 minute' WHERE id = ?", id);
        assertThat(get("/v1/audit/exports/" + id, c.ownerToken()).getStatusCode()).isEqualTo(HttpStatus.GONE);
    }

    @Test
    void exportAboveTenThousandRowsIsRefused() {
        Clinic c = clinic("A40h");
        UUID p = patient(c.t().id(), "Many Reads", 1);
        su().update("INSERT INTO phi_read_log (tenant_id, read_at, actor_type, actor_id, patient_id, resource_type, purpose_code) "
                + "SELECT ?, now() - (g || ' seconds')::interval, 'staff', ?, ?, 'note', 'treatment' FROM generate_series(1, 10001) g",
                c.t().id(), c.owner().id(), p);
        ResponseEntity<Map> r = post("/v1/audit/exports", c.ownerToken(), Map.of("format", "csv", "filters", Map.of("patientId", p.toString())));
        assertThat(r.getStatusCode().value()).isEqualTo(413);
        assertThat(r.getBody().get("code")).isEqualTo("TOO_MANY_ROWS");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_exports WHERE tenant_id = ?", Integer.class, c.t().id())).isZero();
        assertThat(post("/v1/audit/exports", c.ownerToken(), Map.of("format", "pdf")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void onlyTheOwnerPresetsHoldTheComplianceGrantByDefault() {
        for (RolePresets.Preset preset : RolePresets.ALL) {
            ModuleGrant g = preset.grants().stream().filter(x -> x.module().equals("compliance")).findFirst().orElseThrow();
            boolean holds = g.view() || g.approve() || g.export();
            assertThat(holds).as(preset.code()).isEqualTo(preset.code().equals("owner") || preset.code().equals("owner_doctor"));
        }
        ModuleGrant owner = RolePresets.byCode("owner").orElseThrow().grants().stream().filter(x -> x.module().equals("compliance")).findFirst().orElseThrow();
        assertThat(owner.view() && owner.approve() && owner.export()).isTrue();
    }
}
