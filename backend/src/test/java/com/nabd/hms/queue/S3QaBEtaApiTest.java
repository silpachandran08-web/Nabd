package com.nabd.hms.queue;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B for ACC-017/015/019 (cases E1-E11 of auto-w3-qa-b-testcases.md): ordering, never-past ETAs, leaving entries, prediction log once per entry, RLS. */
@SuppressWarnings({"rawtypes", "unchecked"})
class S3QaBEtaApiTest extends ApiTestBase {

    @Autowired ClinicClock clock;
    @Autowired EtaService etaService;
    @Autowired JdbcTemplate jdbc;

    private SeededTenant tenant;
    private SeededStaff doctor;
    private String token;

    private void setUp() {
        tenant = seedTenant();
        String tag = UUID.randomUUID().toString().substring(0, 6);
        doctor = seedStaff(tenant, seedFullAccessRole(tenant.id()), "qb" + tag + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        token = loginAndGetAccessToken(doctor);
    }

    private String checkIn(String name) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", Acc017EtaApiTest.uniq(name), "phone", "+91977" + (100000 + (int) (Math.random() * 899999)) + "0",
                "dob", (1930 + (int) (Math.random() * 60)) + "-0" + (1 + (int) (Math.random() * 9)) + "-1" + (int) (Math.random() * 9), "gender", "male")), Map.class);
        ResponseEntity<Map> c = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", p.getBody().get("id"), "doctorId", doctor.id().toString())), Map.class);
        assertThat(c.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) c.getBody().get("id");
    }

    private ResponseEntity<Map> status(String id, String to) {
        return exchange("/v1/queue/" + id + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", to)), Map.class);
    }

    private List<Map<String, Object>> items() {
        ResponseEntity<Map> r = exchange("/v1/queue/eta?doctorId=" + doctor.id(), HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private int logRows(String sql, Object... args) {
        return inTenantTx(tenant.id(), () -> jdbc.queryForObject(sql, Integer.class, args));
    }

    // E1
    @Test
    void flaggingTheLastOfThreeMovesItFirstAndPositionsStayContiguous() {
        setUp();
        String a = checkIn("QbE1a");
        String b = checkIn("QbE1b");
        String c = checkIn("QbE1c");
        assertThat(status(c, "waiting").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/queue/" + c + "/reorder", HttpMethod.POST, authedJsonBody(token, Map.of("priority", true, "reason", "chest pain")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        var it = items();
        assertThat(it).extracting(m -> m.get("queueEntryId")).containsExactly(c, a, b);
        assertThat(it).extracting(m -> m.get("position")).containsExactly(1, 2, 3);
        // E11: the desk list shows the same range as the ETA label
        ResponseEntity<List> list = exchange("/v1/queue?doctorId=" + doctor.id(), HttpMethod.GET, authed(token), List.class);
        for (Map<String, Object> row : (List<Map<String, Object>>) list.getBody()) {
            Map eta = it.stream().filter(m -> m.get("queueEntryId").equals(row.get("id"))).findFirst().orElseThrow();
            assertThat(row.get("expectedRange")).as("desk range of %s", row.get("id")).isEqualTo(eta.get("rangeLabel"));
        }
    }

    // E2, E3, E4, E5
    @Test
    void anEntryInConsultOrMarkedNoShowLeavesTheEtaAndNobodyIsEverPredictedInThePast() {
        setUp();
        String a = checkIn("QbE2a");
        String b = checkIn("QbE2b");
        String c = checkIn("QbE2c");
        assertThat(status(b, "waiting").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> ns = status(b, "no_show");
        assertThat(ns.getStatusCode()).as("%s", ns.getBody()).isEqualTo(HttpStatus.OK);
        var after = items();
        assertThat(after).extracting(m -> m.get("queueEntryId")).containsExactly(a, c);
        assertThat(after).extracting(m -> m.get("position")).containsExactly(1, 2);
        assertThat(status(a, "waiting").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> called = exchange("/v1/queue/doctors/" + doctor.id() + "/call-next", HttpMethod.POST, authedJsonBody(token, Map.of()), Map.class);
        assertThat(called.getStatusCode()).as("%s", called.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((Map) called.getBody().get("entry")).get("id")).isEqualTo(a);
        if ("vitals_pending".equals(((Map) called.getBody().get("entry")).get("status"))) {
            assertThat(status(a, "vitals_done").getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<Map> inConsult = "in_consult".equals(((Map) called.getBody().get("entry")).get("status")) ? called : status(a, "in_consult");
        assertThat(inConsult.getStatusCode()).as("%s", inConsult.getBody()).isEqualTo(HttpStatus.OK);
        var running = items();
        assertThat(running).extracting(m -> m.get("queueEntryId")).doesNotContain(a).contains(c);
        Instant now = Instant.now();
        Instant prev = null;
        for (Map<String, Object> m : running) {
            Instant p50 = Instant.parse((String) m.get("p50At"));
            Instant p80 = Instant.parse((String) m.get("p80At"));
            assertThat(p50).as("p50 never in the past").isAfterOrEqualTo(now.minusSeconds(5));
            assertThat(Duration.between(p50, p80).toMinutes()).isGreaterThanOrEqualTo(5);
            if (prev != null) {
                assertThat(p50).isAfterOrEqualTo(prev);
            }
            prev = p50;
        }
    }

    // E6
    @Test
    void anInvalidDelayIsRejectedAndLeavesTheEtaUntouched() {
        setUp();
        checkIn("QbE6");
        var before = items();
        for (int bad : new int[]{-30, 100000}) {
            ResponseEntity<Map> r = exchange("/v1/doctors/" + doctor.id() + "/delay", HttpMethod.POST, authedJsonBody(token, Map.of("delayMinutes", bad, "reason", "r")), Map.class);
            assertThat(r.getStatusCode().is4xxClientError()).as("delay %s -> %s %s", bad, r.getStatusCode(), r.getBody()).isTrue();
        }
        var after = items();
        assertThat(Instant.parse((String) after.get(0).get("p50At"))).isBeforeOrEqualTo(Instant.parse((String) before.get(0).get("p50At")).plusSeconds(60));
    }

    // E7, E8
    @Test
    void thePredictionLogHasOneRowPerEntryAcrossRecomputesAndAReorderAndKeepsTheFirstRange() {
        setUp();
        String a = checkIn("QbE7a");
        String b = checkIn("QbE7b");
        inTenantTx(tenant.id(), () -> etaService.recompute(doctor.id(), clock.clinicDate(tenant.id())));
        Instant firstB = inTenantTx(tenant.id(), () -> jdbc.queryForObject("SELECT p50_at FROM eta_prediction_log WHERE tenant_id = ? AND queue_entry_id = ?",
                java.sql.Timestamp.class, tenant.id(), UUID.fromString(b))).toInstant();
        assertThat(status(b, "waiting").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/queue/" + b + "/reorder", HttpMethod.POST, authedJsonBody(token, Map.of("priority", true, "reason", "chest pain")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        inTenantTx(tenant.id(), () -> etaService.recompute(doctor.id(), clock.clinicDate(tenant.id())));
        inTenantTx(tenant.id(), () -> etaService.recompute(doctor.id(), clock.clinicDate(tenant.id())));
        assertThat(logRows("SELECT count(*) FROM eta_prediction_log WHERE tenant_id = ? AND doctor_id = ?", tenant.id(), doctor.id())).isEqualTo(2);
        Instant stillB = inTenantTx(tenant.id(), () -> jdbc.queryForObject("SELECT p50_at FROM eta_prediction_log WHERE tenant_id = ? AND queue_entry_id = ?",
                java.sql.Timestamp.class, tenant.id(), UUID.fromString(b))).toInstant();
        assertThat(stillB).as("the first promise stays the measured one").isEqualTo(firstB);
        // a late check-in adds exactly one row; a no_show keeps its (already logged) row and adds none
        String c = checkIn("QbE7c");
        assertThat(status(c, "waiting").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(c, "no_show").getStatusCode()).isEqualTo(HttpStatus.OK);
        inTenantTx(tenant.id(), () -> etaService.recompute(doctor.id(), clock.clinicDate(tenant.id())));
        assertThat(logRows("SELECT count(*) FROM eta_prediction_log WHERE tenant_id = ? AND queue_entry_id = ?", tenant.id(), UUID.fromString(a))).isEqualTo(1);
        assertThat(logRows("SELECT count(*) FROM eta_prediction_log WHERE tenant_id = ? AND queue_entry_id = ?", tenant.id(), UUID.fromString(c))).isLessThanOrEqualTo(1);
    }

    // E7 concurrency: nothing in the schema stops two recomputes logging the same entry twice
    @Test
    void concurrentRecomputesStillLogOneRowPerEntry() throws Exception {
        setUp();
        for (int i = 0; i < 4; i++) {
            checkIn("QbRace" + i);
        }
        // the check-ins' own debounced recompute may already have logged; wipe nothing, just hammer and then compare
        int threads = 8;
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CyclicBarrier go = new CyclicBarrier(threads);
        try {
            List<Callable<Boolean>> jobs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                jobs.add(() -> {
                    go.await();
                    inTenantTx(tenant.id(), () -> etaService.recompute(doctor.id(), clock.clinicDate(tenant.id())));
                    return true;
                });
            }
            for (Future<Boolean> f : ex.invokeAll(jobs)) {
                f.get();
            }
        } finally {
            ex.shutdownNow();
        }
        int dupes = logRows("SELECT count(*) FROM (SELECT queue_entry_id FROM eta_prediction_log WHERE tenant_id = ? AND doctor_id = ? GROUP BY queue_entry_id HAVING count(*) > 1) x",
                tenant.id(), doctor.id());
        assertThat(dupes).as("entries logged more than once under concurrent recompute").isZero();
    }

    // E9, E10
    @Test
    void anotherClinicSeesNoPredictionRowsAndNoQueueAndAViewerWithoutQueueViewIsRefused() {
        setUp();
        checkIn("QbE9");
        inTenantTx(tenant.id(), () -> etaService.recompute(doctor.id(), clock.clinicDate(tenant.id())));
        assertThat(logRows("SELECT count(*) FROM eta_prediction_log WHERE tenant_id = ?", tenant.id())).isEqualTo(1);
        SeededTenant other = seedTenant();
        Integer seenByOther = inTenantTx(other.id(), () -> jdbc.queryForObject("SELECT count(*) FROM eta_prediction_log WHERE doctor_id = ?", Integer.class, doctor.id()));
        assertThat(seenByOther).as("RLS: other tenant's session").isZero();
        SeededStaff otherOwner = seedStaff(other, seedFullAccessRole(other.id()), "o" + UUID.randomUUID().toString().substring(0, 6) + "@a.com",
                "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        ResponseEntity<Map> r = exchange("/v1/queue/eta?doctorId=" + doctor.id(), HttpMethod.GET, authed(loginAndGetAccessToken(otherOwner)), Map.class);
        assertThat((List) r.getBody().get("items")).isEmpty();
        assertThat((List) exchange("/v1/queue?doctorId=" + doctor.id(), HttpMethod.GET, authed(loginAndGetAccessToken(otherOwner)), List.class).getBody()).isEmpty();
        UUID none = seedRole(tenant.id(), "NoQ", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff nobody = seedStaff(tenant, none, "n" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        assertThat(exchange("/v1/queue/eta?doctorId=" + doctor.id(), HttpMethod.GET, authed(loginAndGetAccessToken(nobody)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
