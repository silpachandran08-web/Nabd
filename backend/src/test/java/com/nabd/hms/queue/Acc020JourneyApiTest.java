package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-020: lab before consult: templates, per-station ETAs, completing a station opens the next leg, tenant isolation. */
@SuppressWarnings("unchecked")
class Acc020JourneyApiTest extends ApiTestBase {

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private record Ctx(SeededTenant tenant, String token, SeededStaff lab, SeededStaff consult, UUID labDept, UUID consultDept, String templateId, JdbcTemplate admin) {
    }

    private Ctx seed() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff lab = seedStaff(tenant, roleId, "j-lab@a.com", "+919600080001", false);
        SeededStaff consult = seedStaff(tenant, roleId, "j-doc@a.com", "+919600080002", false);
        String token = loginAndGetAccessToken(consult);
        JdbcTemplate admin = new JdbcTemplate(superuserDataSource());
        UUID labDept = UUID.randomUUID();
        UUID consultDept = UUID.randomUUID();
        admin.update("INSERT INTO departments (id, tenant_id, name) VALUES (?,?,'Lab')", labDept, tenant.id());
        admin.update("INSERT INTO departments (id, tenant_id, name) VALUES (?,?,'Consult')", consultDept, tenant.id());
        admin.update("UPDATE staff SET department_id = ? WHERE id = ?", labDept, lab.id());
        admin.update("UPDATE staff SET department_id = ? WHERE id = ?", consultDept, consult.id());
        int dow = LocalDate.now(ZoneOffset.UTC).getDayOfWeek().getValue() % 7;
        for (SeededStaff s : List.of(lab, consult)) {
            exchange("/v1/doctors/" + s.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, Map.of(
                    "dayOfWeek", dow, "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15)), Map.class);
            assertThat(exchange("/v1/doctors/" + s.id() + "/session/start", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class)
                    .getStatusCode().is2xxSuccessful()).isTrue();
        }
        ResponseEntity<Map> t = exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(token, Map.of(
                "code", "lab-before-consult", "name", "Lab before consult", "stations", List.of(
                        Map.of("kind", "collection", "name", "Sample collection", "departmentId", labDept.toString(), "medianSeconds", 300, "p80Seconds", 420),
                        Map.of("kind", "consult", "name", "Consult", "departmentId", consultDept.toString())))), Map.class);
        assertThat(t.getStatusCode()).as(String.valueOf(t.getBody())).isEqualTo(HttpStatus.CREATED);
        return new Ctx(tenant, token, lab, consult, labDept, consultDept, (String) t.getBody().get("id"), admin);
    }

