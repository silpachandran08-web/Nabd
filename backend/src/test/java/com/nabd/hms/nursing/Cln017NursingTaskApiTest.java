package com.nabd.hms.nursing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-017: create, acknowledge (one winner), complete, decline, escalation with an injected clock, the worklist views, permissions and tenants. */
class Cln017NursingTaskApiTest extends ApiTestBase {

    @Autowired NursingTaskService service;

    private record Clinic(SeededTenant tenant, String doctorToken, SeededStaff doctor, SeededStaff anita, String anitaToken, SeededStaff bela, String belaToken,
                          SeededStaff charge, String chargeToken, String receptionToken, UUID patient) {}

    private Clinic clinic(String tag) {
        String phone = "+91980" + String.format("%04d", Math.abs(tag.hashCode()) % 10000) + "00";
        SeededTenant t = seedTenant();
        UUID doctorRole = seedRole(t.id(), "Doctor", false, new ModuleGrant("nursing", true, true, false, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false));
        UUID nurseRole = seedRole(t.id(), "Nurse", false, new ModuleGrant("nursing", true, true, true, false, false, false, false));
        UUID recRole = seedRole(t.id(), "Receptionist", false, new ModuleGrant("queue", true, true, true, false, false, false, false));
        SeededStaff doctor = seedStaff(t, doctorRole, "d@" + tag + ".test", phone + "1", false);
        SeededStaff anita = seedStaff(t, nurseRole, "a@" + tag + ".test", phone + "2", false);
        SeededStaff bela = seedStaff(t, nurseRole, "b@" + tag + ".test", phone + "3", false);
        SeededStaff charge = seedStaff(t, nurseRole, "c@" + tag + ".test", phone + "4", false);
        SeededStaff rec = seedStaff(t, recRole, "r@" + tag + ".test", phone + "5", false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_charge_nurse = true WHERE id = ?", charge.id()));
        UUID patient = inTenantTx(t.id(), () -> jdbc.queryForObject(
                "INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,'+919000001717','1990-01-01','other') RETURNING id", UUID.class, t.id(), "Task Patient"));
        return new Clinic(t, loginAndGetAccessToken(doctor), doctor, anita, loginAndGetAccessToken(anita), bela, loginAndGetAccessToken(bela), charge,
                loginAndGetAccessToken(charge), loginAndGetAccessToken(rec), patient);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> post(String token, String path, Object body) {
        return exchange(path, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private UUID create(Clinic c, Instant due) {
        ResponseEntity<Map> r = post(c.doctorToken(), "/v1/nursing/tasks", Map.of("patientId", c.patient(), "assignee", Map.of("role", "Nurse"), "title", "Dressing change, bed 2", "dueAt", due.toString()));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("taskId"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(String token, String query) {
        ResponseEntity<Map> r = exchange("/v1/nursing/tasks?" + query, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private ResponseEntity<Map> ack(String token, UUID id) {
        return post(token, "/v1/nursing/tasks/" + id + "/acknowledge", Map.of());
    }

    // criterion 1: created for the role, every nurse of the role sees it, with an event and an audit row
    @Test
    void t01_roleTaskReachesAllNurses() {
        Clinic c = clinic("c17a");
        UUID id = create(c, Instant.now().plus(10, ChronoUnit.MINUTES));
        for (String token : List.of(c.anitaToken(), c.belaToken())) {
            assertThat(list(token, "view=role")).extracting(m -> m.get("id")).contains(id.toString());
        }
        assertThat(list(c.doctorToken(), "view=created")).hasSize(1);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'nursing.task.created.v1'", Integer.class))).isEqualTo(1);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'nursing.task_created'", Integer.class))).isEqualTo(1);
    }

    // criterion 2: acknowledged by Anita; others see who has it; only she completes
    @Test
    void t02_acknowledgeShowsWhoAndOnlyTheAcknowledgerCompletes() {
        Clinic c = clinic("c17b");
        UUID id = create(c, Instant.now().plus(10, ChronoUnit.MINUTES));
        assertThat(ack(c.anitaToken(), id).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> seen = list(c.belaToken(), "view=role").get(0);
        assertThat(seen).containsEntry("status", "acknowledged").containsEntry("acknowledgedByName", inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT name FROM staff WHERE id = ?", String.class, c.anita().id())));
        ResponseEntity<Map> other = post(c.belaToken(), "/v1/nursing/tasks/" + id + "/complete", Map.of("note", "x"));
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(other.getBody().toString()).contains("NOT_ASSIGNEE");
        assertThat(ack(c.belaToken(), id).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> done = post(c.anitaToken(), "/v1/nursing/tasks/" + id + "/complete", Map.of("note", "Done, patient comfortable"));
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody()).containsEntry("status", "done");
        // criterion 5 data: the visit's task and its completion note are readable by status
        assertThat(list(c.doctorToken(), "view=created&status=done").get(0)).containsEntry("completionNote", "Done, patient comfortable");
    }

    // NFR: two nurses acknowledge at once -> exactly one 200, one 409
    @Test
    void t03_concurrentAcknowledgeHasOneWinner() throws Exception {
        Clinic c = clinic("c17c");
        UUID id = create(c, Instant.now().plus(10, ChronoUnit.MINUTES));
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<HttpStatus>> calls = List.of(() -> (HttpStatus) ack(c.anitaToken(), id).getStatusCode(), () -> (HttpStatus) ack(c.belaToken(), id).getStatusCode());
            List<HttpStatus> out = pool.invokeAll(calls).stream().map(f -> { try { return f.get(); } catch (Exception e) { throw new IllegalStateException(e); } }).toList();
            assertThat(out).containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
        } finally {
            pool.shutdown();
        }
    }

    // criterion 3: escalation with an injected clock; once; the charge nurse sees it; acknowledged tasks are never escalated
    @Test
    void t04_overdueUnacknowledgedTaskEscalatesOnce() {
        Clinic c = clinic("c17d");
        Instant due = Instant.now().plus(10, ChronoUnit.MINUTES);
        UUID late = create(c, due);
        UUID taken = create(c, due);
        ack(c.anitaToken(), taken);
        assertThat(service.escalateOverdue(c.tenant().id(), due.plus(14, ChronoUnit.MINUTES))).isZero(); // inside the 15 minute delay
        assertThat(service.escalateOverdue(c.tenant().id(), due.plus(16, ChronoUnit.MINUTES))).isEqualTo(1);
        assertThat(service.escalateOverdue(c.tenant().id(), due.plus(30, ChronoUnit.MINUTES))).isZero();
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'nursing.task.escalated.v1'", Integer.class))).isEqualTo(1);
        assertThat(list(c.chargeToken(), "view=role")).extracting(m -> m.get("id")).contains(late.toString());
        assertThat(list(c.chargeToken(), "view=role").stream().filter(m -> m.get("id").equals(late.toString())).findFirst().orElseThrow()).containsEntry("escalated", true);
        assertThat(inTenantTx(c.tenant().id(), () -> jdbc.queryForObject("SELECT escalated_at IS NULL FROM nursing_tasks WHERE id = ?", Boolean.class, taken))).isTrue();
    }

    // criterion 4: a decline with a reason shows on the doctor's list
    @Test
    void t05_declineReachesTheDoctor() {
        Clinic c = clinic("c17e");
        UUID id = create(c, Instant.now().plus(10, ChronoUnit.MINUTES));
        assertThat(post(c.belaToken(), "/v1/nursing/tasks/" + id + "/decline", Map.of("reason", " ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.belaToken(), "/v1/nursing/tasks/" + id + "/decline", Map.of("reason", "No dressing kit on this floor")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list(c.doctorToken(), "view=created&status=declined").get(0)).containsEntry("declineReason", "No dressing kit on this floor");
    }

    // permissions and validation
    @Test
    void t06_permissionsAndValidation() {
        Clinic c = clinic("c17f");
        Map<String, Object> body = Map.of("patientId", c.patient(), "assignee", Map.of("role", "Nurse"), "title", "x", "dueAt", Instant.now().toString());
        assertThat(post(c.receptionToken(), "/v1/nursing/tasks", body).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/nursing/tasks", HttpMethod.GET, authed(c.receptionToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID id = create(c, Instant.now().plus(10, ChronoUnit.MINUTES));
        assertThat(ack(c.doctorToken(), id).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN); // the doctor has no nursing:edit
        assertThat(post(c.doctorToken(), "/v1/nursing/tasks", Map.of("patientId", c.patient(), "title", "x", "dueAt", Instant.now().toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.doctorToken(), "/v1/nursing/tasks", Map.of("patientId", UUID.randomUUID(), "assignee", Map.of("role", "Nurse"), "title", "x", "dueAt", Instant.now().toString())).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(c.doctorToken(), "/v1/nursing/tasks", Map.of("patientId", c.patient(), "assignee", Map.of("role", "Receptionist"), "title", "x", "dueAt", Instant.now().toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // tenant isolation: another clinic's nurse sees nothing and cannot touch the task; RLS hides the row
    @Test
    void t07_otherTenantCannotSeeOrActOnTasks() {
        Clinic a = clinic("c17g");
        Clinic b = clinic("c17h");
        UUID id = create(a, Instant.now().plus(10, ChronoUnit.MINUTES));
        assertThat(list(b.anitaToken(), "view=role")).isEmpty();
        assertThat(ack(b.anitaToken(), id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inTenantTx(b.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM nursing_tasks", Integer.class))).isZero();
        assertThat(service.escalateOverdue(b.tenant().id(), Instant.now().plus(1, ChronoUnit.DAYS))).isZero();
    }
}
