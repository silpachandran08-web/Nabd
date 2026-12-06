package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** W14 QA-B CLN-056 (G04-G10): permissions, tenant scope, boundaries, pregnancy status feeding the Rx safety rules. Test clinics run on UTC. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W14QaBGynApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 800_000);

    private record Clinic(SeededTenant t, String ownerToken, String doctorToken, String patientId, String visitId, SeededStaff doctor) {
    }

    private static String phone() {
        return "+9193" + (10000000 + SEQ.incrementAndGet());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private Clinic clinic(String gender) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@w14b.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = ClinicianFixture.licensed(seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@w14b.test", phone(), false));
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", "GYN")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "W14B Patient", "phone", phone(), "dob", "1992-01-01", "gender", gender)), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, ownerToken, loginAndGetAccessToken(doctor), patientId, visitId, doctor);
    }

    private ResponseEntity<Map> start(String token, String patientId, Map<String, Object> body) {
        return exchange("/v1/specialty/gyn/patients/" + patientId + "/pregnancies", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private Map status(Clinic c) {
        return exchange("/v1/clinical/patients/" + c.patientId() + "/pregnancy-status", HttpMethod.GET, authed(c.ownerToken()), Map.class).getBody();
    }

    private String startOk(Clinic c, long lmpAgeDays) {
        ResponseEntity<Map> r = start(c.doctorToken(), c.patientId(), Map.of("lmp", today().minusDays(lmpAgeDays).toString()));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("episodeId");
    }

    // ---- G05 permissions: every gyn endpoint is absent for a role without specialty_gyn ----
    @Test
    void g05_g06_noGynPermissionIs403Everywhere_andOtherTenantIdsAre404() {
        Clinic c = clinic("female");
        String ep = startOk(c, 30);
        List<Map> eps = (List<Map>) exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("episodes");
        String item = (String) ((List<Map>) eps.get(0).get("ancSchedule")).get(0).get("id");
        String o = c.ownerToken();
        String base = "/v1/specialty/gyn";
        assertThat(exchange(base + "/patients/" + c.patientId() + "/pregnancies", HttpMethod.GET, authed(o), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(base + "/pregnancy-badges?patientIds=" + c.patientId(), HttpMethod.GET, authed(o), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(base + "/anc-overdue", HttpMethod.GET, authed(o), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(base + "/pending-ultrasounds", HttpMethod.GET, authed(o), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(base + "/pregnancies/" + ep, HttpMethod.PATCH, authedJsonBody(o, Map.of("riskFlags", List.of("x"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(base + "/anc-items/" + item + "/complete", HttpMethod.POST, authedJsonBody(o, Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(base + "/ultrasounds/" + UUID.randomUUID() + "/review", HttpMethod.POST, authedJsonBody(o, Map.of("finding", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(start(o, c.patientId(), Map.of("lmp", today().minusDays(10).toString())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // anonymous
        assertThat(exchange(base + "/anc-overdue", HttpMethod.GET, authed("nope"), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // G06 tenant scope: another clinic's doctor holds the permission but not this clinic's data
        Clinic other = clinic("female");
        String t = other.doctorToken();
        assertThat(exchange(base + "/pregnancies/" + ep, HttpMethod.PATCH, authedJsonBody(t, Map.of("riskFlags", List.of("x"))), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(base + "/anc-items/" + item + "/complete", HttpMethod.POST, authedJsonBody(t, Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(base + "/patients/" + c.patientId() + "/pregnancies", HttpMethod.GET, authed(t), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List) exchange(base + "/pregnancy-badges?patientIds=" + c.patientId(), HttpMethod.GET, authed(t), Map.class).getBody().get("items")).isEmpty();
        assertThat((List) exchange(base + "/anc-overdue", HttpMethod.GET, authed(t), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange(base + "/ultrasounds/" + UUID.randomUUID() + "/review", HttpMethod.POST, authedJsonBody(t, Map.of("finding", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- G04 overdue boundary and completion ----
    @Test
    void g04_overdueIsListedAtSevenDaysNotSix_andLeavesTheListWhenCompleted() {
        Clinic c = clinic("female");
        String ep = startOk(c, 30);
        List<Map> items = (List<Map>) ((Map) ((List) exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.GET, authed(c.doctorToken()), Map.class)
                .getBody().get("episodes")).get(0)).get("ancSchedule");
        String anc1 = (String) items.get(0).get("id");
        String anc2 = (String) items.get(1).get("id");
        su().update("UPDATE anc_schedule_items SET due_from = LEAST(due_from, ?::date - 30), due_to = ? WHERE id = ?::uuid", java.sql.Date.valueOf(today().minusDays(6)), java.sql.Date.valueOf(today().minusDays(6)), anc1);
        List<Map> none = (List<Map>) exchange("/v1/specialty/gyn/anc-overdue", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(none).as("6 days past the window end is not yet overdue").isEmpty();
        su().update("UPDATE anc_schedule_items SET due_from = LEAST(due_from, ?::date - 30), due_to = ? WHERE id = ?::uuid", java.sql.Date.valueOf(today().minusDays(7)), java.sql.Date.valueOf(today().minusDays(7)), anc1);
        List<Map> one = (List<Map>) exchange("/v1/specialty/gyn/anc-overdue", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items");
        assertThat(one).hasSize(1);
        assertThat(one.get(0)).containsEntry("code", "ANC1").containsEntry("daysOverdue", 7);
        assertThat(one.get(0).toString()).as("only name, ids, code and dates").doesNotContain("1992");
        assertThat(exchange("/v1/specialty/gyn/anc-items/" + anc1 + "/complete", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) exchange("/v1/specialty/gyn/anc-overdue", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
        assertThat(exchange("/v1/specialty/gyn/anc-items/" + anc1 + "/complete", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class).getStatusCode())
                .as("completing twice").isEqualTo(HttpStatus.CONFLICT);
        // closing the episode takes its open items out of the overdue list
        su().update("UPDATE anc_schedule_items SET due_from = LEAST(due_from, ?::date - 30), due_to = ? WHERE id = ?::uuid", java.sql.Date.valueOf(today().minusDays(20)), java.sql.Date.valueOf(today().minusDays(20)), anc2);
        assertThat((List) exchange("/v1/specialty/gyn/anc-overdue", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).hasSize(1);
        assertThat(exchange("/v1/specialty/gyn/pregnancies/" + ep, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "miscarriage")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) exchange("/v1/specialty/gyn/anc-overdue", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).isEmpty();
    }

    // ---- G03 late registration: items already past their window ----
    @Test
    void g03_lateRegistration_pastWindowItemsCannotBeCompleted_observation() {
        Clinic c = clinic("female");
        startOk(c, 200); // 28 weeks 4 days
        List<Map> items = (List<Map>) ((Map) ((List) exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.GET, authed(c.doctorToken()), Map.class)
                .getBody().get("episodes")).get(0)).get("ancSchedule");
        assertThat(items).extracting(m -> m.get("status")).containsExactly("past_window", "past_window", "due", "due");
        ResponseEntity<Map> late = exchange("/v1/specialty/gyn/anc-items/" + items.get(1).get("id") + "/complete", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of()), Map.class);
        System.out.println("W14QAB G03 completing a past_window ANC visit -> " + late.getStatusCode());
        assertThat(late.getStatusCode().is2xxSuccessful()).as("a visit that did happen late must be recordable (observation, see report)").isTrue();
    }

    // ---- G07 pregnancy status feeds the Rx safety rules ----
    private ResponseEntity<Map> draftRx(Clinic c, String drug) {
        return exchange("/v1/clinical/prescriptions/" + c.visitId(), HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("items", List.of(
                Map.of("drugName", drug, "dosage", "5 mg", "frequency", "OD", "quantity", 10, "quantityUnit", "tablets")))), Map.class);
    }

    private List<Map> pregWarnings(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        List<Map> out = new ArrayList<>();
        for (Object it : (List) r.getBody().get("items")) {
            for (Object w : (List) ((Map) it).get("warnings")) if ("pregnancy".equals(((Map) w).get("kind"))) out.add((Map) w);
        }
        return out;
    }

    @Test
    void g07_startingAnEpisodeEscalatesPregnancyRiskDrugs_andClosingStopsTheEscalation() {
        Clinic c = clinic("female");
        List<Map> before = pregWarnings(draftRx(c, "Warfarin"));
        assertThat(before).hasSize(1);
        assertThat(before.get(0)).containsEntry("severity", "caution");

        String ep = startOk(c, 70);
        List<Map> during = pregWarnings(draftRx(c, "Warfarin"));
        assertThat(during).hasSize(1);
        assertThat(during.get(0)).containsEntry("severity", "severe").containsEntry("matched", "pregnant").containsEntry("requiresDecision", true);
        ResponseEntity<Map> sign = exchange("/v1/clinical/prescriptions/" + c.visitId() + "/sign", HttpMethod.POST, authed(c.doctorToken()), Map.class);
        assertThat(sign.getStatusCode()).as("an unresolved pregnancy warning blocks the sign").isEqualTo(HttpStatus.CONFLICT);

        // lactating after delivery still escalates; not_pregnant falls back to the generic caution
        assertThat(exchange("/v1/specialty/gyn/pregnancies/" + ep, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "delivered", "lactating", true)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pregWarnings(draftRx(c, "Warfarin")).get(0)).containsEntry("severity", "severe").containsEntry("matched", "lactating");
        String ep2 = startOk(c, 20);
        assertThat(exchange("/v1/specialty/gyn/pregnancies/" + ep2, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "miscarriage")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> after = pregWarnings(draftRx(c, "Warfarin"));
        assertThat(after).hasSize(1);
        assertThat(after.get(0)).containsEntry("severity", "caution");
    }

    // ---- G09 manual status change while an episode is active ----
    @Test
    void g09_manualNotPregnantWhileAnEpisodeIsActive_observation() {
        Clinic c = clinic("female");
        startOk(c, 40);
        ResponseEntity<Map> r = exchange("/v1/clinical/patients/" + c.patientId() + "/pregnancy-status", HttpMethod.PUT,
                authedJsonBody(c.ownerToken(), Map.of("status", "not_pregnant")), Map.class);
        System.out.println("W14QAB G09 manual not_pregnant during active episode -> " + r.getStatusCode() + " status now " + status(c).get("status"));
        assertThat(r.getStatusCode()).as("lowering the status during an active episode is refused").isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(c).get("status")).isEqualTo("pregnant");
    }

    // ---- G08 validation, idempotency, concurrency ----
    @Test
    void g08_boundariesIdempotencyAndConcurrentStart() throws Exception {
        Clinic c = clinic("female");
        String d = today().minusDays(40).toString();
        for (int bad : new int[]{20, 46}) {
            assertThat(start(c.doctorToken(), c.patientId(), Map.of("lmp", d, "cycleDays", bad)).getStatusCode()).as("cycle %s", bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(start(c.doctorToken(), c.patientId(), Map.of("lmp", d, "gravida", 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(start(c.doctorToken(), c.patientId(), Map.of("lmp", d, "gravida", 31)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(start(c.doctorToken(), c.patientId(), Map.of("lmp", d, "riskFlags", java.util.Collections.nCopies(21, "f"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(start(c.doctorToken(), c.patientId(), Map.of("lmp", today().minusDays(366).toString())).getStatusCode()).as("366 days back").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(start(c.doctorToken(), c.patientId(), Map.of("lmp", today().toString(), "cycleDays", 21)).getStatusCode()).as("LMP today, cycle 21").isEqualTo(HttpStatus.CREATED);
        su().update("DELETE FROM anc_schedule_items WHERE episode_id IN (SELECT id FROM pregnancy_episodes WHERE patient_id = ?::uuid)", c.patientId());
        su().update("DELETE FROM pregnancy_episodes WHERE patient_id = ?::uuid", c.patientId());

        // concurrent start with different keys: exactly one episode
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<HttpStatus> call = () -> (HttpStatus) start(c.doctorToken(), c.patientId(), Map.of("lmp", d)).getStatusCode();
            Future<HttpStatus> a = pool.submit(call);
            Future<HttpStatus> b = pool.submit(call);
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
        } finally {
            pool.shutdownNow();
        }
        assertThat(su().queryForObject("SELECT count(*) FROM pregnancy_episodes WHERE patient_id = ?::uuid AND status = 'active'", Integer.class, c.patientId())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM anc_schedule_items WHERE episode_id IN (SELECT id FROM pregnancy_episodes WHERE patient_id = ?::uuid)", Integer.class, c.patientId())).isEqualTo(4);
    }

    @Test
    void g08_idempotencyKeyReplayReturnsTheFirstEpisode() {
        Clinic c = clinic("female");
        String key = UUID.randomUUID().toString();
        var h1 = authedJsonBody(c.doctorToken(), Map.of("lmp", today().minusDays(40).toString()));
        h1.getHeaders().set("Idempotency-Key", key);
        ResponseEntity<Map> a = exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.POST, h1, Map.class);
        var h2 = authedJsonBody(c.doctorToken(), Map.of("lmp", today().minusDays(40).toString()));
        h2.getHeaders().set("Idempotency-Key", key);
        ResponseEntity<Map> b = exchange("/v1/specialty/gyn/patients/" + c.patientId() + "/pregnancies", HttpMethod.POST, h2, Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("episodeId")).isEqualTo(a.getBody().get("episodeId"));
    }

    @Test
    void g08_pregnancyOnAMalePatient_observation() {
        Clinic c = clinic("male");
        ResponseEntity<Map> r = start(c.doctorToken(), c.patientId(), Map.of("lmp", today().minusDays(40).toString()));
        System.out.println("W14QAB G08 start pregnancy for a male patient -> " + r.getStatusCode());
        // observation only: product/clinical decision recorded in DECISIONS_PENDING (W14 QA-B G08)
    }

    // ---- G10 closing ----
    @Test
    void g10_deliveredWithoutLactatingIsNotPregnant_andClosingTwiceIs409() {
        Clinic c = clinic("female");
        String ep = startOk(c, 270);
        String url = "/v1/specialty/gyn/pregnancies/" + ep;
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "delivered", "outcomeOn", today().plusDays(1).toString())), Map.class).getStatusCode())
                .as("future outcome date").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "delivered", "outcomeOn", today().minusDays(300).toString())), Map.class).getStatusCode())
                .as("outcome before LMP").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "stillbirth")), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("workingEdd", today().plusDays(5).toString())), Map.class).getBody())
                .containsEntry("code", "EDD_NOT_AN_OPTION");
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "delivered")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(c)).containsEntry("status", "not_pregnant");
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(c.doctorToken(), Map.of("outcome", "delivered")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }
}
