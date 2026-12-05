package com.nabd.hms.queue;

import com.nabd.hms.support.ConcurrencyHarness;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Independent QA of ACC-046 (atomic sibling group booking). Cases A-01..A-16 in auto-w13-qa-a-testcases.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Acc046QaTest extends BookingRequestTestBase {

    private Map<String, Object> body(Clinic c, List<Map<String, Object>> members) {
        Map<String, Object> b = new HashMap<>();
        b.put("doctorId", c.doctorId().toString());
        b.put("channel", "whatsapp");
        b.put("members", members);
        return b;
    }

    private static Map<String, Object> m(String ref, Instant slot) {
        Map<String, Object> x = new HashMap<>();
        x.put("patientRef", ref);
        x.put("slotStart", slot == null ? null : slot.toString());
        return x;
    }

    private ResponseEntity<Map> group(Clinic c, Map<String, Object> body) {
        return post(c.base() + "/booking-requests/group", c.edgeToken(), body);
    }

    private ResponseEntity<Map> pair(Clinic c, int first) {
        return group(c, body(c, List.of(m(c.refA(), c.slot(first)), m(c.refB(), c.slot(first + 1)))));
    }

    private String third(Clinic c) {
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.staffToken(), Map.of("name", "Chitra Nair", "phone", phone(), "dob", "1992-01-01", "gender", "female")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        return inTenantTx(c.tenant().id(), () -> patientRefs.refFor(id));
    }

    private int appts(Clinic c) {
        return su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ?", Integer.class, c.tenant().id());
    }

    @Test
    void a01_three_siblings_book_adjacent_in_one_group() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        String ref3 = third(c);
        ResponseEntity<Map> r = group(c, body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1)), m(ref3, c.slot(2)))));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("status", "CONFIRMED");
        List<Map<String, Object>> rows = su().queryForList("SELECT start_time, end_time, status FROM appointments WHERE booking_group_id = ?::uuid ORDER BY start_time", r.getBody().get("bookingGroupId"));
        assertThat(rows).hasSize(3);
        for (int i = 0; i < 2; i++) {
            assertThat(((Timestamp) rows.get(i).get("end_time")).toInstant()).isEqualTo(((Timestamp) rows.get(i + 1).get("start_time")).toInstant());
        }
        assertThat(events(c, "scheduling.appointment.booked.v1")).hasSize(3);
    }

    @Test
    void a02_member_count_boundaries() {
        Clinic c = clinic();
        List<Map<String, Object>> seven = new ArrayList<>();
        for (int i = 0; i < 7; i++) seven.add(m("ref" + i, c.slot(i)));
        assertThat(group(c, body(c, seven)).getStatusCode()).as("7 members").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(group(c, body(c, List.of(m(c.refA(), c.slot(0))))).getStatusCode()).as("1 member").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(group(c, body(c, List.of())).getStatusCode()).as("0 members").isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> noMembers = body(c, List.of());
        noMembers.put("members", null);
        assertThat(group(c, noMembers).getStatusCode()).as("null members").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(appts(c)).isZero();
    }

    @Test
    void a03_bad_input_is_4xx_and_books_nothing() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        Map<String, Object> badChannel = body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1))));
        badChannel.put("channel", "carrier-pigeon");
        assertThat(group(c, badChannel).getStatusCode()).as("channel").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(group(c, body(c, List.of(m(c.refA(), c.slot(1)), m(c.refB(), c.slot(0))))).getStatusCode().is4xxClientError()).as("descending").isTrue();
        Instant past = Instant.now().minusSeconds(3 * 3600);
        assertThat(group(c, body(c, List.of(m(c.refA(), past), m(c.refB(), past.plusSeconds(900))))).getStatusCode().is4xxClientError()).as("past").isTrue();
        assertThat(group(c, body(c, List.of(m(c.refA(), c.slot(0).plusSeconds(420)), m(c.refB(), c.slot(1).plusSeconds(420))))).getStatusCode().is4xxClientError()).as("off grid").isTrue();
        Instant noHours = c.slot(0).plusSeconds(86400L);
        assertThat(group(c, body(c, List.of(m(c.refA(), noHours), m(c.refB(), noHours.plusSeconds(900))))).getStatusCode().is4xxClientError()).as("day without working hours").isTrue();
        Map<String, Object> noDoctor = body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1))));
        noDoctor.remove("doctorId");
        assertThat(group(c, noDoctor).getStatusCode()).as("no doctor").isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> ghost = body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1))));
        ghost.put("doctorId", UUID.randomUUID().toString());
        assertThat(group(c, ghost).getStatusCode().is4xxClientError()).as("unknown doctor").isTrue();
        assertThat(group(c, body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), null)))).getStatusCode()).as("null slot").isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> badTime = body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1))));
        ((Map) ((List) badTime.get("members")).get(1)).put("slotStart", "tomorrow-ish");
        assertThat(group(c, badTime).getStatusCode()).as("unparseable slot").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(group(c, body(c, List.of(m(" ", c.slot(0)), m(c.refB(), c.slot(1))))).getStatusCode()).as("blank ref").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(appts(c)).isZero();
    }

    @Test
    void a04_all_or_none_when_the_last_member_cannot_be_booked() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        String ref3 = third(c);
        su().update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,'scheduled')",
                c.tenant().id(), c.patientA(), c.doctorId(), Timestamp.from(c.slot(2)), Timestamp.from(c.slot(3)));
        ResponseEntity<Map> r = group(c, body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1)), m(ref3, c.slot(2)))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(appts(c)).as("only the blocker").isEqualTo(1);
        // nextAdjacent offers three consecutive free slots
        List<String> next = (List<String>) r.getBody().get("nextAdjacent");
        assertThat(next).hasSize(3);
        for (int i = 0; i < 2; i++) {
            assertThat(Instant.parse(next.get(i + 1))).isEqualTo(Instant.parse(next.get(i)).plusSeconds(900));
        }
        assertThat(Instant.parse(next.get(0))).isAfterOrEqualTo(c.slot(3));
        // the unknown last child leaves nothing behind either
        assertThat(group(c, body(c, List.of(m(c.refA(), c.slot(5)), m(c.refB(), c.slot(6)), m("not-a-child", c.slot(7))))).getStatusCode().is4xxClientError()).isTrue();
        assertThat(appts(c)).isEqualTo(1);
        assertThat(events(c, "scheduling.appointment.booked.v1")).isEmpty();
    }

    @Test
    void a05_a_group_over_the_daily_auto_cap_goes_to_review_as_a_whole() {
        Clinic c = clinic();
        setPolicy(c, "auto", 1, 10);
        ResponseEntity<Map> r = pair(c, 0);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("status", "REQUESTED");
        assertThat(su().queryForList("SELECT status FROM appointments WHERE booking_group_id = ?::uuid", String.class, r.getBody().get("bookingGroupId"))).containsExactly("requested", "requested");
        Clinic d = clinic();
        setPolicy(d, "auto", 2, 10);
        assertThat(pair(d, 0).getBody()).containsEntry("status", "CONFIRMED");
        assertThat(pair(d, 4).getBody()).as("cap reached by the first group").containsEntry("status", "REQUESTED");
    }

    @Test
    void a06_only_staff_who_may_book_can_accept_and_only_in_their_own_clinic() {
        Clinic c = clinic();
        Clinic other = clinic();
        setPolicy(c, "hybrid", 40, 10);
        ResponseEntity<Map> r = pair(c, 0);
        UUID card = UUID.fromString((String) ((List<Map<String, Object>>) r.getBody().get("appointments")).get(0).get("appointmentId"));
        assertThat(post("/v1/booking-requests/" + card + "/accept", viewerToken(c), Map.of()).getStatusCode()).as("viewer without queue:create").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post("/v1/booking-requests/" + card + "/accept", other.staffToken(), Map.of()).getStatusCode()).as("other clinic").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post("/v1/booking-requests/" + card + "/decline", other.staffToken(), Map.of("reasonCode", "doctor_unavailable")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(su().queryForList("SELECT status FROM appointments WHERE booking_group_id = ?::uuid", String.class, r.getBody().get("bookingGroupId"))).containsExactly("requested", "requested");
        List<Map<String, Object>> otherItems = (List<Map<String, Object>>) exchange("/v1/booking-requests", HttpMethod.GET, authed(other.staffToken()), Map.class).getBody().get("items");
        assertThat(otherItems).isEmpty();
    }

    @Test
    void a07_a_declined_group_cannot_be_accepted_and_an_accepted_one_not_twice() {
        Clinic c = clinic();
        setPolicy(c, "hybrid", 40, 10);
        ResponseEntity<Map> r = pair(c, 0);
        UUID card = UUID.fromString((String) ((List<Map<String, Object>>) r.getBody().get("appointments")).get(0).get("appointmentId"));
        UUID mate = UUID.fromString((String) ((List<Map<String, Object>>) r.getBody().get("appointments")).get(1).get("appointmentId"));
        assertThat(post("/v1/booking-requests/" + card + "/decline", c.staffToken(), Map.of("reasonCode", "doctor_unavailable")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("/v1/booking-requests/" + card + "/accept", c.staffToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(post("/v1/booking-requests/" + mate + "/accept", c.staffToken(), Map.of()).getStatusCode()).as("the sibling row too").isEqualTo(HttpStatus.CONFLICT);
        assertThat(su().queryForList("SELECT status FROM appointments WHERE booking_group_id = ?::uuid", String.class, r.getBody().get("bookingGroupId"))).containsExactly("declined", "declined");
        ResponseEntity<Map> r2 = pair(c, 4);
        UUID card2 = UUID.fromString((String) ((List<Map<String, Object>>) r2.getBody().get("appointments")).get(0).get("appointmentId"));
        assertThat(post("/v1/booking-requests/" + card2 + "/accept", c.staffToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("/v1/booking-requests/" + card2 + "/accept", c.staffToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(post("/v1/booking-requests/" + card2 + "/decline", c.staffToken(), Map.of("reasonCode", "doctor_unavailable")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(events(c, "scheduling.appointment.booked.v1")).as("two bookings, once").hasSize(2);
    }

    @Test
    void a08_idempotency_key_replays_and_conflicts() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1))));
        ResponseEntity<Map> one = exchange(c.base() + "/booking-requests/group", HttpMethod.POST, authedJsonBodyWithHeader(c.edgeToken(), "Idempotency-Key", key, b), Map.class);
        ResponseEntity<Map> two = exchange(c.base() + "/booking-requests/group", HttpMethod.POST, authedJsonBodyWithHeader(c.edgeToken(), "Idempotency-Key", key, b), Map.class);
        assertThat(one.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(two.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(two.getBody().get("bookingGroupId")).isEqualTo(one.getBody().get("bookingGroupId"));
        assertThat(appts(c)).isEqualTo(2);
        Map<String, Object> other = body(c, List.of(m(c.refA(), c.slot(4)), m(c.refB(), c.slot(5))));
        assertThat(exchange(c.base() + "/booking-requests/group", HttpMethod.POST, authedJsonBodyWithHeader(c.edgeToken(), "Idempotency-Key", key, other), Map.class).getStatusCode().value()).isEqualTo(422);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(c.edgeToken());
        assertThat(exchange(c.base() + "/booking-requests/group", HttpMethod.POST, new HttpEntity<>(jsonBody(other).getBody(), h), Map.class).getStatusCode()).as("no key").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(appts(c)).isEqualTo(2);
    }

    @Test
    void a09_identity_and_tenant_boundaries() {
        Clinic c = clinic();
        Clinic other = clinic();
        setPolicy(c, "auto", 40, 10);
        Map<String, Object> b = body(c, List.of(m(c.refA(), c.slot(0)), m(c.refB(), c.slot(1))));
        assertThat(post(c.base() + "/booking-requests/group", other.edgeToken(), b).getStatusCode()).as("edge token of another clinic").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(c.base() + "/booking-requests/group", c.staffToken(), b).getStatusCode().value()).as("staff user token").isIn(401, 403);
        assertThat(exchange(c.base() + "/booking-requests/group", HttpMethod.POST, jsonBody(b), Map.class).getStatusCode()).as("no token").isEqualTo(HttpStatus.UNAUTHORIZED);
        // a child of the other clinic cannot be booked through this clinic
        Map<String, Object> mixed = body(c, List.of(m(c.refA(), c.slot(0)), m(other.refA(), c.slot(1))));
        assertThat(post(c.base() + "/booking-requests/group", c.edgeToken(), mixed).getStatusCode().is4xxClientError()).isTrue();
        // this clinic's doctor cannot be used from the other clinic's path
        Map<String, Object> viaOther = body(c, List.of(m(other.refA(), other.slot(0)), m(other.refB(), other.slot(1))));
        assertThat(post(other.base() + "/booking-requests/group", other.edgeToken(), viaOther).getStatusCode().is4xxClientError()).isTrue();
        assertThat(appts(c) + appts(other)).isZero();
    }

    @Test
    void a10_identical_racing_groups_book_one_whole_group() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        List<ResponseEntity<Map>> rs = ConcurrencyHarness.race(List.of(() -> pair(c, 0), () -> pair(c, 0), () -> pair(c, 0)));
        assertThat(rs.stream().map(x -> x.getStatusCode().value()).sorted().toList()).containsExactly(201, 409, 409);
        assertThat(appts(c)).isEqualTo(2);
    }

    @Test
    void a11_freed_slots_can_be_rebooked_and_a_hybrid_member_cancel_does_not_resurrect() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        ResponseEntity<Map> r = pair(c, 0);
        List<Map<String, Object>> a = (List<Map<String, Object>>) r.getBody().get("appointments");
        assertThat(post("/v1/appointments/" + a.get(0).get("appointmentId") + "/cancel", c.staffToken(), Map.of("reasonCode", "illness")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("/v1/appointments/" + a.get(1).get("appointmentId") + "/cancel", c.staffToken(), Map.of("reasonCode", "illness")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pair(c, 0).getStatusCode()).as("both slots free again").isEqualTo(HttpStatus.CREATED);
        Clinic h = clinic();
        setPolicy(h, "hybrid", 40, 10);
        ResponseEntity<Map> hr = pair(h, 0);
        List<Map<String, Object>> ha = (List<Map<String, Object>>) hr.getBody().get("appointments");
        // a held (requested) member is not cancellable through /appointments/{id}/cancel (404: only scheduled ones are); cancel it as the DB would after a clinic-side withdrawal
        assertThat(post("/v1/appointments/" + ha.get(1).get("appointmentId") + "/cancel", h.staffToken(), Map.of("reasonCode", "illness")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        su().update("UPDATE appointments SET status = 'cancelled' WHERE id = ?::uuid", ha.get(1).get("appointmentId").toString());
        ResponseEntity<Map> acc = post("/v1/booking-requests/" + ha.get(0).get("appointmentId") + "/accept", h.staffToken(), Map.of());
        assertThat(acc.getStatusCode().is5xxServerError()).as("%s", acc.getBody()).isFalse();
        assertThat(su().queryForObject("SELECT status FROM appointments WHERE id = ?::uuid", String.class, ha.get(1).get("appointmentId").toString())).as("cancelled member stays cancelled").isEqualTo("cancelled");
    }

    @Test
    void a12_events_and_audit_carry_refs_not_names() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        assertThat(pair(c, 0).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String all = su().queryForList("SELECT envelope::text FROM outbox_cloudevents WHERE tenant_id = ?", String.class, c.tenant().id()).toString()
                + su().queryForList("SELECT coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action = 'booking.group_created'", String.class, c.tenant().id());
        assertThat(all).doesNotContain("Asha").doesNotContain("Bina").doesNotContain("Rao").doesNotContain("Shah");
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'booking.group_created'", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    @Test
    void a13_a_group_may_not_double_book_one_child_against_an_existing_booking_of_that_child_with_the_same_doctor() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        assertThat(post(c.base() + "/booking-requests", c.edgeToken(), new HashMap<>(Map.of("patientRef", c.refA(), "doctorId", c.doctorId().toString(), "slotStart", c.slot(4).toString(), "channel", "whatsapp"))).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        // same child, same doctor, overlapping slot, via a group: the slot is taken, nothing else is booked
        ResponseEntity<Map> r = group(c, body(c, List.of(m(c.refA(), c.slot(3)), m(c.refB(), c.slot(4)))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(appts(c)).isEqualTo(1);
    }
}
