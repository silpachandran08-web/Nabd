package com.nabd.hms.engagement;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A wave 14: independent black-box checks of COM-055 (callback list, call outcomes, recall results). See reports/auto-w14-qa-a.md A055-*. */
@SuppressWarnings({"unchecked", "rawtypes"})
@ExtendWith(OutputCaptureExtension.class)
class W14QaA055Test extends ApiTestBase {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final AtomicInteger SEQ = new AtomicInteger(55_000_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Clinic(SeededTenant t, UUID doctor, String token, String viewOnly, String noQueue, String noReports) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9195" + SEQ.incrementAndGet();
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = 'Asia/Kolkata' WHERE id = ?", t.id());
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "q55o" + SEQ.incrementAndGet() + "@q.com", phone(), false);
        // reception: queue view+edit, no reports
        UUID recRole = seedRole(t.id(), "Reception", false, new ModuleGrant("queue", true, true, true, false, false, false, false), new ModuleGrant("patients", true, true, true, false, false, false, false));
        UUID viewRole = seedRole(t.id(), "QueueView", false, new ModuleGrant("queue", true, false, false, false, false, false, false));
        UUID nothing = seedRole(t.id(), "Nurse", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        String rec = loginAndGetAccessToken(seedStaff(t, recRole, "q55r" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String view = loginAndGetAccessToken(seedStaff(t, viewRole, "q55v" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        String none = loginAndGetAccessToken(seedStaff(t, nothing, "q55n" + SEQ.incrementAndGet() + "@q.com", phone(), false));
        return new Clinic(t, owner.id(), loginAndGetAccessToken(owner), view, none, rec);
    }

    private UUID patient(Clinic c, String name, String phone) {
        return inTenantTx(c.id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, c.id(), name, phone));
    }

    private UUID patient(Clinic c) {
        return patient(c, "Qa Patient " + SEQ.incrementAndGet(), phone());
    }

    private UUID recall(Clinic c, UUID patient, String status, LocalDate due, UUID doctor, UUID rule) {
        return inTenantTx(c.id(), () -> jdbc.queryForObject("INSERT INTO recall_orders (tenant_id, patient_id, doctor_id, rule_id, source, due_date, status, booked_appointment_id) VALUES (?,?,?,?,'consult',?,?,?) RETURNING id",
                UUID.class, c.id(), patient, doctor, rule, due, status, "booked".equals(status) ? UUID.randomUUID() : null));
    }

    private UUID recall(Clinic c, UUID patient, String status, int daysAgo) {
        return recall(c, patient, status, LocalDate.now(IST).minusDays(daysAgo), c.doctor(), null);
    }

    private UUID appt(Clinic c, UUID patient, Instant start, String status) {
        return inTenantTx(c.id(), () -> jdbc.queryForObject("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status, is_follow_up) VALUES (?,?,?,?,?,?,false) RETURNING id",
                UUID.class, c.id(), patient, c.doctor(), Timestamp.from(start), Timestamp.from(start.plusSeconds(1800)), status));
    }

    private ResponseEntity<Map> list(String token, String query) {
        return exchange("/v1/recalls/callbacks" + query, HttpMethod.GET, authed(token), Map.class);
    }

    private ResponseEntity<Map> log(String token, UUID recall, Map<String, ?> body) {
        return exchange("/v1/recalls/" + recall + "/call-outcomes", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    // ---- A055-01 / 12 ----
    @Test
    void a01_listHasRecallsOnlyInCallbackSortedAndFilteredByDoctor_a12_emptyState() {
        Clinic c = clinic();
        assertThat(list(c.token(), "").getBody()).containsEntry("items", List.of()).containsEntry("nextCursor", null);
        UUID other = seedStaff(c.t(), seedRole(c.id(), "Doc2", false, fullGrant("queue")), "q55d" + SEQ.incrementAndGet() + "@q.com", phone(), false).id();
        UUID r1 = recall(c, patient(c), "callback", 9);
        UUID r2 = recall(c, patient(c), "callback", 30);
        UUID r3 = recall(c, patient(c), "callback", LocalDate.now(IST).minusDays(2), other, null);
        recall(c, patient(c), "pending", 40);
        recall(c, patient(c), "booked", 40);
        recall(c, patient(c), "messaged", 40);
        List<Map> items = (List<Map>) list(c.token(), "").getBody().get("items");
        assertThat(items).extracting(m -> m.get("recallId")).containsExactly(r2.toString(), r1.toString(), r3.toString());
        assertThat(items.get(0)).containsKeys("patient", "doctor", "dueDate", "attempts", "daysOverdue", "reasonLabel", "messagesSent");
        List<Map> mine = (List<Map>) list(c.token(), "?doctorId=" + other).getBody().get("items");
        assertThat(mine).extracting(m -> m.get("recallId")).containsExactly(r3.toString());
    }

    // ---- A055-02 ----
    @Test
    void a02_pagingGivesFiftyThenTheRestWithoutOverlap_badCursorIs400() {
        Clinic c = clinic();
        UUID p = patient(c);
        for (int i = 0; i < 55; i++) {
            recall(c, p, "callback", i + 1);
            // one open order per patient is not enforced for status callback in these seeds; if it is, the insert above fails loudly
        }
        Map first = list(c.token(), "").getBody();
        List<Map> a = (List<Map>) first.get("items");
        assertThat(a).hasSize(50);
        assertThat(first.get("nextCursor")).isNotNull();
        Map second = list(c.token(), "?cursor=" + first.get("nextCursor")).getBody();
        List<Map> b = (List<Map>) second.get("items");
        assertThat(b).hasSize(5);
        assertThat(second.get("nextCursor")).isNull();
        List<Object> ids = new ArrayList<>();
        a.forEach(m -> ids.add(m.get("recallId")));
        b.forEach(m -> ids.add(m.get("recallId")));
        assertThat(ids).doesNotHaveDuplicates();
        assertThat(list(c.token(), "?cursor=abc").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(((List) list(c.token(), "?cursor=-5").getBody().get("items"))).hasSize(50);
        assertThat(((List) list(c.token(), "?cursor=9999").getBody().get("items"))).isEmpty();
    }

    // ---- A055-03 ----
    @Test
    void a03_bookedNeedsTheRightAppointment_andIsAudited() {
        Clinic c = clinic();
        UUID p = patient(c);
        UUID other = patient(c);
        UUID r = recall(c, p, "callback", 4);
        assertThat(log(c.token(), r, Map.of("outcome", "booked")).getStatusCode().value()).isEqualTo(422);
        UUID cancelled = appt(c, p, Instant.now().plus(2, ChronoUnit.DAYS), "cancelled");
        assertThat(log(c.token(), r, Map.of("outcome", "booked", "appointmentId", cancelled.toString())).getStatusCode().value()).as("cancelled appointment").isEqualTo(422);
        UUID theirs = appt(c, other, Instant.now().plus(2, ChronoUnit.DAYS), "scheduled");
        assertThat(log(c.token(), r, Map.of("outcome", "booked", "appointmentId", theirs.toString())).getStatusCode().value()).isEqualTo(422);
        assertThat(log(c.token(), r, Map.of("outcome", "booked", "appointmentId", UUID.randomUUID().toString())).getStatusCode().value()).isEqualTo(422);
        assertThat(su.queryForObject("SELECT status FROM recall_orders WHERE id = ?", String.class, r)).as("failed attempts change nothing").isEqualTo("callback");
        assertThat(su.queryForObject("SELECT count(*) FROM recall_call_outcomes WHERE recall_id = ?", Integer.class, r)).isZero();
        UUID mine = appt(c, p, Instant.now().plus(3, ChronoUnit.DAYS), "scheduled");
        ResponseEntity<Map> ok = log(c.token(), r, Map.of("outcome", "booked", "appointmentId", mine.toString()));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(ok.getBody()).containsEntry("status", "booked");
        assertThat(su.queryForObject("SELECT booked_appointment_id FROM recall_orders WHERE id = ?", UUID.class, r)).isEqualTo(mine);
        Map<String, Object> audit = su.queryForMap("SELECT action, actor_id, after::text AS after FROM audit_log WHERE tenant_id = ? AND entity_id = ? AND action = 'recall_order.call_logged'", c.id(), r);
        assertThat(audit.get("after").toString()).contains("booked").contains(mine.toString());
        assertThat(audit.get("after").toString()).doesNotContain("Qa Patient").doesNotContain("+9195");
    }

    // ---- A055-04 ----
    @Test
    void a04_noAnswerTwiceWrongNumberAndSnooze() {
        Clinic c = clinic();
        UUID r = recall(c, patient(c), "callback", 6);
        assertThat(log(c.token(), r, Map.of("outcome", "no_answer")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(log(c.token(), r, Map.of("outcome", "no_answer")).getBody()).containsEntry("attempts", 2).containsEntry("status", "callback");
        Map item = ((List<Map>) list(c.token(), "").getBody().get("items")).get(0);
        assertThat(item).containsEntry("attempts", 2).containsEntry("lastOutcome", "no_answer");
        assertThat(item.get("tryAgainDate")).isNotNull();
        assertThat(log(c.token(), r, Map.of("outcome", "wrong_number")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map after = ((List<Map>) list(c.token(), "").getBody().get("items")).get(0);
        assertThat(after).containsEntry("attempts", 3).containsEntry("lastOutcome", "wrong_number");
        assertThat(log(c.token(), r, Map.of("outcome", "snoozed", "snoozeDays", 7)).getBody()).containsEntry("tryAgainDate", LocalDate.now(IST).plusDays(7).toString());
        assertThat((List) list(c.token(), "").getBody().get("items")).isEmpty();
    }

    // ---- A055-05 ----
    @Test
    void a05_declinedClosesAndEveryLaterCallIsAConflict_concurrentBookedWinsOnce() throws Exception {
        Clinic c = clinic();
        UUID p = patient(c);
        UUID d = recall(c, p, "callback", 3);
        assertThat(log(c.token(), d, Map.of("outcome", "declined")).getBody()).containsEntry("status", "cancelled");
        for (String o : List.of("declined", "no_answer", "booked", "closed")) {
            ResponseEntity<Map> again = log(c.token(), d, Map.of("outcome", o));
            assertThat(again.getStatusCode()).as(o).isEqualTo(HttpStatus.CONFLICT);
            assertThat(again.getBody()).containsEntry("code", "RECALL_CLOSED");
        }
        assertThat(su.queryForObject("SELECT count(*) FROM recall_call_outcomes WHERE recall_id = ?", Integer.class, d)).isEqualTo(1);

        UUID r = recall(c, p, "callback", 5);
        appt(c, p, Instant.now().plus(2, ChronoUnit.DAYS), "scheduled");
        var pool = Executors.newFixedThreadPool(2);
        Callable<Integer> call = () -> log(c.token(), r, Map.of("outcome", "booked")).getStatusCode().value();
        Future<Integer> f1 = pool.submit(call), f2 = pool.submit(call);
        List<Integer> codes = List.of(f1.get(), f2.get());
        pool.shutdown();
        assertThat(codes).containsExactlyInAnyOrder(201, 409);
        assertThat(su.queryForObject("SELECT count(*) FROM recall_call_outcomes WHERE recall_id = ?", Integer.class, r)).isEqualTo(1);
    }

    // ---- A055-06 ----
    @Test
    void a06_boundaries() {
        Clinic c = clinic();
        UUID r = recall(c, patient(c), "callback", 2);
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("outcome", "no_answer", "snoozeDays", 0), Map.of("outcome", "no_answer", "snoozeDays", 91),
                Map.of("outcome", "no_answer", "snoozeDays", -1), Map.of("outcome", "called"), Map.of("outcome", "BOOKED"), Map.of())) {
            assertThat(log(c.token(), r, bad).getStatusCode()).as(bad.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(log(c.token(), r, Map.of("outcome", "no_answer", "snoozeDays", 1)).getBody()).containsEntry("tryAgainDate", LocalDate.now(IST).plusDays(1).toString());
        assertThat(log(c.token(), r, Map.of("outcome", "no_answer", "snoozeDays", 90)).getBody()).containsEntry("tryAgainDate", LocalDate.now(IST).plusDays(90).toString());
        assertThat(log(c.token(), UUID.randomUUID(), Map.of("outcome", "declined")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/recalls/not-a-uuid/call-outcomes", HttpMethod.POST, authedJsonBody(c.token(), Map.of("outcome", "declined")), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }

    // ---- A055-07 ----
    @Test
    void a07_permissionsAreEnforced() {
        Clinic c = clinic();
        UUID r = recall(c, patient(c), "callback", 2);
        assertThat(list(c.noQueue(), "").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(log(c.noQueue(), r, Map.of("outcome", "declined")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/owner/reports/recalls", HttpMethod.GET, authed(c.noQueue()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(list(c.viewOnly(), "").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(log(c.viewOnly(), r, Map.of("outcome", "declined")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/owner/reports/recalls", HttpMethod.GET, authed(c.viewOnly()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/owner/reports/recalls", HttpMethod.GET, authed(c.noReports()), Map.class).getStatusCode()).as("reception has no reports").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(log(c.noReports(), r, Map.of("outcome", "no_answer")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/recalls/callbacks", HttpMethod.GET, new HttpEntity<Void>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(su.queryForObject("SELECT count(*) FROM recall_call_outcomes WHERE recall_id = ?", Integer.class, r)).isEqualTo(1);
    }

    // ---- A055-08 ----
    @Test
    void a08_otherClinicsRecallsNeverAppearAndCannotBeLogged() {
        Clinic mine = clinic();
        Clinic theirs = clinic();
        UUID r = recall(theirs, patient(theirs), "callback", 3);
        recall(mine, patient(mine), "callback", 1);
        assertThat(log(mine.token(), r, Map.of("outcome", "declined")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su.queryForObject("SELECT status FROM recall_orders WHERE id = ?", String.class, r)).isEqualTo("callback");
        List<Map> items = (List<Map>) list(mine.token(), "").getBody().get("items");
        assertThat(items).hasSize(1).noneMatch(m -> r.toString().equals(m.get("recallId")));
        String month = LocalDate.now(IST).toString().substring(0, 7);
        List<Map> rows = (List<Map>) exchange("/v1/owner/reports/recalls?month=" + month, HttpMethod.GET, authed(theirs.token()), Map.class).getBody().get("rows");
        assertThat(rows.stream().mapToInt(m -> (int) m.get("due")).sum()).isEqualTo(1);
        // a doctorId from another clinic filters to nothing rather than leaking
        assertThat((List) list(mine.token(), "?doctorId=" + theirs.doctor()).getBody().get("items")).isEmpty();
    }

    // ---- A055-09 ----
    @Test
    void a09_aPatientWhoWithdrewDataProcessingIsNotOnTheList() {
        Clinic c = clinic();
        UUID gone = patient(c);
        UUID stays = patient(c);
        UUID rg = recall(c, gone, "callback", 5);
        UUID rs = recall(c, stays, "callback", 5);
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?,?,'data_processing', now())", c.id(), gone));
        List<Map> items = (List<Map>) list(c.token(), "").getBody().get("items");
        assertThat(items).extracting(m -> m.get("recallId")).containsExactly(rs.toString());
        // the withdrawn patient's recall can still be closed by id (desk owns the order) - documented, not asserted either way
        assertThat(rg).isNotNull();
    }

    // ---- A055-10 ----
    @Test
    void a10_reportMonthBoundariesAndGroupingReconcile() {
        Clinic c = clinic();
        UUID rule = inTenantTx(c.id(), () -> jdbc.queryForObject("INSERT INTO recall_rules (tenant_id, name, trigger_type, trigger_ref, interval_days) VALUES (?, 'Scaling', 'charge', 'Scaling', 183) RETURNING id", UUID.class, c.id()));
        LocalDate first = LocalDate.of(2026, 3, 1), last = LocalDate.of(2026, 3, 31);
        UUID msg = recall(c, patient(c), "messaged", first, c.doctor(), rule);
        inTenantTx(c.id(), () -> jdbc.update("UPDATE recall_orders SET messages_sent = 1 WHERE id = ?", msg));
        recall(c, patient(c), "pending", last, c.doctor(), rule);
        recall(c, patient(c), "pending", first.minusDays(1), c.doctor(), rule);
        recall(c, patient(c), "pending", last.plusDays(1), c.doctor(), rule);
        recall(c, patient(c), "callback", first, c.doctor(), null);
        // a system-superseded recall (cancelled, no call logged) is not "due"
        recall(c, patient(c), "cancelled", first, c.doctor(), rule);
        ResponseEntity<Map> byRule = exchange("/v1/owner/reports/recalls?month=2026-03&groupBy=rule", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(byRule.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> rows = (List<Map>) byRule.getBody().get("rows");
        assertThat(rows.stream().mapToInt(m -> (int) m.get("due")).sum()).isEqualTo(3);
        Map scaling = rows.stream().filter(m -> "Scaling".equals(m.get("label"))).findFirst().orElseThrow();
        assertThat(scaling).containsEntry("due", 2).containsEntry("messaged", 1).containsEntry("booked", 0);
        assertThat(((Number) scaling.get("conversionPct")).doubleValue()).isZero();
        List<Map> byDoc = (List<Map>) exchange("/v1/owner/reports/recalls?month=2026-03&groupBy=doctor", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("rows");
        assertThat(byDoc.stream().mapToInt(m -> (int) m.get("due")).sum()).as("same total either grouping").isEqualTo(3);
        assertThat(exchange("/v1/owner/reports/recalls?month=2026-13", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/owner/reports/recalls?month=2026-03&groupBy=patient", HttpMethod.GET, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((List) exchange("/v1/owner/reports/recalls?month=2020-01", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("rows")).isEmpty();
        // cancelled-by-declined call counts as due (a call was logged)
        UUID dec = recall(c, patient(c), "callback", first, c.doctor(), rule);
        log(c.token(), dec, Map.of("outcome", "declined"));
        List<Map> after = (List<Map>) exchange("/v1/owner/reports/recalls?month=2026-03&groupBy=rule", HttpMethod.GET, authed(c.token()), Map.class).getBody().get("rows");
        assertThat(after.stream().mapToInt(m -> (int) m.get("due")).sum()).isEqualTo(4);
    }

    // ---- A055-11 ----
    @Test
    void a11_noPatientNameOrPhoneInLogs(CapturedOutput output) {
        Clinic c = clinic();
        String name = "Zaphod Beeblebrox", ph = "+919577123456";
        UUID p = patient(c, name, ph);
        UUID r = recall(c, p, "callback", 3);
        list(c.token(), "");
        log(c.token(), r, Map.of("outcome", "no_answer"));
        log(c.token(), r, Map.of("outcome", "declined"));
        exchange("/v1/owner/reports/recalls", HttpMethod.GET, authed(c.token()), Map.class);
        assertThat(output.getAll()).doesNotContain("Beeblebrox").doesNotContain("9577123456");
        assertThat(su.queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action LIKE 'recall_order%'", String.class, c.id()).toString()).doesNotContain("Beeblebrox").doesNotContain("9577123456");
        assertThat(su.queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ?", String.class, c.id()).toString()).doesNotContain("Beeblebrox").doesNotContain("9577123456");
    }
}
