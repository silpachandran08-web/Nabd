package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-014: slot types on sessions (sick / well), the desk override with a reason, and the doctor directory filters. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Acc014SlotTypesApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(9100);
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
        SeededStaff doctor = seedStaff(tenant, seedFullAccessRole(tenant.id()), "acc14" + n + "@a.com", "+9195" + (4000000 + n), false);
        String token = loginAndGetAccessToken(doctor);
        LocalDate day = LocalDate.now(ZONE).plusDays(1);
        Map<String, Object> body = new HashMap<>(Map.of("dayOfWeek", day.getDayOfWeek().getValue() % 7, "startTime", "00:00:00", "endTime", "23:59:00", "slotMinutes", 15));
        ResponseEntity<Map> h = exchange("/v1/doctors/" + doctor.id() + "/working-hours", HttpMethod.POST, authedJsonBody(token, body), Map.class);
        assertThat(h.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return new Ctx(tenant, doctor, token, day, (String) h.getBody().get("id"));
    }

    private ResponseEntity<Map> type(Ctx c, String code) {
        return exchange("/v1/slot-types", HttpMethod.POST, authedJsonBody(c.token, Map.of("code", code, "labels", Map.of("en", code), "colour", "#3366cc")), Map.class);
    }

    private void wellMorning(Ctx c) {
        assertThat(type(c, "well").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(type(c, "sick").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<List> r = exchange("/v1/doctors/" + c.doctor.id() + "/working-hours/" + c.hoursId + "/slot-type-rules", HttpMethod.PUT,
                authedJsonBody(c.token, Map.of("rules", List.of(Map.of("slotType", "well", "fromMinute", 600, "toMinute", 720)))), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> book(Ctx c, String hhmm, String slotType, String override) {
        ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token, Map.of(
                "name", UUID.randomUUID().toString().replace("-", "").substring(0, 10) + " Zq", "phone", "+91996" + (4000000 + SEQ.incrementAndGet()),
                "dob", "1990-05-05", "gender", "female")), Map.class);
        Map<String, Object> body = new HashMap<>(Map.of("doctorId", c.doctor.id().toString(), "patientId", p.getBody().get("id"), "startTime", c.at(hhmm).toString()));
        if (slotType != null) body.put("slotType", slotType);
        if (override != null) body.put("slotTypeOverrideReason", override);
        return exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(c.token, body), Map.class);
    }

    @Test
    void wellSessionOffersOnlyWellAndSickIsRefused() {
        Ctx c = ctx();
        wellMorning(c);
        ResponseEntity<Map> sick = book(c, "10:00", "sick", null);
        assertThat(sick.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sick.getBody().get("code")).isEqualTo("SLOT_TYPE_MISMATCH");
        assertThat(book(c, "10:15", null, null).getBody().get("code")).isEqualTo("SLOT_TYPE_REQUIRED");
        assertThat(book(c, "12:00", "sick", null).getStatusCode()).isEqualTo(HttpStatus.CREATED); // 12:00 is outside the typed range: untyped
        ResponseEntity<Map> well = book(c, "10:30", "well", null);
        assertThat(well.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.tenant.id(), () -> jdbc.queryForObject("SELECT slot_type_code FROM appointments WHERE id = ?::uuid", String.class, well.getBody().get("id"))))
                .isEqualTo("well");
        assertThat(book(c, "10:45", "nope", null).getBody().get("code")).isEqualTo("UNKNOWN_SLOT_TYPE");
    }

    @Test
    void deskOverrideNeedsAReasonAndIsAudited() {
        Ctx c = ctx();
        wellMorning(c);
        assertThat(book(c, "11:00", "sick", "  ").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(book(c, "11:00", "sick", "Baby is unwell, no other slot today").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.tenant.id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'schedule.slot_type_override'", Integer.class))).isEqualTo(1);
    }

    @Test
    void duplicateCodeIs409AndBadRulesAre400() {
        Ctx c = ctx();
        assertThat(type(c, "well").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> dup = type(c, "well");
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dup.getBody().get("code")).isEqualTo("CODE_EXISTS");
        ResponseEntity<Map> bad = exchange("/v1/doctors/" + c.doctor.id() + "/working-hours/" + c.hoursId + "/slot-type-rules", HttpMethod.PUT,
                authedJsonBody(c.token, Map.of("rules", List.of(Map.of("slotType", "well", "fromMinute", 700, "toMinute", 600)))), Map.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void directoryFiltersByLanguageSlotTypeAndSpecialty() {
        Ctx c = ctx();
        wellMorning(c);
        ResponseEntity<Map> prof = exchange("/v1/doctors/" + c.doctor.id() + "/directory-profile", HttpMethod.PUT,
                authedJsonBody(c.token, Map.of("languages", List.of("kn", "en"), "gender", "female")), Map.class);
        assertThat(prof.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prof.getBody().get("gender")).isEqualTo("female"); // the attribute exists; no filter is offered for it
        assertThat(ids(c, "?language=kn")).contains(c.doctor.id().toString());
        assertThat(ids(c, "?language=ta")).doesNotContain(c.doctor.id().toString());
        assertThat(ids(c, "?slotType=well")).contains(c.doctor.id().toString());
        assertThat(ids(c, "?slotType=procedure")).doesNotContain(c.doctor.id().toString());
        assertThat(ids(c, "?specialty=paediatrics")).doesNotContain(c.doctor.id().toString());
        Map item = (Map) ((List) exchange("/v1/doctors?language=kn", HttpMethod.GET, authed(c.token), Map.class).getBody().get("items")).get(0);
        assertThat((List) item.get("slotTypes")).containsExactly("well");
        assertThat((List) item.get("languages")).containsExactlyInAnyOrder("kn", "en");
        // another clinic sees none of this
        Ctx other = ctx();
        assertThat(ids(other, "?language=kn")).doesNotContain(c.doctor.id().toString());
    }

    private List<String> ids(Ctx c, String query) {
        ResponseEntity<Map> r = exchange("/v1/doctors" + query, HttpMethod.GET, authed(c.token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return ((List<Map>) r.getBody().get("items")).stream().map(m -> (String) m.get("id")).toList();
    }
}
