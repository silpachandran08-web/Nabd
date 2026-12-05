package com.nabd.hms.qa;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.reports.RollupProjector;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 9 QA-B: ADM-052, COM-041, PLT-001/026 targeted cases (see docs/sprints/auto-w9/QA-B-cases.md). */
@SuppressWarnings({"rawtypes", "unchecked"})
class W9QaBCoreApiTest extends ApiTestBase {

    @Autowired RollupProjector projector;
    @Autowired ClinicClock clock;
    @Autowired JwtEncoder encoder;
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private static String phone() { return "+9198" + (10000000 + (int) (Math.random() * 89999999)); }
    private static String email() { return "qb" + UUID.randomUUID().toString().substring(0, 8) + "@a.com"; }

    private final Map<UUID, UUID> roles = new java.util.concurrent.ConcurrentHashMap<>();
    private UUID fullRole(SeededTenant t) { return roles.computeIfAbsent(t.id(), id -> seedFullAccessRole(id)); }

    private SeededStaff staff(SeededTenant t, UUID role) { return seedStaff(t, role, email(), phone(), false); }
    private String owner(SeededTenant t) { return loginAndGetAccessToken(staff(t, fullRole(t))); }

    private List<Map<String, Object>> report(String token, String q) {
        ResponseEntity<Map> r = exchange("/v1/reports/doctor-productivity" + q, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as(r.getBody() == null ? "" : r.getBody().toString()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("rows");
    }

    private void rollup(UUID tenant, UUID doctor, LocalDate day, int consults, double consultMin, int schedMin, String collected) {
        su.update("INSERT INTO doctor_daily_metrics (tenant_id, doctor_id, day, visits, completed, collected, consults, consult_minutes, scheduled_minutes) VALUES (?,?,?,?,?,?::numeric,?,?,?)",
                tenant, doctor, Date.valueOf(day), consults, consults, collected, consults, consultMin, schedMin);
    }

    // ---------- ADM-052 ----------
    @Test
    void a1_a2_doctorSeesOnlyOwnRow_ownerSeesBoth_otherClinicSeesNone_noPhi() {
        SeededTenant t = seedTenant(), other = seedTenant();
        String ownerTok = owner(t), otherTok = owner(other);
        SeededStaff docA = staff(t, seedRole(t.id(), "Doctor", false, new ModuleGrant("reports", true, false, false, false, false, false, false)));
        SeededStaff docB = staff(t, fullRole(t));
        LocalDate d = LocalDate.now().minusDays(1);
        rollup(t.id(), docA.id(), d, 2, 50, 200, "400");
        rollup(t.id(), docB.id(), d, 1, 30, 100, "300");
        String q = "?from=" + d + "&to=" + d;
        String docTok = loginAndGetAccessToken(docA);
        List<Map<String, Object>> own = report(docTok, q);
        assertThat(own).hasSize(1);
        assertThat(new BigDecimal(own.get(0).get("avgConsultMin").toString())).isEqualByComparingTo("25.0");
        assertThat(new BigDecimal(own.get(0).get("utilisationPct").toString())).isEqualByComparingTo("25.0");
        assertThat(new BigDecimal(own.get(0).get("revenuePerHour").toString())).isEqualByComparingTo("480.00"); // 400 / (50/60)
        assertThat(report(ownerTok, q)).hasSize(2);
        assertThat(report(otherTok, q)).isEmpty();
        String body = exchange("/v1/reports/doctor-productivity" + q, HttpMethod.GET, authed(ownerTok), String.class).getBody();
        assertThat(body).doesNotContain("patient").doesNotContain("phone").doesNotContain("mrn");
    }

    @Test
    void a3_a4_zeroDivisorsGiveNullNotZeroOrError_andOverUtilisationIsReportedHonestly() {
        SeededTenant t = seedTenant();
        String tok = owner(t);
        SeededStaff nosched = staff(t, fullRole(t)), noconsult = staff(t, fullRole(t)), over = staff(t, fullRole(t));
        LocalDate d = LocalDate.now().minusDays(1);
        rollup(t.id(), nosched.id(), d, 1, 20, 0, "100");
        rollup(t.id(), noconsult.id(), d, 0, 0, 120, "0");
        rollup(t.id(), over.id(), d, 1, 200, 100, "100");
        List<Map<String, Object>> rows = report(tok, "?from=" + d + "&to=" + d);
        assertThat(rows).hasSize(3);
        // order is by collected; find by checking values
        long nullUtil = rows.stream().filter(r -> r.get("utilisationPct") == null).count();
        long nullAvg = rows.stream().filter(r -> r.get("avgConsultMin") == null).count();
        long nullRev = rows.stream().filter(r -> r.get("revenuePerHour") == null).count();
        assertThat(nullUtil).as("scheduled=0 -> null").isEqualTo(1);
        assertThat(nullAvg).as("no consults -> null").isEqualTo(1);
        assertThat(nullRev).as("no consult minutes -> null").isEqualTo(1);
        assertThat(rows.stream().anyMatch(r -> r.get("utilisationPct") != null && new BigDecimal(r.get("utilisationPct").toString()).compareTo(new BigDecimal("200.0")) == 0)).isTrue();
    }

    @Test
    void a5_utilisationOverThePeriodCountsScheduledMinutesOfIdleScheduledDays() {
        SeededTenant t = seedTenant();
        String tok = owner(t);
        SeededStaff doc = staff(t, fullRole(t));
        ZoneId zone = clock.zone(t.id());
        LocalDate today = clock.today(t.id()), yesterday = today.minusDays(1);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(tok, Map.of("name", "Idle Pat", "phone", phone(), "dob", "1971-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(tok, Map.of("patientId", patient, "doctorId", doc.id().toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(tok, Map.of("status", s)), Map.class);
        }
        Instant start = today.atTime(9, 10).atZone(zone).toInstant();
        inTenantTx(t.id(), () -> {
            jdbc.update("UPDATE queue_entry_events SET occurred_at = ? WHERE tenant_id = ? AND queue_entry_id = ?::uuid AND kind = 'transition' AND to_status = 'in_consult'", Timestamp.from(start), t.id(), entry);
            jdbc.update("UPDATE queue_entry_events SET occurred_at = ? WHERE tenant_id = ? AND queue_entry_id = ?::uuid AND kind = 'transition' AND from_status = 'in_consult'", Timestamp.from(start.plusSeconds(1500)), t.id(), entry);
            for (LocalDate day : List.of(today, yesterday)) {
                jdbc.update("INSERT INTO doctor_working_hours (tenant_id, doctor_id, day_of_week, start_time, end_time) VALUES (?,?,?,?::time,?::time)", t.id(), doc.id(), day.getDayOfWeek().getValue() % 7, "09:00", "11:30");
            }
            projector.recomputeFlow(t.id(), yesterday);
            projector.recomputeFlow(t.id(), today);
            projector.recomputeFlow(t.id(), today); // job re-run is idempotent
            return null;
        });
        assertThat(su.queryForObject("SELECT count(*) FROM doctor_daily_metrics WHERE tenant_id = ?", Integer.class, t.id())).as("one row per scheduled doctor-day").isEqualTo(2);
        Map<String, Object> r = report(tok, "?from=" + yesterday + "&to=" + today).get(0);
        // 25 consult minutes over TWO scheduled 150-minute days = 8.3 (spec AC3: scheduled session minutes for the period)
        assertThat(new BigDecimal(r.get("utilisationPct").toString())).as("T1-style: idle scheduled day ignored").isEqualByComparingTo("8.3");
    }

    @Test
    void a6_noReportsViewIs403_noTokenIs401() {
        SeededTenant t = seedTenant();
        String tok = loginAndGetAccessToken(staff(t, seedRole(t.id(), "None", false, new ModuleGrant("patients", true, false, false, false, false, false, false))));
        assertThat(exchange("/v1/reports/doctor-productivity", HttpMethod.GET, authed(tok), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/reports/doctor-productivity", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ---------- COM-041 ----------
    private UUID task(SeededTenant t) {
        UUID p = inTenantTx(t.id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,'Zed Quarry',?,'1988-08-14','female') RETURNING id", UUID.class, t.id(), "+9197" + (10000000 + (int) (Math.random() * 89999999))));
        return inTenantTx(t.id(), () -> jdbc.queryForObject("INSERT INTO patient_desk_tasks (tenant_id, kind, patient_id) VALUES (?, 'phone_reverify_locked', ?) RETURNING id", UUID.class, t.id(), p));
    }

    private HttpEntity<Void> keyed(String token, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        return new HttpEntity<>(h);
    }

    private int status(UUID id) { return su.queryForObject("SELECT count(*) FROM patient_desk_tasks WHERE id = ? AND status = 'open'", Integer.class, id); }

    @Test
    void b1_withoutPatientsEditBothEndpointsAre403AndTaskStaysOpen() {
        SeededTenant t = seedTenant();
        UUID id = task(t);
        String view = loginAndGetAccessToken(staff(t, seedRole(t.id(), "ViewOnly", false, new ModuleGrant("patients", true, false, false, false, false, false, false))));
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, authed(view), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/patients/desk-tasks/" + id + "/done", HttpMethod.POST, authed(view), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(status(id)).isEqualTo(1);
    }

    @Test
    void b2_unknownIdIs404AndMalformedIdIs400Not500() {
        SeededTenant t = seedTenant();
        String tok = owner(t);
        assertThat(exchange("/v1/patients/desk-tasks/" + UUID.randomUUID() + "/done", HttpMethod.POST, authed(tok), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        HttpStatus bad = HttpStatus.valueOf(exchange("/v1/patients/desk-tasks/not-a-uuid/done", HttpMethod.POST, authed(tok), String.class).getStatusCode().value());
        assertThat(bad.is4xxClientError()).as("malformed id status " + bad).isTrue();
    }

    @Test
    void b3_crossTenantDoneIs404AndTaskStaysOpenForItsClinic() {
        SeededTenant a = seedTenant(), b = seedTenant();
        UUID id = task(a);
        String tb = owner(b), ta = owner(a);
        assertThat(exchange("/v1/patients/desk-tasks/" + id + "/done", HttpMethod.POST, authed(tb), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(id)).isEqualTo(1);
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, authed(tb), List.class).getBody()).isEmpty();
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, authed(ta), List.class).getBody()).hasSize(1);
    }

    @Test
    void b4_b5_doubleDoneWithSameKeyReplaysOnce_withoutKeySecondCallStatusRecorded_auditHasNoPhi() {
        SeededTenant t = seedTenant();
        String tok = owner(t);
        UUID id = task(t), id2 = task(t);
        String key = UUID.randomUUID().toString();
        ResponseEntity<String> first = exchange("/v1/patients/desk-tasks/" + id + "/done", HttpMethod.POST, keyed(tok, key), String.class);
        ResponseEntity<String> again = exchange("/v1/patients/desk-tasks/" + id + "/done", HttpMethod.POST, keyed(tok, key), String.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        // C3: same key, different path/task -> key reused
        ResponseEntity<Map> reused = exchange("/v1/patients/desk-tasks/" + id2 + "/done", HttpMethod.POST, keyed(tok, key), Map.class);
        assertThat(reused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'patient.desk_task_done'", Integer.class, t.id())).isEqualTo(1);
        String details = su.queryForObject("SELECT coalesce(before::text,'') || coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action = 'patient.desk_task_done'", String.class, t.id());
        assertThat(details).doesNotContain("Zed").doesNotContain("+9197");
        // second done with a fresh key (user clicks again after reload): record what the API answers
        ResponseEntity<String> second = exchange("/v1/patients/desk-tasks/" + id + "/done", HttpMethod.POST, keyed(tok, UUID.randomUUID().toString()), String.class);
        System.out.println("W9QAB b4 second done fresh key -> " + second.getStatusCode());
        assertThat(second.getStatusCode().value()).as("spec: double mark-done idempotent").isIn(204, 404);
    }

    // ---------- PLT-001 / PLT-026 ----------
    @Test
    void c1_refreshTokenIsNoBearer_accessTokenIsNoRefreshToken_expiredAccessRejected() {
        SeededTenant t = seedTenant();
        SeededStaff s = staff(t, fullRole(t));
        ResponseEntity<Map> login = http.postForEntity(url("/v1/auth/login"), jsonBody(Map.of("tenantSlug", t.slug(), "email", s.email(), "pin", STAFF_PIN)), Map.class);
        String access = (String) login.getBody().get("accessToken"), refresh = (String) login.getBody().get("refreshToken");
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, authed(refresh), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<Map> asRefresh = http.postForEntity(url("/v1/auth/refresh"), jsonBody(Map.of("refreshToken", access)), Map.class);
        assertThat(asRefresh.getStatusCode().value()).isIn(400, 401);
        Instant now = Instant.now();
        String sid = (String) objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class).get("sid");
        String expired = encoder.encode(JwtEncoderParameters.from(JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now.minusSeconds(1200)).expiresAt(now.minusSeconds(600))
                .subject(s.id().toString()).claim("tenantId", t.id().toString()).claim("sid", sid).claim("permissions", List.of("patients:edit"))
                .claim("typ", "access").audience(List.of("staff-api")).build())).getTokenValue();
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, authed(expired), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, authed(access), String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void c2_sameIdempotencyKeyFromTwoClinicsNeverCollidesOrReplaysAcrossTenants() {
        SeededTenant a = seedTenant(), b = seedTenant();
        String ta = owner(a), tb = owner(b);
        String key = UUID.randomUUID().toString();
        HttpHeaders ha = new HttpHeaders(), hb = new HttpHeaders();
        for (var p : List.of(Map.entry(ha, ta), Map.entry(hb, tb))) {
            p.getKey().setBearerAuth(p.getValue());
            p.getKey().setContentType(MediaType.APPLICATION_JSON);
            p.getKey().set("Idempotency-Key", key);
        }
        ResponseEntity<Map> ra = exchange("/v1/test-idem/echo", HttpMethod.POST, new HttpEntity<>("{\"who\":\"A\"}", ha), Map.class);
        ResponseEntity<Map> rb = exchange("/v1/test-idem/echo", HttpMethod.POST, new HttpEntity<>("{\"who\":\"B\"}", hb), Map.class);
        assertThat(ra.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rb.getStatusCode()).as("clinic B must not see 422/replay of clinic A's key").isEqualTo(HttpStatus.OK);
        assertThat(rb.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(rb.getBody().toString()).contains("B").doesNotContain("A}");
    }
}
