package com.nabd.hms.queue;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B for ACC-014: permission denial, validation, cross-tenant, override audit, bad input. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW5QaBSlotTypeApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(71000);
    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    private record Ctx(SeededTenant tenant, SeededStaff doctor, String token, LocalDate day, String hoursId) {
        Instant at(String hhmm) {
            return day.atTime(java.time.LocalTime.parse(hhmm)).atZone(ZONE).toInstant();
        }
    }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = ? WHERE id = ?", ZONE.getId(), tenant.id());
        int n = SEQ.incrementAndGet();
        SeededStaff doctor = seedStaff(tenant, seedFullAccessRole(tenant.id()), "qbacc" + n + "@a.com", "+9195" + (5000000 + n), false);
        String token = loginAndGetAccessToken(doctor);
        LocalDate day = LocalDate.now(ZONE).plusDays(1);
        Map<String, Object> body = new HashMap<>(Map.of("dayOfWeek", day.getDayOfWeek().getValue() % 7, "startTime", "00:00:00", "endTime", "23:59:00", "slotMinutes", 15));
        ResponseEntity<Map> h = exchange("/v1/doctors/" + doctor.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, body), Map.class);
        assertThat(h.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return new Ctx(tenant, doctor, token, day, (String) h.getBody().get("id"));
    }

    private String viewerToken(Ctx c) {
        UUID role = seedRole(c.tenant.id(), "Viewer", false, new ModuleGrant("patients", true, false, false, false, false, false, false));
        return loginAndGetAccessToken(seedStaff(c.tenant, role, "qbv" + SEQ.incrementAndGet() + "@a.com", "+9195" + (6000000 + SEQ.get()), false));
    }

    private ResponseEntity<Map> type(String token, String code) {
        return exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(token, Map.of("code", code, "labels", Map.of("en", code), "colour", "#3366cc")), Map.class);
    }

    private ResponseEntity<Map> rulesOld(Ctx c, String token, String doctorId, String hoursId, List<Map<String, Object>> rules) {
        return exchange("/v1/doctors/" + doctorId + "/working-hours/" + hoursId + "/slot-type-rules", HttpMethod.PUT, authedJsonBody(token, Map.of("rules", rules)), Map.class);
    }

    private ResponseEntity<Map> rules(Ctx c, String token, String doctorId, String hoursId, List<Map<String, Object>> rules) {
        ResponseEntity<String> r = exchange("/v1/doctors/" + doctorId + "/working-hours/" + hoursId + "/slot-type-rules", HttpMethod.PUT, authedJsonBody(token, Map.of("rules", rules)), String.class);
        Map body = null;
        try {
            if (r.getBody() != null && r.getBody().startsWith("{")) body = objectMapper.readValue(r.getBody(), Map.class);
        } catch (Exception e) { /* body not a map */ }
        return ResponseEntity.status(r.getStatusCode()).body(body == null ? new HashMap() : body);
    }

    private void wellMorning(Ctx c) {
        assertThat(type(c.token, "well").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(type(c.token, "sick").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<List> r = exchange("/v1/doctors/" + c.doctor.id() + "/working-hours/" + c.hoursId + "/slot-type-rules", HttpMethod.PUT,
                authedJsonBody(c.token, Map.of("rules", List.of(Map.of("slotType", "well", "fromMinute", 600, "toMinute", 720)))), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> book(Ctx c, String hhmm, String slotType, String override) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token, Map.of("name", UUID.randomUUID().toString().replace("-", "").substring(0, 10) + " Zq",
                "phone", "+91996" + (4000000 + SEQ.incrementAndGet()), "dob", "1990-05-05", "gender", "female")), Map.class);
        assertThat(p.getStatusCode()).as("patient %s", p.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> body = new HashMap<>(Map.of("doctorId", c.doctor.id().toString(), "patientId", p.getBody().get("id"), "startTime", c.at(hhmm).toString()));
        if (slotType != null) body.put("slotType", slotType);
        if (override != null) body.put("slotTypeOverrideReason", override);
        return exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(c.token, body), Map.class);
    }

    // QB-A1 permission denial: no setup:edit / queue:view
    @Test
    void qbA1_userWithoutPermissionIsRefused() {
        Ctx c = ctx();
        String v = viewerToken(c);
        assertThat(type(v, "well").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/slot-types", HttpMethod.GET, authed(v), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/doctors", HttpMethod.GET, authed(v), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rules(c, v, c.doctor.id().toString(), c.hoursId, List.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/doctors/" + c.doctor.id() + "/directory-profile", HttpMethod.PUT, authedJsonBody(v, Map.of("languages", List.of("en"))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/slot-types", HttpMethod.GET, null, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // QB-A2 validation of slot type bodies
    @Test
    void qbA2_invalidSlotTypeBodiesAre400Not500() {
        Ctx c = ctx();
        for (String code : new String[]{"", " ", "Well", "has space", "a".repeat(31), "x;drop", "../x", "wëll"}) {
            ResponseEntity<Map> r = type(c.token, code);
            assertThat(r.getStatusCode()).as("code '%s'", code).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        for (String colour : new String[]{"red", "#12345", "javascript:alert(1)", "#GGGGGG", "#1234567"}) {
            ResponseEntity<Map> r = exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(c.token, Map.of("code", "okc" + SEQ.incrementAndGet(), "colour", colour)), Map.class);
            assertThat(r.getStatusCode()).as("colour '%s'", colour).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        ResponseEntity<Map> longLabel = exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(c.token, Map.of("code", "lbl", "labels", Map.of("en", "x".repeat(61)))), Map.class);
        assertThat(longLabel.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(c.token, Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(c.token, "[1,2"), Map.class).getStatusCode().is4xxClientError()).isTrue();
        // minimal body (no labels, no colour) is accepted or cleanly refused, never 500
        ResponseEntity<Map> minimal = exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(c.token, Map.of("code", "minimal")), Map.class);
        assertThat(minimal.getStatusCode().is5xxServerError()).as("minimal body %s", minimal.getBody()).isFalse();
        if (minimal.getStatusCode() == HttpStatus.CREATED) {
            ResponseEntity<List> list = exchange("/v1/slot-types", HttpMethod.GET, authed(c.token), List.class);
            assertThat(list.getStatusCode()).as("list after a label-less create").isEqualTo(HttpStatus.OK);
        }
    }

    // QB-A3 rules validation and boundaries
    @Test
    void qbA3_ruleValidationAndBoundaries() {
        Ctx c = ctx();
        wellMorning(c);
        String d = c.doctor.id().toString();
        assertThat(rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "ghost", "fromMinute", 0, "toMinute", 60))).getBody().get("code")).isEqualTo("UNKNOWN_SLOT_TYPE");
        assertThat(rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "well", "fromMinute", -1, "toMinute", 60))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "well", "fromMinute", 0, "toMinute", 1441))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "well", "fromMinute", 60, "toMinute", 60))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "well", "fromMinute", 60))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        List<Map<String, Object>> tooMany = new ArrayList<>();
        for (int i = 0; i < 21; i++) tooMany.add(Map.of("slotType", "well", "fromMinute", i, "toMinute", i + 1));
        assertThat(rules(c, c.token, d, c.hoursId, tooMany).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // overlapping rules for different types: must not 500
        ResponseEntity<Map> overlap = rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "well", "fromMinute", 600, "toMinute", 720), Map.of("slotType", "sick", "fromMinute", 660, "toMinute", 780)));
        assertThat(overlap.getStatusCode().is5xxServerError()).as("overlap %s", overlap.getBody()).isFalse();
        // duplicate identical rule must not 500
        ResponseEntity<Map> dup = rules(c, c.token, d, c.hoursId, List.of(Map.of("slotType", "well", "fromMinute", 600, "toMinute", 720), Map.of("slotType", "well", "fromMinute", 600, "toMinute", 720)));
        assertThat(dup.getStatusCode().is5xxServerError()).as("duplicate rule %s", dup.getBody()).isFalse();
        // unknown doctor / unknown hours id
        assertThat(rules(c, c.token, UUID.randomUUID().toString(), c.hoursId, List.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rules(c, c.token, d, UUID.randomUUID().toString(), List.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // clearing the rules makes the session untyped again
        assertThat(rules(c, c.token, d, c.hoursId, List.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(book(c, "10:00", null, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // QB-A4 cross tenant
    @Test
    void qbA4_anotherClinicCannotTouchRulesProfilesOrSeeTypes() {
        Ctx a = ctx();
        Ctx b = ctx();
        wellMorning(a);
        assertThat(rules(b, b.token, a.doctor.id().toString(), a.hoursId, List.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rules(b, b.token, b.doctor.id().toString(), a.hoursId, List.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/doctors/" + a.doctor.id() + "/directory-profile", HttpMethod.PUT, authedJsonBody(b.token, Map.of("languages", List.of("en"))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<List> list = exchange("/v1/slot-types", HttpMethod.GET, authed(b.token), List.class);
        assertThat(list.getBody()).isEmpty();
        // the same code in another clinic is not a conflict
        assertThat(type(b.token, "well").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // clinic A's rules are intact
        assertThat(book(a, "10:00", "sick", null).getBody().get("code")).isEqualTo("SLOT_TYPE_MISMATCH");
        // B booking a type A defined for B's doctor: unknown in B
        assertThat(book(b, "10:00", "sick", null).getBody().get("code")).isEqualTo("UNKNOWN_SLOT_TYPE");
    }

    // QB-A5 override: reason required, audited with reason, boundary of session range, huge reason
    @Test
    void qbA5_overrideBoundariesAndAudit() {
        Ctx c = ctx();
        wellMorning(c);
        // minute 599 untyped (allowed), 600 typed, 719 typed, 720 untyped
        assertThat(book(c, "09:45", "sick", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(book(c, "10:00", "sick", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(book(c, "11:45", "sick", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(book(c, "12:00", "sick", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // override with no slotType at all stays refused
        assertThat(book(c, "10:15", null, "reason given but no type").getBody().get("code")).isEqualTo("SLOT_TYPE_REQUIRED");
        // override on a matching type writes no override audit
        assertThat(book(c, "10:30", "well", "unneeded reason").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.tenant.id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'schedule.slot_type_override'", Integer.class))).isZero();
        // override audited with reason
        ResponseEntity<Map> o = book(c, "11:00", "sick", "Infant with fever");
        assertThat(o.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String after = inTenantTx(c.tenant.id(), () -> jdbc.queryForObject("SELECT after::text FROM audit_log WHERE action = 'schedule.slot_type_override'", String.class));
        assertThat(after).contains("Infant with fever").contains("sick");
        // a very long reason must not 500 (audit / column limits)
        ResponseEntity<Map> huge = book(c, "11:15", "sick", "r".repeat(20000));
        assertThat(huge.getStatusCode().is5xxServerError()).as("20k reason -> %s", huge.getStatusCode()).isFalse();
    }

    // QB-A6 directory profile and filters: bad input
    @Test
    void qbA6_directoryBadInput() {
        Ctx c = ctx();
        String url = "/v1/doctors/" + c.doctor.id() + "/directory-profile";
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("gender", "other"), Map.of("languages", List.of("english")), Map.of("languages", List.of("EN")),
                Map.of("languages", List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k")))) {
            assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.token, bad), Map.class).getStatusCode()).as("%s", bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(exchange("/v1/doctors/" + UUID.randomUUID() + "/directory-profile", HttpMethod.PUT, authedJsonBody(c.token, Map.of("languages", List.of("en"))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // PATCH-like partial: an empty body must not wipe or 500
        assertThat(exchange(url, HttpMethod.PUT, authedJsonBody(c.token, Map.of("languages", List.of("kn"), "gender", "male")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> empty = exchange(url, HttpMethod.PUT, authedJsonBody(c.token, Map.of()), Map.class);
        assertThat(empty.getStatusCode().is5xxServerError()).isFalse();
        for (String q : new String[]{"?language=%27", "?specialty=%25", "?slotType=%00", "?language=" + "x".repeat(500), "?language=&specialty=&slotType="}) {
            ResponseEntity<Map> r = exchange("/v1/doctors" + q, HttpMethod.GET, authed(c.token), Map.class);
            assertThat(r.getStatusCode()).as("query %s", q.length() > 40 ? q.substring(0, 40) : q).isEqualTo(HttpStatus.OK);
        }
        assertThat(exchange("/v1/doctors", HttpMethod.GET, authed(c.token), Map.class).getBody().get("items")).isNotNull();
    }

    // QB-A7 the directory must not expose a gender filter (KSA) and must not leak gender in the list
    @Test
    void qbA7_noGenderFilterOrFieldInDoctorList() {
        Ctx c = ctx();
        exchange("/v1/doctors/" + c.doctor.id() + "/directory-profile", HttpMethod.PUT, authedJsonBody(c.token, Map.of("languages", List.of("en"), "gender", "female")), Map.class);
        ResponseEntity<Map> filtered = exchange("/v1/doctors?gender=male", HttpMethod.GET, authed(c.token), Map.class);
        List<Map> items = (List<Map>) filtered.getBody().get("items");
        assertThat(items.stream().map(m -> (String) m.get("id"))).as("gender query param must be ignored").contains(c.doctor.id().toString());
        for (Map m : items) assertThat(m).doesNotContainKey("gender");
    }

    // QB-A8 the typed-session check must not be bypassed by the other booking paths (recorded; engineer says reschedule/waitlist are not typed)
    @Test
    void qbA8_rescheduleIntoTypedSessionWithoutOverride() {
        Ctx c = ctx();
        wellMorning(c);
        ResponseEntity<Map> ok = book(c, "12:00", "sick", null);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) ok.getBody().get("id");
        ResponseEntity<Map> moved = exchange("/v1/appointments/" + id + "/reschedule", HttpMethod.POST,
                authedJsonBody(c.token, Map.of("newStartTime", c.at("10:00").toString())), Map.class);
        // recorded only: a 2xx here means the well-only session can receive a sick patient by reschedule (spec AC1 says 'refused')
        System.out.println("QB-A8 reschedule into well-only session -> " + moved.getStatusCode() + " " + moved.getBody());
        assertThat(moved.getStatusCode().is5xxServerError()).isFalse();
    }
}