    private String checkInAtLab(Ctx c, String name, String phone) {
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", name, "phone", phone, "dob", "1985-05-05", "gender", "female")), Map.class).getBody().get("id");
        ResponseEntity<Map> in = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patientId, "doctorId", c.lab().id().toString())), Map.class);
        assertThat(in.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) in.getBody().get("id");
    }

    private void walkToInConsult(Ctx c, String entryId) {
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult")) {
            assertThat(exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("status", s)), Map.class)
                    .getStatusCode()).as(s).isEqualTo(HttpStatus.OK);
        }
    }

    private ResponseEntity<Map> complete(Ctx c, String entryId, String expected) {
        return exchange("/v1/queue/" + entryId + "/complete-station", HttpMethod.POST, authedJsonBody(c.token(), Map.of("expectedStatus", expected)), Map.class);
    }

    @Test
    void labBeforeConsultGivesEveryStationARangeThenOpensTheConsultLegOnCompletion() {
        Ctx c = seed();
        String entry = checkInAtLab(c, "Journey One", "+919999980001");
        ResponseEntity<Map> started = exchange("/v1/queue/" + entry + "/journey", HttpMethod.POST, authedJsonBody(c.token(), Map.of("templateId", c.templateId())), Map.class);
        assertThat(started.getStatusCode()).as(String.valueOf(started.getBody())).isEqualTo(HttpStatus.OK);

        // AC1 and AC4: both stations listed in order, each with a range (the second is chained from the first)
        ResponseEntity<Map> j = exchange("/v1/encounters/" + entry + "/journey", HttpMethod.GET, authed(c.token()), Map.class);
        List<Map<String, Object>> st = (List<Map<String, Object>>) j.getBody().get("stations");
        assertThat(st).hasSize(2);
        assertThat(st.get(0)).containsEntry("seq", 1).containsEntry("name", "Sample collection").containsEntry("status", "checked_in");
        assertThat(st.get(1)).containsEntry("seq", 2).containsEntry("name", "Consult").containsEntry("status", "pending");
        for (var s : st) {
            assertThat(s.get("p50At")).isNotNull();
            assertThat(java.time.Instant.parse((String) s.get("p80At"))).isAfter(java.time.Instant.parse((String) s.get("p50At")));
        }
        assertThat(java.time.Instant.parse((String) st.get(1).get("p50At"))).isAfterOrEqualTo(java.time.Instant.parse((String) st.get(0).get("p50At")));
        assertThat(j.getBody().get("completeP50At")).isNotNull(); // the whole-visit estimate

        // AC2: lab done -> consult leg waiting, same encounter, on the consult doctor
        walkToInConsult(c, entry);
        ResponseEntity<Map> done = complete(c, entry, "in_consult");
        assertThat(done.getStatusCode()).as(String.valueOf(done.getBody())).isEqualTo(HttpStatus.OK);
        Map<String, Object> closed = (Map<String, Object>) done.getBody().get("closedLeg");
        Map<String, Object> next = (Map<String, Object>) done.getBody().get("nextLeg");
        assertThat(closed.get("status")).isEqualTo("transferred_out");
        assertThat(next.get("status")).isEqualTo("waiting");
        assertThat(next.get("doctorId")).isEqualTo(c.consult().id().toString());
        assertThat(next.get("departmentId")).isEqualTo(c.consultDept().toString());
        assertThat(next.get("encounterId")).isEqualTo(closed.get("encounterId"));
        assertThat(c.admin().queryForObject("SELECT station_seq FROM queue_entries WHERE id = ?::uuid", Integer.class, next.get("id"))).isEqualTo(2);

        // the consult ETA is recomputed from the new leg: it now comes from the engine for that waiting entry
        List<Map<String, Object>> after = (List<Map<String, Object>>) exchange("/v1/encounters/" + entry + "/journey", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("stations");
        assertThat(after.get(0)).containsEntry("status", "done");
        assertThat(after.get(0).get("p50At")).isNull();
        assertThat(after.get(1)).containsEntry("status", "waiting");
        assertThat(after.get(1).get("p50At")).isNotNull();

        // the event carries the encounter and positions, never a patient id
        String payload = c.admin().queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'visit.station.completed.v1' AND tenant_id = ?", String.class, c.tenant().id());
        assertThat(payload).contains(entry).contains(next.get("id").toString()).doesNotContain(String.valueOf(closed.get("patientId")));
        assertThat(c.admin().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'queue.station_complete'", Integer.class, c.tenant().id())).isEqualTo(1);

        // CAS: a second tap from a stale screen is a 409 and opens nothing
        ResponseEntity<Map> again = complete(c, entry, "in_consult");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(c.admin().queryForObject("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", Integer.class, c.tenant().id())).isEqualTo(2);

        // the last station is finished through billing, not here
        ResponseEntity<Map> last = complete(c, next.get("id").toString(), "waiting");
        assertThat(last.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(last.getBody().get("type").toString()).contains("journey-final-station");
    }

    @Test
    void aVisitAtTheWrongFirstStationCannotStartTheJourneyAndAPlainVisitHasNone() {
        Ctx c = seed();
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "name", "Journey Two", "phone", "+919999980002", "dob", "1990-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "patientId", patientId, "doctorId", c.consult().id().toString())), Map.class).getBody().get("id");
        assertThat(exchange("/v1/queue/" + entry + "/journey", HttpMethod.POST, authedJsonBody(c.token(), Map.of("templateId", c.templateId())), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(((List<?>) exchange("/v1/encounters/" + entry + "/journey", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("stations"))).isEmpty();
        assertThat(complete(c, entry, "checked_in").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // not in a journey
    }

    @Test
    void noOneOnDutyAtTheNextStationLeavesTheLabLegOpen() {
        Ctx c = seed();
        String entry = checkInAtLab(c, "Journey Three", "+919999980003");
        exchange("/v1/queue/" + entry + "/journey", HttpMethod.POST, authedJsonBody(c.token(), Map.of("templateId", c.templateId())), Map.class);
        walkToInConsult(c, entry);
        c.admin().update("UPDATE doctor_sessions SET state = 'out' WHERE doctor_id = ?", c.consult().id());
        ResponseEntity<Map> r = complete(c, entry, "in_consult");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(c.admin().queryForObject("SELECT status FROM queue_entries WHERE id = ?::uuid", String.class, entry)).isEqualTo("in_consult");
    }

    @Test
    void anotherClinicSeesNoJourneyAndCannotCompleteIt() {
        Ctx c = seed();
        String entry = checkInAtLab(c, "Journey Four", "+919999980004");
        exchange("/v1/queue/" + entry + "/journey", HttpMethod.POST, authedJsonBody(c.token(), Map.of("templateId", c.templateId())), Map.class);
        SeededTenant other = seedTenant();
        SeededStaff otherStaff = seedStaff(other, seedFullAccessRole(other.id()), "j-other@a.com", "+919600080009", false);
        String otherToken = loginAndGetAccessToken(otherStaff);
        assertThat(((List<?>) exchange("/v1/encounters/" + entry + "/journey", HttpMethod.GET, authed(otherToken), Map.class).getBody().get("stations"))).isEmpty();
        assertThat(exchange("/v1/queue/" + entry + "/complete-station", HttpMethod.POST, authedJsonBody(otherToken, Map.of("expectedStatus", "in_consult")), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(((List<?>) exchange("/v1/journey-templates", HttpMethod.GET, authed(otherToken), List.class).getBody())).isEmpty();
    }

    @Test
    void templateValidation() {
        Ctx c = seed();
        ResponseEntity<Map> noDept = exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "code", "bad", "name", "Bad", "stations", List.of(Map.of("kind", "consult", "departmentId", UUID.randomUUID().toString())))), Map.class);
        assertThat(noDept.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> half = exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "code", "bad2", "name", "Bad", "stations", List.of(Map.of("kind", "consult", "departmentId", c.labDept().toString(), "medianSeconds", 300)))), Map.class);
        assertThat(half.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // re-saving a code is a new version
        ResponseEntity<Map> v2 = exchange("/v1/journey-templates", HttpMethod.POST, authedJsonBody(c.token(), Map.of(
                "code", "lab-before-consult", "name", "Lab before consult v2", "stations", List.of(Map.of("kind", "collection", "departmentId", c.labDept().toString())))), Map.class);
        assertThat(v2.getBody().get("version")).isEqualTo(2);
    }
}
