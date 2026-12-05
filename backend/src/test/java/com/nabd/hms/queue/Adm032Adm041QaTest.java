package com.nabd.hms.queue;

import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** QA (independent) for ADM-032 (lapsed licence hides the doctor online) and ADM-041 (patient-wait-times report). Cases A-01..A-11, W-01..W-08 in auto-w13-qa-b-testcases.md. */
class Adm032Adm041QaTest extends BookingRequestTestBase {

    @Autowired com.nabd.hms.organization.licence.LicenceLifecycleJob job;

    // ---- helpers ----

    private Map<String, Object> licence(String type, UUID holder, LocalDate expiry) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("licenceType", type);
        m.put("holderId", holder);
        m.put("number", "N-" + UUID.randomUUID().toString().substring(0, 8));
        m.put("issuingBody", "DHA");
        m.put("expiryDate", expiry.toString());
        m.put("region", "IN");
        return m;
    }

    private Map<?, ?> addLicence(Clinic c, String type, LocalDate expiry) {
        ResponseEntity<Map> r = post("/v1/setup/licences", c.staffToken(), licence(type, c.doctorId(), expiry));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return r.getBody();
    }

    private String profile(Clinic c) {
        ResponseEntity<String> r = exchange(c.base() + "/booking-profile", HttpMethod.GET, authed(c.edgeToken()), String.class);
        assertThat(r.getStatusCode()).as(r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private String availability(Clinic c, boolean byDoctor) {
        String day = c.slot().atZone(c.zone()).toLocalDate().toString();
        ResponseEntity<String> r = exchange(c.base() + "/availability?" + (byDoctor ? "doctorId=" + c.doctorId() + "&" : "") + "from=" + day + "&to=" + day,
                HttpMethod.GET, authed(c.edgeToken()), String.class);
        assertThat(r.getStatusCode()).as(r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private int appointments(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ? AND doctor_id = ? AND status IN ('scheduled','requested')", Integer.class, c.tenant().id(), c.doctorId());
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> cl = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) cl.get("sub")).claim("purpose", "step_up").claim("sid", cl.get("sid")).claim("tenantId", cl.get("tenantId"));
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    // ---- ADM-032 ----

    @Test
    void a01_a02_a03_lapsedDoctorIsAbsentFromProfileAndAvailability_andEveryBookingRoute409s() {
        Clinic c = clinic();
        assertThat(profile(c)).contains(c.doctorId().toString());
        assertThat(availability(c, false)).contains(c.doctorId().toString());
        addLicence(c, "clinician", LocalDate.now().minusDays(1));

        assertThat(profile(c)).doesNotContain(c.doctorId().toString());
        assertThat(availability(c, false)).doesNotContain(c.doctorId().toString());
        assertThat(availability(c, true)).doesNotContain(c.slot().toString());

        for (String channel : List.of("whatsapp", "aggregator", "web", "call_centre")) {
            ResponseEntity<Map> r = route(c, c.refA(), c.slot(), Map.of("channel", channel));
            assertThat(r.getStatusCode()).as("%s -> %s", channel, r.getBody()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(String.valueOf(r.getBody())).contains("doctor-not-bookable");
        }
        ResponseEntity<Map> group = post(c.base() + "/booking-requests/group", c.edgeToken(), Map.of("doctorId", c.doctorId().toString(), "channel", "whatsapp",
                "members", List.of(Map.of("patientRef", c.refA(), "slotStart", c.slot(0).toString()), Map.of("patientRef", c.refB(), "slotStart", c.slot(1).toString()))));
        assertThat(group.getStatusCode()).as(String.valueOf(group.getBody())).isEqualTo(HttpStatus.CONFLICT);
        // direct booking route of the Edge too
        ResponseEntity<Map> direct = post(c.base() + "/appointments", c.edgeToken(), Map.of("patientRef", c.refA(), "doctorId", c.doctorId().toString(), "startTime", c.slot().toString()));
        assertThat(direct.getStatusCode()).as(String.valueOf(direct.getBody())).isEqualTo(HttpStatus.CONFLICT);

        assertThat(appointments(c)).as("nothing was held or created").isZero();
        assertThat(events(c, "scheduling.booking.routed.v1")).isEmpty();
        // the clinic's own desk can still book the doctor (it is online booking only)
        ResponseEntity<Map> desk = post("/v1/appointments", c.staffToken(), Map.of("patientId", c.patientA().toString(), "doctorId", c.doctorId().toString(), "startTime", c.slot().toString()));
        assertThat(desk.getStatusCode().is2xxSuccessful()).as(String.valueOf(desk.getBody())).isTrue();
    }

    @Test
    void a04_a05_renewalRestoresAtOnce_andTodayIsStillValidYesterdayIsNot() {
        Clinic c = clinic();
        Map<?, ?> today = addLicence(c, "clinician", LocalDate.now());
        assertThat(today.get("status")).isNotEqualTo("expired");
        assertThat(route(c, c.refA(), c.slot(0), Map.of()).getStatusCode()).as("expiry today = still valid").isEqualTo(HttpStatus.CREATED);

        Clinic d = clinic();
        Map<?, ?> lapsed = addLicence(d, "clinician", LocalDate.now().minusDays(1));
        assertThat(route(d, d.refA(), d.slot(0), Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        Map<String, Object> renew = licence("clinician", d.doctorId(), LocalDate.now().plusYears(1));
        assertThat(exchange("/v1/setup/licences/" + lapsed.get("id"), HttpMethod.PATCH, authedJsonBody(d.staffToken(), renew), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(profile(d)).contains(d.doctorId().toString());
        assertThat(route(d, d.refA(), d.slot(0), Map.of()).getStatusCode()).as("restored at once").isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void a06_aLapsedNurseLicenceDoesNotHideTheDoctor_andAllLapsedGivesAnEmptyProfileNot500() {
        Clinic c = clinic();
        addLicence(c, "nurse", LocalDate.now().minusDays(3));
        assertThat(profile(c)).contains(c.doctorId().toString());
        assertThat(route(c, c.refA(), c.slot(0), Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        addLicence(c, "clinician", LocalDate.now().minusDays(3));
        String p = profile(c);
        assertThat(p).doesNotContain(c.doctorId().toString()).contains("\"doctors\":[]");
    }

    @Test
    void a07_otherClinicsEdgeTokenAndNoTokenAreRefused() {
        Clinic c = clinic();
        Clinic other = clinic();
        addLicence(c, "clinician", LocalDate.now().minusDays(1));
        ResponseEntity<String> prof = exchange(c.base() + "/booking-profile", HttpMethod.GET, authed(other.edgeToken()), String.class);
        assertThat(prof.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        Map<String, Object> body = Map.of("patientRef", other.refA(), "doctorId", c.doctorId().toString(), "slotStart", c.slot().toString(), "channel", "whatsapp");
        assertThat(post(c.base() + "/booking-requests", other.edgeToken(), body).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(c.base() + "/booking-profile", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // a staff (clinic user) token is not a service identity
        assertThat(exchange(c.base() + "/booking-profile", HttpMethod.GET, authed(c.staffToken()), String.class).getStatusCode().value()).isIn(401, 403);
    }

    @Test
    void a09_suspendEmitsStaffSuspendedOnce_withoutStepUpNothingHappens() throws Exception {
        Clinic c = clinic();
        UUID target = seedStaff(c.tenant(), seedRole(c.tenant().id(), "R" + UUID.randomUUID(), false, fullGrant("staff")), "t" + UUID.randomUUID() + "@a.com", phone(), false).id();
        ResponseEntity<Map> no = post("/v1/staff/" + target + "/suspend", c.staffToken(), Map.of());
        assertThat(no.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'iam.staff.suspended.v1'", Integer.class, c.tenant().id())).isZero();
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(c.staffToken());
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        h.set("X-Step-Up-Token", stepUp(c.staffToken()));
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Void> ok = exchange("/v1/staff/" + target + "/suspend", HttpMethod.POST, new HttpEntity<>("{}", h), Void.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        List<String> payloads = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'iam.staff.suspended.v1'", String.class, c.tenant().id());
        assertThat(payloads).hasSize(1);
        assertThat(payloads.get(0)).contains(target.toString()).doesNotContain("@a.com");
        // unknown staff: not a 500
        h.set("X-Step-Up-Token", stepUp(c.staffToken()));
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Map> ghost = exchange("/v1/staff/" + UUID.randomUUID() + "/suspend", HttpMethod.POST, new HttpEntity<>("{}", h), Map.class);
        assertThat(ghost.getStatusCode().value()).isBetween(400, 499);
    }

    @Test
    void a10_lapseAndExpiringEventsOncePerLicence_jobRerunsAreIdempotent() {
        Clinic c = clinic();
        addLicence(c, "clinician", LocalDate.now().minusDays(1));
        addLicence(c, "nurse", LocalDate.now().plusDays(7));
        job.runOnce();
        job.runOnce();
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'organization.licence.lapsed.v1'", Integer.class, c.tenant().id())).isEqualTo(1);
        int exp = su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'organization.licence.expiring.v1'", Integer.class, c.tenant().id());
        assertThat(exp).isEqualTo(1);
        // payload of the lapsed event names ids only
        String p = su().queryForObject("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type = 'organization.licence.lapsed.v1'", String.class, c.tenant().id());
        assertThat(p).contains("licenceId").doesNotContain("N-");
    }

    @Test
    void a11_offerMadeBeforeTheLapseThenChosenAfter_isObserved() {
        Clinic c = clinic();
        ResponseEntity<Map> held = route(c, c.refA(), c.slot(0), Map.of());
        assertThat(held.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) held.getBody().get("appointmentId"));
        ResponseEntity<Map> s = post("/v1/booking-requests/" + id + "/suggest", c.staffToken(), Map.of("slots", List.of(c.slot(2).toString())));
        assertThat(s.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        addLicence(c, "clinician", LocalDate.now().minusDays(1));
        ResponseEntity<Map> tap = post(c.base() + "/booking-offers/" + s.getBody().get("offerId") + "/choose", c.edgeToken(), Map.of("patientRef", c.refA(), "slotStart", c.slot(2).toString()));
        assertThat(tap.getStatusCode().value()).as("no server error: %s", tap.getBody()).isLessThan(500);
        System.out.println("QA-OBSERVATION a11 choose after lapse -> " + tap.getStatusCode() + " " + tap.getBody());
    }

    // ---- ADM-041 ----

    private void rollup(Clinic c, LocalDate day, Object flowN, Object wait, Object d2d, Object consultN, Object consult, Object bookN, Object book, Object etaN, Object etaPct) {
        inTenantTx(c.tenant().id(), () -> jdbc.update("INSERT INTO tenant_daily_metrics (tenant_id, day, flow_n, wait_p50_s, door_to_doctor_p50_s, consult_n, consult_p50_s, booking_response_n, booking_response_p50_s, eta_n, eta_within_range_pct) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?)", c.tenant().id(), java.sql.Date.valueOf(day), flowN, wait, d2d, consultN, consult, bookN, book, etaN, etaPct));
    }

    private Map<String, Object> report(String token, String q) {
        ResponseEntity<Map> r = exchange("/v1/reports/patient-wait-times" + q, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Double> kpis(Map<String, Object> body) {
        Map<String, Double> m = new java.util.LinkedHashMap<>();
        for (Map<String, Object> k : (List<Map<String, Object>>) body.get("kpis")) m.put((String) k.get("key"), ((Number) k.get("value")).doubleValue());
        return m;
    }

    @Test
    @SuppressWarnings("unchecked")
    void w01_w03_weightedMeansRoundHalfUpOneDecimal_unmeasuredFiguresAreAbsentAndZeroDaysNotListed() {
        Clinic c = clinic();
        LocalDate d1 = LocalDate.now().minusDays(10), d2 = d1.plusDays(1), d3 = d1.plusDays(2), d4 = d1.plusDays(3);
        rollup(c, d1, 10, 150, 600, 0, null, 0, null, 4, 0.5);
        rollup(c, d2, 30, 390, null, 0, null, 0, null, 6, 0.8333);
        rollup(c, d3, 0, null, null, 5, 900, 0, null, 0, null);
        rollup(c, d4, 0, null, null, 0, null, 0, null, 0, null);
        Map<String, Object> body = report(c.staffToken(), "?from=" + d1 + "&to=" + d4);
        Map<String, Double> k = kpis(body);
        assertThat(k).containsKeys("wait", "doorToDoctor", "consultTime", "etaAccuracy", "days").doesNotContainKey("bookingResponse");
        assertThat(k.get("wait")).isEqualTo(5.5);          // (150*10 + 390*30) / 40 / 60
        assertThat(k.get("doorToDoctor")).isEqualTo(10.0); // only day 1 measured it
        assertThat(k.get("consultTime")).isEqualTo(15.0);
        assertThat(k.get("etaAccuracy")).isEqualTo(70.0);  // (0.5*4 + 0.8333*6) * 100 / 10 = 69.998 -> 70.0
        assertThat(k.get("days")).isEqualTo(3.0);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("rows");
        assertThat(rows).hasSize(3).extracting(r -> r.get("day")).containsExactly(d1.toString(), d2.toString(), d3.toString());
        assertThat(((Number) rows.get(0).get("wait")).doubleValue()).isEqualTo(2.5);
        assertThat(((Number) rows.get(1).get("etaPct")).doubleValue()).isEqualTo(83.3);
        assertThat(rows.get(1).get("doorToDoctor")).as("not measured that day: null, not 0").isNull();
        assertThat(rows.get(2).get("wait")).isNull();
        assertThat(((Number) rows.get(2).get("consultMin")).doubleValue()).isEqualTo(15.0);
        // half-up: 155 s = 2.583 -> 2.6 ; 165 s = 2.75 -> 2.8 ; 135 s = 2.25 -> 2.3
        rollup(c, d1.minusDays(1), 1, 155, null, 0, null, 0, null, 0, null);
        rollup(c, d1.minusDays(2), 1, 165, null, 0, null, 0, null, 0, null);
        rollup(c, d1.minusDays(3), 1, 135, null, 0, null, 0, null, 0, null);
        List<Map<String, Object>> r2 = (List<Map<String, Object>>) report(c.staffToken(), "?from=" + d1.minusDays(3) + "&to=" + d1.minusDays(1)).get("rows");
        assertThat(r2).extracting(r -> ((Number) r.get("wait")).doubleValue()).containsExactly(2.3, 2.8, 2.6);
    }

    @Test
    @SuppressWarnings("unchecked")
    void w02_w04_w05_w06_emptyRangeValidationPermissionAndTenantIsolation() {
        Clinic c = clinic();
        Clinic other = clinic();
        LocalDate d = LocalDate.now().minusDays(5);
        rollup(other, d, 10, 600, 600, 0, null, 0, null, 0, null);
        Map<String, Object> empty = report(c.staffToken(), "?from=" + d + "&to=" + d);
        assertThat(kpis(empty)).containsOnlyKeys("days").containsEntry("days", 0.0);
        assertThat((List<?>) empty.get("rows")).isEmpty();

        assertThat(exchange("/v1/reports/patient-wait-times?from=" + d + "&to=" + d.minusDays(1), HttpMethod.GET, authed(c.staffToken()), Map.class).getStatusCode().value()).isBetween(400, 422);
        assertThat(exchange("/v1/reports/patient-wait-times?from=notadate", HttpMethod.GET, authed(c.staffToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/reports/patient-wait-times?from=" + d.minusDays(400) + "&to=" + d, HttpMethod.GET, authed(c.staffToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/reports/patient-wait-timez", HttpMethod.GET, authed(c.staffToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/reports/patient-wait-times", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        UUID noReports = seedRole(c.tenant().id(), "NoRep", false, fullGrant("queue"));
        String t = loginAndGetAccessToken(seedStaff(c.tenant(), noReports, "nr" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(exchange("/v1/reports/patient-wait-times", HttpMethod.GET, authed(t), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // the other clinic's own owner sees its own data only
        assertThat(kpis(report(other.staffToken(), "?from=" + d + "&to=" + d)).get("wait")).isEqualTo(10.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void w07_pagingOverMoreThanOnePageOfDays() {
        Clinic c = clinic();
        LocalDate start = LocalDate.now().minusDays(70);
        for (int i = 0; i < 60; i++) rollup(c, start.plusDays(i), 1, 60, null, 0, null, 0, null, 0, null);
        Map<String, Object> p1 = report(c.staffToken(), "?from=" + start + "&to=" + start.plusDays(59));
        assertThat((List<?>) p1.get("rows")).hasSize(50);
        assertThat(p1.get("nextCursor")).isNotNull();
        assertThat(kpis(p1).get("days")).isEqualTo(60.0);
        Map<String, Object> p2 = report(c.staffToken(), "?from=" + start + "&to=" + start.plusDays(59) + "&cursor=" + p1.get("nextCursor"));
        assertThat((List<?>) p2.get("rows")).hasSize(10);
        assertThat(p2.get("nextCursor")).isNull();
        assertThat(exchange("/v1/reports/patient-wait-times?cursor=zzz", HttpMethod.GET, authed(c.staffToken()), Map.class).getStatusCode().value()).isLessThan(500);
    }

    @Test
    void w08_overviewTilesLinkToTheNewReport() throws Exception {
        Path f = Path.of("..", "frontend", "apps", "staff-web", "app", "(clinic)", "overview", "flowOverviewModel.ts");
        assertThat(Files.exists(f)).as(f.toAbsolutePath().toString()).isTrue();
        String src = Files.readString(f);
        for (String code : List.of("wait", "door_to_doctor", "consult", "eta_accuracy", "booking_response")) {
            assertThat(src).as("tile %s", code).containsPattern(code + ":\\s*\"patient-wait-times\"");
        }
        assertThat(new ArrayList<>(List.of(src)).get(0)).doesNotContain("/v1/reports/undefined");
    }
}
