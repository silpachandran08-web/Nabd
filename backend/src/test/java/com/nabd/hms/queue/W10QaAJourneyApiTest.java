package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import com.nabd.hms.common.ModuleGrant;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-A, ACC-020 (J1-J8): validation 4xx, permissions, replay, PHI-free event/audit, tenant isolation. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaAJourneyApiTest extends ApiTestBase {

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private record Ctx(SeededTenant tenant, String token, String viewerToken, SeededStaff lab, SeededStaff consult, UUID labDept, UUID consultDept, String templateId, JdbcTemplate admin) {
    }

    private Ctx seed(String n) {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff lab = seedStaff(tenant, roleId, "wq-lab" + n + "@a.com", "+91960009" + n + "1", false);
        SeededStaff consult = seedStaff(tenant, roleId, "wq-doc" + n + "@a.com", "+91960009" + n + "2", false);
        String token = loginAndGetAccessToken(consult);
        UUID viewRole = seedRole(tenant.id(), "WqQueueView", false, new ModuleGrant("queue", true, false, false, false, false, false, false));
        String viewer = loginAndGetAccessToken(seedStaff(tenant, viewRole, "wq-v" + n + "@a.com", "+91960009" + n + "3", false));
        JdbcTemplate admin = new JdbcTemplate(superuserDataSource());
        UUID labDept = UUID.randomUUID(), consultDept = UUID.randomUUID();
        admin.update("INSERT INTO departments (id, tenant_id, name) VALUES (?,?,'Lab')", labDept, tenant.id());
        admin.update("INSERT INTO departments (id, tenant_id, name) VALUES (?,?,'Consult')", consultDept, tenant.id());
        admin.update("UPDATE staff SET department_id = ? WHERE id = ?", labDept, lab.id());
        admin.update("UPDATE staff SET department_id = ? WHERE id = ?", consultDept, consult.id());
        int dow = LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7;
        for (SeededStaff s : List.of(lab, consult)) {
            exchange("/v1/doctors/" + s.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of("dayOfWeek", dow, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
            exchange("/v1/doctors/" + s.id() + "/session/start", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class);
        }
        ResponseEntity<Map> t = exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(token, Map.of("code", "wq", "name", "WQ", "stations", List.of(
                Map.of("kind", "collection", "name", "Collect", "departmentId", labDept.toString()),
                Map.of("kind", "consult", "name", "Consult", "departmentId", consultDept.toString())))), Map.class);
        assertThat(t.getStatusCode()).as(String.valueOf(t.getBody())).isEqualTo(HttpStatus.CREATED);
        return new Ctx(tenant, token, viewer, lab, consult, labDept, consultDept, (String) t.getBody().get("id"), admin);
    }

    private record Visit(String entryId, String patientId, String name, String phone) {
    }

    private Visit checkInAtLab(Ctx c, String name, String phone) {
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", name, "phone", phone, "dob", "1985-05-05", "gender", "female")), Map.class).getBody().get("id");
        ResponseEntity<Map> in = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patientId, "doctorId", c.lab().id().toString())), Map.class);
        assertThat(in.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return new Visit((String) in.getBody().get("id"), patientId, name, phone);
    }

    private void walkToInConsult(Ctx c, String entryId) {
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult")) {
            assertThat(exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("status", s)), Map.class).getStatusCode()).as(s).isEqualTo(HttpStatus.OK);
        }
    }

    private ResponseEntity<Map> attach(String token, String entry, Object templateId) {
        return exchange("/v1/queue/" + entry + "/journey", HttpMethod.POST, authedJsonBody(token, Map.of("templateId", templateId)), Map.class);
    }

    private Map<String, Object> st(String kind, UUID dept, Map<String, Object> extra) {
        Map<String, Object> m = new java.util.HashMap<>(Map.of("kind", kind, "departmentId", dept.toString()));
        m.putAll(extra);
        return m;
    }

    @Test
    void j1_templateValidationIsClientErrorNotServerError() {
        Ctx c = seed("1");
        List<Object> nine = new ArrayList<>();
        for (int i = 0; i < 9; i++) nine.add(st("consult", c.consultDept(), Map.of()));
        List<Map<String, Object>> cases = List.of(
                Map.of("code", "t9", "name", "Nine", "stations", nine),
                Map.of("code", "t0", "name", "Zero", "stations", List.of()),
                Map.of("code", "BAD CODE", "name", "x", "stations", List.of(st("consult", c.consultDept(), Map.of()))),
                Map.of("code", "tk", "name", "x", "stations", List.of(st("Bad Kind!", c.consultDept(), Map.of()))),
                Map.of("code", "tp", "name", "x", "stations", List.of(st("consult", c.consultDept(), Map.of("medianSeconds", 600, "p80Seconds", 300)))),
                Map.of("code", "tr", "name", "x", "stations", List.of(st("consult", c.consultDept(), Map.of("medianSeconds", 59, "p80Seconds", 120)))),
                Map.of("code", "tr2", "name", "x", "stations", List.of(st("consult", c.consultDept(), Map.of("medianSeconds", 60, "p80Seconds", 14401)))),
                Map.of("code", "tn", "name", "n".repeat(81), "stations", List.of(st("consult", c.consultDept(), Map.of()))),
                Map.of("code", "tb", "name", "   ", "stations", List.of(st("consult", c.consultDept(), Map.of()))),
                Map.of("name", "no code", "stations", List.of(st("consult", c.consultDept(), Map.of()))));
        for (Map<String, Object> body : cases) {
            ResponseEntity<Map> r = exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
            assertThat(r.getStatusCode().is4xxClientError()).as("%s -> %s %s", body.get("code"), r.getStatusCode(), r.getBody()).isTrue();
        }
        // boundary: 8 stations, duration 60/14400 accepted
        List<Object> eight = new ArrayList<>();
        for (int i = 0; i < 8; i++) eight.add(st("consult", c.consultDept(), Map.of("medianSeconds", 60, "p80Seconds", 14400)));
        assertThat(exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", "t8", "name", "Eight", "stations", eight)), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // malformed
        assertThat(exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), "{bad"), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), Map.of("code", "tx", "name", "x", "stations", List.of(Map.of("kind", "consult", "departmentId", "nope")))), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }

    @Test
    void j2_viewerCanReadButNotWrite() {
        Ctx c = seed("2");
        Visit v = checkInAtLab(c, "Wq Two", "+919999970002");
        assertThat(exchange("/v1/journey-templates", HttpMethod.GET, authed(c.viewerToken()), List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.viewerToken(), Map.of("code", "vv", "name", "vv", "stations", List.of(st("consult", c.consultDept(), Map.of())))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(attach(c.viewerToken(), v.entryId(), c.templateId()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        attach(c.token(), v.entryId(), c.templateId());
        assertThat(exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBody(c.viewerToken(), Map.of("expectedStatus", "in_consult")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/encounters/" + v.entryId() + "/journey", HttpMethod.GET, authed(c.viewerToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/encounters/" + v.entryId() + "/journey", HttpMethod.GET, new org.springframework.http.HttpEntity<>(new org.springframework.http.HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void j3_j4_attachTwiceAndBadCompletes() {
        Ctx c = seed("3");
        Visit v = checkInAtLab(c, "Wq Three", "+919999970003");
        assertThat(attach(c.token(), v.entryId(), c.templateId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> twice = attach(c.token(), v.entryId(), c.templateId());
        assertThat(twice.getStatusCode().is5xxServerError()).as("second attach %s", twice.getBody()).isFalse();
        assertThat(c.admin().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);
        assertThat(attach(c.token(), v.entryId(), UUID.randomUUID()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(attach(c.token(), UUID.randomUUID().toString(), c.templateId()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/queue/" + v.entryId() + "/journey", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBody(c.token(), Map.of("expectedStatus", "")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/queue/" + UUID.randomUUID() + "/complete-station", HttpMethod.POST, authedJsonBody(c.token(), Map.of("expectedStatus", "in_consult")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // not in consult yet: a stale or early tap is a 409 and changes nothing
        ResponseEntity<Map> early = exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBody(c.token(), Map.of("expectedStatus", "checked_in")), Map.class);
        assertThat(early.getStatusCode().is5xxServerError()).as("%s", early.getBody()).isFalse();
        assertThat(c.admin().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(1);
        // attach after the visit left the queue is refused
        walkToInConsult(c, v.entryId());
        assertThat(exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBody(c.token(), Map.of("expectedStatus", "waiting")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void j5_j6_replayOpensOneLegAndEventAndAuditCarryNoPatientData() {
        Ctx c = seed("5");
        Visit v = checkInAtLab(c, "Wq Phi Name", "+919999970005");
        attach(c.token(), v.entryId(), c.templateId());
        walkToInConsult(c, v.entryId());
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, Map.of("expectedStatus", "in_consult")), Map.class);
        ResponseEntity<Map> replay = exchange("/v1/queue/" + v.entryId() + "/complete-station", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "Idempotency-Key", key, Map.of("expectedStatus", "in_consult")), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getStatusCode()).as("replay %s", replay.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(2);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'visit.station.completed.v1'", Integer.class, c.tenant().id())).isEqualTo(1);
        String payload = c.admin().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'visit.station.completed.v1'", String.class, c.tenant().id());
        assertThat(payload).doesNotContain(v.patientId()).doesNotContain(v.name()).doesNotContain(v.phone()).doesNotContain("patient");
        List<String> audit = c.admin().queryForList("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action IN ('queue.station_complete','journey_template.create')", String.class, c.tenant().id());
        assertThat(audit).isNotEmpty().allSatisfy(a -> assertThat(a).doesNotContain(v.patientId()).doesNotContain(v.name()).doesNotContain(v.phone()));
    }

    @Test
    void j7_j8_tenantIsolationAndUnknownEncounter() {
        Ctx a = seed("7");
        Ctx b = seed("8");
        Visit vb = checkInAtLab(b, "Wq Eight", "+919999970008");
        // B's entry cannot start A's template
        ResponseEntity<Map> r = attach(b.token(), vb.entryId(), a.templateId());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // A cannot see B's journey, B's template list has only its own
        attach(b.token(), vb.entryId(), b.templateId());
        assertThat(((List) exchange("/v1/encounters/" + vb.entryId() + "/journey", HttpMethod.GET, authed(a.token()), Map.class).getBody().get("stations"))).isEmpty();
        List<Map> mine = exchange("/v1/journey-templates", HttpMethod.GET, authed(a.token()), List.class).getBody();
        assertThat(mine).extracting(m -> m.get("id")).containsExactly(a.templateId());
        // a template naming B's department cannot be created by A
        assertThat(exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(a.token(), Map.of("code", "xx", "name", "xx", "stations", List.of(st("consult", b.labDept(), Map.of())))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> none = exchange("/v1/encounters/" + UUID.randomUUID() + "/journey", HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
