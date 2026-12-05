package com.nabd.hms.queue;

import com.nabd.hms.support.ConcurrencyHarness;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-046: siblings booked back-to-back in one flow, all or none; a hybrid clinic reviews the group as one card. */
@SuppressWarnings("unchecked")
class Acc046SiblingGroupApiTest extends BookingRequestTestBase {

    private ResponseEntity<Map> group(Clinic c, int firstSlot, int... more) {
        return groupAt(c, c.slot(firstSlot), c.slot(firstSlot + 1));
    }

    private ResponseEntity<Map> groupAt(Clinic c, java.time.Instant a, java.time.Instant b) {
        return post(c.base() + "/booking-requests/group", c.edgeToken(), Map.of("doctorId", c.doctorId().toString(), "channel", "whatsapp",
                "members", List.of(Map.of("patientRef", c.refA(), "slotStart", a.toString()), Map.of("patientRef", c.refB(), "slotStart", b.toString()))));
    }

    private int rowsInGroup(Object groupId) {
        return su().queryForObject("SELECT count(*) FROM appointments WHERE booking_group_id = ?::uuid", Integer.class, groupId.toString());
    }

    @Test
    void autoClinicConfirmsBothInAdjacentSlotsAndCancellingOneKeepsTheOther() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        long t0 = System.nanoTime();
        ResponseEntity<Map> r = group(c, 0);
        assertThat((System.nanoTime() - t0) / 1_000_000).as("one call, well under the 60 s goal").isLessThan(5000);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody()).containsEntry("status", "CONFIRMED");
        List<Map<String, Object>> appts = (List<Map<String, Object>>) r.getBody().get("appointments");
        assertThat(appts).hasSize(2);
        List<Map<String, Object>> rows = su().queryForList("SELECT id, status, start_time, end_time, patient_id FROM appointments WHERE booking_group_id = ?::uuid ORDER BY start_time",
                r.getBody().get("bookingGroupId"));
        assertThat(rows).extracting(x -> x.get("status")).containsExactly("scheduled", "scheduled");
        assertThat(((Timestamp) rows.get(0).get("end_time")).toInstant()).as("adjacent").isEqualTo(((Timestamp) rows.get(1).get("start_time")).toInstant());
        assertThat(events(c, "scheduling.appointment.booked.v1")).hasSize(2);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'booking.group_created'", Integer.class, c.tenant().id())).isEqualTo(1);
        // cancel one child: the other booking stays
        UUID first = (UUID) rows.get(0).get("id"), second = (UUID) rows.get(1).get("id");
        assertThat(post("/v1/appointments/" + first + "/cancel", c.staffToken(), Map.of("reasonCode", "illness")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(first)).isEqualTo("cancelled");
        assertThat(statusOf(second)).isEqualTo("scheduled");
    }

    @Test
    void hybridClinicHoldsTheGroupAsOneCardAndAcceptingConfirmsBoth() {
        Clinic c = clinic();
        setPolicy(c, "hybrid", 40, 10);
        ResponseEntity<Map> r = group(c, 0);
        assertThat(r.getBody()).containsEntry("status", "REQUESTED");
        List<Map<String, Object>> items = (List<Map<String, Object>>) exchange("/v1/booking-requests", HttpMethod.GET, authed(c.staffToken()), Map.class).getBody().get("items");
        assertThat(items).as("one card for the group").hasSize(1);
        assertThat(items.get(0)).containsEntry("groupSize", 2).containsEntry("reviewReason", "group").containsEntry("bookingGroupId", r.getBody().get("bookingGroupId"));
        UUID card = UUID.fromString((String) items.get(0).get("appointmentId"));
        assertThat(post("/v1/booking-requests/" + card + "/accept", c.staffToken(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForList("SELECT status FROM appointments WHERE booking_group_id = ?::uuid", String.class, r.getBody().get("bookingGroupId")))
                .containsExactly("scheduled", "scheduled");
        assertThat(events(c, "scheduling.appointment.booked.v1")).hasSize(2);
    }

    @Test
    void decliningTheGroupCardDeclinesBothAndFreesTheSlots() {
        Clinic c = clinic();
        ResponseEntity<Map> r = group(c, 0);
        UUID card = UUID.fromString((String) ((List<Map<String, Object>>) r.getBody().get("appointments")).get(0).get("appointmentId"));
        assertThat(post("/v1/booking-requests/" + card + "/decline", c.staffToken(), Map.of("reasonCode", "doctor_unavailable")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForList("SELECT status FROM appointments WHERE booking_group_id = ?::uuid", String.class, r.getBody().get("bookingGroupId")))
                .containsExactly("declined", "declined");
        assertThat(group(c, 0).getStatusCode()).as("slots free again").isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void oneSlotTakenBooksNeitherAndOffersTheNextAdjacentPair() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        su().update("INSERT INTO appointments (tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,'scheduled')",
                c.tenant().id(), c.patientA(), c.doctorId(), Timestamp.from(c.slot(1)), Timestamp.from(c.slot(2)));
        ResponseEntity<Map> r = group(c, 0);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).containsEntry("code", "SLOT_TAKEN");
        assertThat((List<String>) r.getBody().get("nextAdjacent")).containsExactly(c.slot(2).toString(), c.slot(3).toString());
        assertThat(su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ?", Integer.class, c.tenant().id())).as("nothing but the blocker").isEqualTo(1);
        assertThat(groupAt(c, c.slot(2), c.slot(3)).getStatusCode()).as("the offered pair books").isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void racingGroupsOverlappingInOneSlotLeaveExactlyOneWhole() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        List<Callable<ResponseEntity<Map>>> tasks = List.of(() -> group(c, 0), () -> group(c, 1));
        List<ResponseEntity<Map>> results = ConcurrencyHarness.race(tasks);
        assertThat(results.stream().map(x -> x.getStatusCode().value()).sorted().toList()).containsExactly(201, 409);
        assertThat(su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ?", Integer.class, c.tenant().id())).as("a whole group, never half").isEqualTo(2);
    }

    @Test
    void rejectsGapsSingletonsDuplicatesAndOtherClinicsEdge() {
        Clinic c = clinic();
        assertThat(groupAt(c, c.slot(0), c.slot(2)).getStatusCode()).as("a gap between the slots").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.base() + "/booking-requests/group", c.edgeToken(), Map.of("doctorId", c.doctorId().toString(), "channel", "whatsapp",
                "members", List.of(Map.of("patientRef", c.refA(), "slotStart", c.slot(0).toString())))).getStatusCode()).as("one child is a normal booking").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.base() + "/booking-requests/group", c.edgeToken(), Map.of("doctorId", c.doctorId().toString(), "channel", "whatsapp",
                "members", List.of(Map.of("patientRef", c.refA(), "slotStart", c.slot(0).toString()), Map.of("patientRef", c.refA(), "slotStart", c.slot(1).toString())))).getStatusCode())
                .as("the same child twice").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.base() + "/booking-requests/group", c.edgeToken(), Map.of("doctorId", c.doctorId().toString(), "channel", "whatsapp",
                "members", List.of(Map.of("patientRef", c.refA(), "slotStart", c.slot(0).toString()), Map.of("patientRef", "nobody", "slotStart", c.slot(1).toString())))).getStatusCode())
                .as("unknown child").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(su().queryForObject("SELECT count(*) FROM appointments WHERE tenant_id = ?", Integer.class, c.tenant().id())).isZero();
        Clinic other = clinic();
        assertThat(post(c.base() + "/booking-requests/group", other.edgeToken(), Map.of("doctorId", c.doctorId().toString(), "channel", "whatsapp",
                "members", List.of(Map.of("patientRef", c.refA(), "slotStart", c.slot(0).toString()), Map.of("patientRef", c.refB(), "slotStart", c.slot(1).toString())))).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(c.base() + "/booking-requests/group", c.staffToken(), Map.of()).getStatusCode()).as("staff token is not a service identity").isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
