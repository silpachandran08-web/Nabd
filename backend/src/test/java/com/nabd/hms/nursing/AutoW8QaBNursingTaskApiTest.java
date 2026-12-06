package com.nabd.hms.nursing;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B (wave 8) CLN-017: concurrency, state machine, validation (never 5xx), PHI-free events/audit, tenants, paging. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW8QaBNursingTaskApiTest extends ApiTestBase {

    @Autowired NursingTaskService service;

    private static final String SECRET_TITLE = "Zq-secret-dressing-title";
    private static final String SECRET_DETAILS = "Zq-secret-details-text";
    private static final String SECRET_NOTE = "Zq-secret-completion-note";
    private static final String SECRET_REASON = "Zq-secret-decline-reason";
    private static final String PATIENT_NAME = "Zqpatient Qabname";

    private record Clinic(SeededTenant t, SeededStaff doctor, String doctorToken, SeededStaff anita, String anitaToken, SeededStaff bela, String belaToken,
                          String wardToken, String receptionToken, UUID patient, UUID nurseRole) {}

    private int seq = 0;

    private Clinic clinic() {
        String tag = "w8qb" + System.nanoTime();
        String phone = "+9196" + String.format("%07d", System.nanoTime() % 10_000_000);
        SeededTenant t = seedTenant();
        UUID doctorRole = seedRole(t.id(), "Doctor", false, new ModuleGrant("nursing", true, true, false, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false));
        UUID nurseRole = seedRole(t.id(), "Nurse", false, new ModuleGrant("nursing", true, true, true, false, false, false, false));
        UUID wardRole = seedRole(t.id(), "Ward Nurse", false, new ModuleGrant("nursing", true, true, true, false, false, false, false));
        UUID recRole = seedRole(t.id(), "Receptionist", false, new ModuleGrant("queue", true, true, true, false, false, false, false));
        SeededStaff doctor = seedStaff(t, doctorRole, "d@" + tag + ".test", phone + "1", false);
        SeededStaff anita = seedStaff(t, nurseRole, "a@" + tag + ".test", phone + "2", false);
        SeededStaff bela = seedStaff(t, nurseRole, "b@" + tag + ".test", phone + "3", false);
        SeededStaff ward = seedStaff(t, wardRole, "w@" + tag + ".test", phone + "4", false);
        SeededStaff rec = seedStaff(t, recRole, "r@" + tag + ".test", phone + "5", false);
        UUID patient = inTenantTx(t.id(), () -> jdbc.queryForObject(
                "INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,'+919000001718','1990-01-01','other') RETURNING id", UUID.class, t.id(), PATIENT_NAME));
        return new Clinic(t, doctor, loginAndGetAccessToken(doctor), anita, loginAndGetAccessToken(anita), bela, loginAndGetAccessToken(bela),
                loginAndGetAccessToken(ward), loginAndGetAccessToken(rec), patient, nurseRole);
    }

    private ResponseEntity<Map> post(String token, String path, Object body) {
        return exchange(path, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> raw(String token, String path, HttpMethod m, String json) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange(path, m, new HttpEntity<>(json, h), Map.class);
    }

    private Map<String, Object> body(Clinic c, Instant due) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("patientId", c.patient());
        m.put("assignee", Map.of("role", "Nurse"));
        m.put("title", SECRET_TITLE);
        m.put("details", SECRET_DETAILS);
        m.put("dueAt", due.toString());
        return m;
    }

    private UUID create(Clinic c, Instant due) {
        ResponseEntity<Map> r = post(c.doctorToken(), "/v1/nursing/tasks", body(c, due));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("taskId"));
    }

    private ResponseEntity<Map> act(String token, UUID id, String verb, Object body) {
        return post(token, "/v1/nursing/tasks/" + id + "/" + verb, body);
    }

    private int count(Clinic c, String sql, Object... args) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    private Instant soon() {
        return Instant.now().plus(10 + seq++, ChronoUnit.MINUTES);
    }

    @Test
    void n01_sixNursesAcknowledgeAtOnce_exactlyOneWins() throws Exception {
        Clinic c = clinic();
        List<String> tokens = new ArrayList<>(List.of(c.anitaToken(), c.belaToken()));
        for (int i = 0; i < 4; i++) {
            tokens.add(loginAndGetAccessToken(seedStaff(c.t(), c.nurseRole(), "x" + i + System.nanoTime() + "@q.test", "+9195" + String.format("%07d", System.nanoTime() % 10_000_000) + i, false)));
        }
        UUID id = create(c, soon());
        var pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Integer>> calls = tokens.stream().map(t -> (Callable<Integer>) () -> act(t, id, "acknowledge", Map.of()).getStatusCode().value()).toList();
            List<Integer> out = new ArrayList<>();
            for (var f : pool.invokeAll(calls)) out.add(f.get());
            assertThat(out.stream().filter(s -> s == 200).count()).as("%s", out).isEqualTo(1);
            assertThat(out.stream().filter(s -> s == 409).count()).as("%s", out).isEqualTo(5);
        } finally {
            pool.shutdown();
        }
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'nursing.task_acknowledged'")).isEqualTo(1);
    }

    @Test
    void n02_concurrentEscalationRunsEscalateOnce() throws Exception {
        Clinic c = clinic();
        Instant due = Instant.now().plus(10, ChronoUnit.MINUTES);
        create(c, due);
        Instant at = due.plus(20, ChronoUnit.MINUTES);
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> calls = List.of(() -> service.escalateOverdue(c.t().id(), at), () -> service.escalateOverdue(c.t().id(), at));
            int total = 0;
            for (var f : pool.invokeAll(calls)) total += f.get();
            assertThat(total).isEqualTo(1);
        } finally {
            pool.shutdown();
        }
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'nursing.task.escalated.v1'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'nursing.task_escalated'")).isEqualTo(1);
    }

    @Test
    void n03_taskAddressedToOneNurse_othersAreRefused() {
        Clinic c = clinic();
        Map<String, Object> b = body(c, soon());
        b.put("assignee", Map.of("staffId", c.anita().id()));
        UUID id = UUID.fromString((String) post(c.doctorToken(), "/v1/nursing/tasks", b).getBody().get("taskId"));
        for (String verb : List.of("acknowledge", "complete", "decline")) {
            ResponseEntity<Map> r = act(c.belaToken(), id, verb, verb.equals("decline") ? Map.of("reason", "no") : Map.of());
            // complete on a task nobody acknowledged is a state error (409); ack/decline by a nurse it is not addressed to is 403
            assertThat(r.getStatusCode().value()).as(verb).isEqualTo(verb.equals("complete") ? 409 : 403);
        }
        assertThat(act(c.anitaToken(), id, "acknowledge", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void n04_nurseOfAnotherRoleCannotTakeARoleTask() {
        Clinic c = clinic();
        UUID id = create(c, soon());
        assertThat(act(c.wardToken(), id, "acknowledge", Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(act(c.wardToken(), id, "decline", Map.of("reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count(c, "SELECT count(*) FROM nursing_tasks WHERE status = 'open'")).isEqualTo(1);
    }

    @Test
    void n05_stateMachine_neverFiveHundred() {
        Clinic c = clinic();
        UUID id = create(c, soon());
        assertThat(act(c.anitaToken(), id, "complete", Map.of("note", "x")).getStatusCode().value()).as("complete before ack").isEqualTo(409);
        assertThat(act(c.anitaToken(), id, "acknowledge", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(act(c.anitaToken(), id, "acknowledge", Map.of()).getStatusCode().value()).as("ack twice by owner").isIn(200, 409);
        assertThat(act(c.anitaToken(), id, "complete", Map.of("note", SECRET_NOTE)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(act(c.anitaToken(), id, "complete", Map.of("note", "again")).getStatusCode().value()).as("complete twice").isEqualTo(409);
        assertThat(act(c.anitaToken(), id, "decline", Map.of("reason", "late")).getStatusCode().value()).as("decline after done").isEqualTo(409);
        assertThat(act(c.belaToken(), id, "decline", Map.of("reason", "late")).getStatusCode().value()).as("decline done task by other").isIn(403, 409);
        UUID d = create(c, soon());
        assertThat(act(c.belaToken(), d, "decline", Map.of("reason", SECRET_REASON)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(act(c.anitaToken(), d, "acknowledge", Map.of()).getStatusCode().value()).as("ack declined").isEqualTo(409);
        assertThat(act(c.anitaToken(), UUID.randomUUID(), "acknowledge", Map.of()).getStatusCode().value()).isEqualTo(404);
        assertThat(raw(c.anitaToken(), "/v1/nursing/tasks/not-a-uuid/acknowledge", HttpMethod.POST, "{}").getStatusCode().is4xxClientError()).isTrue();
        // nothing changed on the done / declined rows
        assertThat(count(c, "SELECT count(*) FROM nursing_tasks WHERE status = 'done'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM nursing_tasks WHERE status = 'declined'")).isEqualTo(1);
    }

    @Test
    void n06_validationNeverFiveHundred() {
        Clinic c = clinic();
        String due = Instant.now().plus(1, ChronoUnit.HOURS).toString();
        String pid = c.patient().toString();
        String base = "\"patientId\":\"" + pid + "\",\"assignee\":{\"role\":\"Nurse\"},\"dueAt\":\"" + due + "\"";
        List<String> bad = List.of(
                "{" + base + ",\"title\":\"" + "x".repeat(121) + "\"}",
                "{" + base + ",\"title\":\"   \"}",
                "{" + base + ",\"title\":\"ok\",\"details\":\"" + "d".repeat(1001) + "\"}",
                "{\"patientId\":\"" + pid + "\",\"assignee\":{\"role\":\"Nurse\"},\"dueAt\":\"tomorrow\",\"title\":\"ok\"}",
                "{\"patientId\":\"not-a-uuid\",\"assignee\":{\"role\":\"Nurse\"},\"dueAt\":\"" + due + "\",\"title\":\"ok\"}",
                "{" + base + ",\"title\":\"ok\",\"queueEntryId\":\"" + UUID.randomUUID() + "\"}",
                "{\"patientId\":\"" + pid + "\",\"assignee\":{\"staffId\":\"" + UUID.randomUUID() + "\"},\"dueAt\":\"" + due + "\",\"title\":\"ok\"}",
                "{\"patientId\":\"" + pid + "\",\"assignee\":{},\"dueAt\":\"" + due + "\",\"title\":\"ok\"}",
                "{\"patientId\":\"" + pid + "\",\"assignee\":{\"role\":\"" + "R".repeat(5000) + "\"},\"dueAt\":\"" + due + "\",\"title\":\"ok\"}",
                "{}", "null", "[]", "not json", "");
        for (String b : bad) {
            ResponseEntity<Map> r = raw(c.doctorToken(), "/v1/nursing/tasks", HttpMethod.POST, b);
            assertThat(r.getStatusCode().value()).as("create %s", b.length() > 80 ? b.substring(0, 80) : b).isBetween(400, 499);
        }
        UUID id = create(c, soon());
        for (String b : List.of("{\"note\":\"" + "n".repeat(1001) + "\"}", "not json", "[]")) {
            act(c.anitaToken(), id, "acknowledge", Map.of());
            assertThat(raw(c.anitaToken(), "/v1/nursing/tasks/" + id + "/complete", HttpMethod.POST, b).getStatusCode().value()).as("complete").isBetween(400, 499);
        }
        for (String b : List.of("{\"reason\":\"" + "r".repeat(501) + "\"}", "{}", "", "null", "not json")) {
            assertThat(raw(c.anitaToken(), "/v1/nursing/tasks/" + id + "/decline", HttpMethod.POST, b).getStatusCode().value()).as("decline %s", b).isBetween(400, 499);
        }
        for (String q : List.of("view=bogus", "status=bogus", "cursor=%%%", "cursor=AAAA", "cursor=" + "A".repeat(5000), "limit=-5", "limit=99999", "limit=abc", "queueEntryId=nope", "view=role&status=all&limit=0")) {
            int s = exchange("/v1/nursing/tasks?" + q, HttpMethod.GET, authed(c.anitaToken()), Map.class).getStatusCode().value();
            assertThat(s).as("list ?%s", q).isLessThan(500);
        }
    }

    @Test
    void n07_eventsAndAuditCarryNoPhi() {
        Clinic c = clinic();
        Instant due = Instant.now().plus(10, ChronoUnit.MINUTES);
        UUID a = create(c, due);
        UUID b = create(c, due);
        UUID d = create(c, due);
        act(c.anitaToken(), a, "acknowledge", Map.of());
        act(c.anitaToken(), a, "complete", Map.of("note", SECRET_NOTE));
        act(c.belaToken(), b, "decline", Map.of("reason", SECRET_REASON));
        service.escalateOverdue(c.t().id(), due.plus(1, ChronoUnit.HOURS));
        List<String> blobs = inTenantTx(c.t().id(), () -> {
            List<String> l = new ArrayList<>(jdbc.queryForList("SELECT to_jsonb(o)::text FROM outbox_events o WHERE event_type LIKE 'nursing.task%'", String.class));
            l.addAll(jdbc.queryForList("SELECT to_jsonb(x)::text FROM audit_log x WHERE action LIKE 'nursing.task%'", String.class));
            return l;
        });
        assertThat(blobs).hasSizeGreaterThanOrEqualTo(8);
        for (String s : blobs) {
            assertThat(s).doesNotContain(SECRET_TITLE).doesNotContain(SECRET_DETAILS).doesNotContain(SECRET_NOTE).doesNotContain(SECRET_REASON)
                    .doesNotContain("Zqpatient").doesNotContain("9000001718");
        }
        assertThat(d).isNotNull();
    }

    @Test
    void n08_permissions() {
        Clinic c = clinic();
        UUID id = create(c, soon());
        for (String verb : List.of("acknowledge", "complete", "decline")) {
            assertThat(act(c.doctorToken(), id, verb, Map.of("reason", "x")).getStatusCode()).as("doctor " + verb).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(act(c.receptionToken(), id, verb, Map.of("reason", "x")).getStatusCode()).as("reception " + verb).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(post(c.receptionToken(), "/v1/nursing/tasks", body(c, soon())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/nursing/tasks", HttpMethod.GET, authed(c.receptionToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(raw(null, "/v1/nursing/tasks", HttpMethod.GET, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(raw(null, "/v1/nursing/tasks", HttpMethod.POST, "{}").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(raw("garbage.token.value", "/v1/nursing/tasks/" + id + "/acknowledge", HttpMethod.POST, "{}").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void n09_crossTenant() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID id = create(a, soon());
        act(a.anitaToken(), id, "acknowledge", Map.of());
        assertThat(post(b.doctorToken(), "/v1/nursing/tasks", body(a, soon())).getStatusCode()).as("patient of another clinic").isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, Object> staffFromA = body(b, soon());
        staffFromA.put("assignee", Map.of("staffId", a.anita().id()));
        assertThat(post(b.doctorToken(), "/v1/nursing/tasks", staffFromA).getStatusCode().value()).as("assignee of another clinic").isEqualTo(400);
        for (String verb : List.of("complete", "decline", "acknowledge")) {
            assertThat(act(b.anitaToken(), id, verb, Map.of("reason", "x")).getStatusCode()).as(verb).isEqualTo(HttpStatus.NOT_FOUND);
        }
        for (String view : List.of("mine", "role", "created")) {
            Map<String, Object> r = exchange("/v1/nursing/tasks?status=all&view=" + view, HttpMethod.GET, authed(b.anitaToken()), Map.class).getBody();
            assertThat((List) r.get("items")).as(view).isEmpty();
        }
        assertThat(count(a, "SELECT count(*) FROM nursing_tasks WHERE status = 'acknowledged'")).isEqualTo(1);
    }

    @Test
    void n10_escalationOnlyForOpenTasksAndOnlyOnce() {
        Clinic c = clinic();
        Instant due = Instant.now().plus(10, ChronoUnit.MINUTES);
        UUID acked = create(c, due), done = create(c, due), declined = create(c, due), open = create(c, due.minus(3, ChronoUnit.DAYS));
        act(c.anitaToken(), acked, "acknowledge", Map.of());
        act(c.anitaToken(), done, "acknowledge", Map.of());
        act(c.anitaToken(), done, "complete", Map.of());
        act(c.belaToken(), declined, "decline", Map.of("reason", "x"));
        Instant at = due.plus(1, ChronoUnit.DAYS);
        assertThat(service.escalateOverdue(c.t().id(), at)).isEqualTo(1);
        assertThat(service.escalateOverdue(c.t().id(), at.plus(1, ChronoUnit.DAYS))).isZero();
        assertThat(count(c, "SELECT count(*) FROM nursing_tasks WHERE escalated_at IS NOT NULL AND id = ?", open)).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'nursing.task.escalated.v1'")).isEqualTo(1);
        // an escalated task can still be acknowledged and is not escalated again afterwards
        assertThat(act(c.belaToken(), open, "acknowledge", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(service.escalateOverdue(c.t().id(), at.plus(2, ChronoUnit.DAYS))).isZero();
    }

    @Test
    void n11_pagingWalksEveryTaskOnce() {
        Clinic c = clinic();
        Set<String> made = new HashSet<>();
        Instant base = Instant.now().plus(1, ChronoUnit.HOURS);
        for (int i = 0; i < 5; i++) made.add(create(c, base.plus(i, ChronoUnit.MINUTES)).toString());
        Set<String> seen = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            Map<String, Object> r = exchange("/v1/nursing/tasks?view=role&limit=2" + (cursor == null ? "" : "&cursor=" + cursor), HttpMethod.GET, authed(c.anitaToken()), Map.class).getBody();
            for (Map<String, Object> m : (List<Map<String, Object>>) r.get("items")) assertThat(seen.add((String) m.get("id"))).as("duplicate %s", m.get("id")).isTrue();
            cursor = (String) r.get("nextCursor");
            assertThat(++pages).isLessThan(10);
        } while (cursor != null);
        assertThat(seen).isEqualTo(made);
    }

    @Test
    void n12_oneAuditRowPerAction() {
        Clinic c = clinic();
        UUID a = create(c, soon()), b = create(c, soon());
        act(c.anitaToken(), a, "acknowledge", Map.of());
        act(c.anitaToken(), a, "complete", Map.of("note", "ok"));
        act(c.belaToken(), b, "decline", Map.of("reason", "no kit"));
        for (String act : List.of("nursing.task_created", "nursing.task_acknowledged", "nursing.task_completed", "nursing.task_declined")) {
            assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = ?", act)).as(act).isEqualTo(act.endsWith("created") ? 2 : 1);
        }
    }
}
