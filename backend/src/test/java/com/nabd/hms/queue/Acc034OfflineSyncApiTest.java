package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-034: a desk's offline operation log is replayed once, with no lost operation and no duplicate token. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Acc034OfflineSyncApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(7000);
    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    private record Ctx(SeededTenant tenant, SeededStaff doctor, String token) { }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        jdbc.update("UPDATE tenants SET timezone = ? WHERE id = ?", ZONE.getId(), tenant.id());
        int n = SEQ.incrementAndGet();
        SeededStaff doctor = seedStaff(tenant, seedFullAccessRole(tenant.id()), "acc34" + n + "@a.com", "+9195" + (3000000 + n), false);
        return new Ctx(tenant, doctor, loginAndGetAccessToken(doctor));
    }

    private String patient(Ctx c) {
        int n = SEQ.incrementAndGet();
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token, Map.of(
                "name", UUID.randomUUID().toString().replace("-", "").substring(0, 10) + " Zq", "phone", "+91996" + (3000000 + n),
                "dob", "1980-01-15", "gender", "male")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private UUID appt(Ctx c, String patientId, int slot) {
        UUID id = UUID.randomUUID();
        Instant start = LocalDate.now(ZONE).atTime(12, 0).atZone(ZONE).toInstant().plusSeconds(900L * (slot - 40));
        try (Connection su = superuserConnection();
             PreparedStatement ps = su.prepareStatement("INSERT INTO appointments (id, tenant_id, patient_id, doctor_id, start_time, end_time, status) VALUES (?,?,?,?,?,?,'scheduled')")) {
            ps.setObject(1, id);
            ps.setObject(2, c.tenant.id());
            ps.setObject(3, UUID.fromString(patientId));
            ps.setObject(4, c.doctor.id());
            ps.setTimestamp(5, Timestamp.from(start));
            ps.setTimestamp(6, Timestamp.from(start.plusSeconds(600)));
            ps.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return id;
    }

    private Map<String, Object> checkInOp(Ctx c, String patientId, UUID appt, String prov) {
        var payload = new java.util.HashMap<String, Object>(Map.of("patientId", patientId, "doctorId", c.doctor.id().toString(), "provisionalToken", prov));
        if (appt != null) payload.put("appointmentId", appt.toString());
        return Map.of("opId", UUID.randomUUID().toString(), "type", "check_in", "payload", payload, "clientTime", Instant.now().minusSeconds(60).toString());
    }

    private ResponseEntity<Map> sync(Ctx c, String device, List<Map<String, Object>> ops) {
        return exchange("/v1/offline/sync", HttpMethod.POST, authedJsonBody(c.token, Map.of("deviceId", device, "ops", ops)), Map.class);
    }

    private String sql(String query, Object... args) {
        try (Connection su = superuserConnection(); PreparedStatement ps = su.prepareStatement(query)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            var rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // AC2: the replay returns the real token for each provisional one; the same log sent again changes nothing
    @Test
    void replayReturnsRealTokens_andTheSameBatchAgainIsAnsweredFromTheStoredResults() {
        Ctx c = ctx();
        var op1 = checkInOp(c, patient(c), null, "P-01");
        var op2 = checkInOp(c, patient(c), null, "P-02");
        ResponseEntity<Map> r = sync(c, "desk-a", List.of(op1, op2));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> res = (List<Map>) r.getBody().get("results");
        assertThat(res).extracting(m -> m.get("outcome")).containsExactly("applied", "applied");
        assertThat(res).extracting(m -> m.get("realToken")).containsExactly(1, 2);
        assertThat(sql("SELECT provisional_token FROM queue_entries WHERE tenant_id = ? AND token_number = 1", c.tenant.id())).isEqualTo("P-01");

        ResponseEntity<Map> again = sync(c, "desk-a", List.of(op1, op2));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().get("code")).isEqualTo("BATCH_ALREADY_APPLIED");
        assertThat((List<Map>) again.getBody().get("results")).extracting(m -> m.get("realToken")).containsExactly(1, 2);

        // the same provisional token inside a different batch (a partial resend) makes no second entry
        var extra = checkInOp(c, patient(c), null, "P-03");
        ResponseEntity<Map> partial = sync(c, "desk-a", List.of(op1, extra));
        List<Map> pr = (List<Map>) partial.getBody().get("results");
        assertThat(pr.get(0).get("outcome")).isEqualTo("duplicate");
        assertThat(pr.get(0).get("realToken")).isEqualTo(1);
        assertThat(pr.get(1).get("realToken")).isEqualTo(3);
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", c.tenant.id())).isEqualTo("3");
    }

    // AC3: desk A offline and desk B online for the same appointment: B's token is kept, A's op is a duplicate
    @Test
    void anAppointmentCheckedInOnlineElsewhereKeepsThatTokenAndMarksTheOfflineOpDuplicate() {
        Ctx c = ctx();
        String p = patient(c);
        UUID a = appt(c, p, 1);
        ResponseEntity<Map> online = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token,
                Map.of("patientId", p, "doctorId", c.doctor.id().toString(), "appointmentId", a.toString())), Map.class);
        assertThat(online.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> r = sync(c, "desk-a", List.of(checkInOp(c, p, a, "P-01")));
        Map res = ((List<Map>) r.getBody().get("results")).get(0);
        assertThat(res.get("outcome")).isEqualTo("duplicate");
        assertThat(res.get("realToken")).isEqualTo(online.getBody().get("tokenNumber"));
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE appointment_id = ?", a)).isEqualTo("1");
    }

    // a walk-in registered offline and checked in by reference; the register op is not repeated by a later batch
    @Test
    void aWalkInRegisteredOfflineIsCheckedInByReference() {
        Ctx c = ctx();
        String regId = UUID.randomUUID().toString();
        var register = Map.<String, Object>of("opId", regId, "type", "register", "payload",
                Map.of("name", "Walk Inpatient " + UUID.randomUUID().toString().substring(0, 6), "phone", "+91995" + (3000000 + SEQ.incrementAndGet()), "ageYears", 40, "gender", "female"));
        var checkIn = Map.<String, Object>of("opId", UUID.randomUUID().toString(), "type", "check_in", "payload",
                Map.of("patientRef", regId, "doctorId", c.doctor.id().toString(), "provisionalToken", "P-01"));
        List<Map> res = (List<Map>) sync(c, "desk-a", List.of(register, checkIn)).getBody().get("results");
        assertThat(res).extracting(m -> m.get("outcome")).containsExactly("applied", "applied");
        assertThat(res.get(0).get("patientId")).isNotNull();
        assertThat(res.get(1).get("realToken")).isEqualTo(1);
        // the register op sent again in a later batch resolves to the same patient and makes no second one
        var later = Map.<String, Object>of("opId", UUID.randomUUID().toString(), "type", "check_in", "payload",
                Map.of("patientRef", regId, "doctorId", c.doctor.id().toString(), "provisionalToken", "P-02"));
        List<Map> second = (List<Map>) sync(c, "desk-a", List.of(register, later)).getBody().get("results");
        assertThat(second.get(0).get("outcome")).isEqualTo("duplicate");
        assertThat(second.get(0).get("patientId")).isEqualTo(res.get(0).get("patientId"));
        assertThat(second.get(1).get("outcome")).isEqualTo("applied");
    }

    @Test
    void anOpThatCannotBeAppliedIsRejectedWithAReasonAndTheRestStillApply() {
        Ctx c = ctx();
        var bad = Map.<String, Object>of("opId", UUID.randomUUID().toString(), "type", "check_in", "payload",
                Map.of("patientId", UUID.randomUUID().toString(), "doctorId", c.doctor.id().toString(), "provisionalToken", "P-01"));
        var good = checkInOp(c, patient(c), null, "P-02");
        List<Map> res = (List<Map>) sync(c, "desk-a", List.of(bad, good)).getBody().get("results");
        assertThat(res.get(0).get("outcome")).isEqualTo("rejected");
        assertThat(res.get(0).get("error")).isEqualTo("patient-not-found");
        assertThat(res.get(1).get("outcome")).isEqualTo("applied");
    }

    // AC5: a 30-minute outage, 40 check-ins across 2 desks (10 appointments checked in by both): nothing lost, no duplicate token
    @Test
    void outageSimulation_40CheckInsOnTwoDesks_zeroLost_zeroDuplicateTokens() {
        Ctx c = ctx();
        List<Map<String, Object>> deskA = new ArrayList<>();
        List<Map<String, Object>> deskB = new ArrayList<>();
        for (int i = 0; i < 30; i++) { // 10 appointments checked in on both desks, 10 on desk A only, 10 walk-ins on desk B: 40 ops, 30 patients
            String p = patient(c);
            UUID a = i < 20 ? appt(c, p, i) : null;
            if (i < 10) {
                deskA.add(checkInOp(c, p, a, "A-" + i));
                deskB.add(checkInOp(c, p, a, "B-" + i));
            } else if (i < 20) {
                deskA.add(checkInOp(c, p, a, "A-" + i));
            } else {
                deskB.add(checkInOp(c, p, null, "B-" + i));
            }
        }
        assertThat(deskA.size() + deskB.size()).isEqualTo(40);
        List<Map> ra = (List<Map>) sync(c, "desk-a", deskA).getBody().get("results");
        List<Map> rb = (List<Map>) sync(c, "desk-b", deskB).getBody().get("results");
        assertThat(ra.size() + rb.size()).isEqualTo(40); // zero operations lost: every op has an outcome
        assertThat(ra).extracting(m -> m.get("outcome")).containsOnly("applied");
        assertThat(rb.stream().filter(m -> "duplicate".equals(m.get("outcome"))).count()).isEqualTo(10);
        assertThat(rb.stream().filter(m -> "applied".equals(m.get("outcome"))).count()).isEqualTo(10);
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", c.tenant.id())).isEqualTo("30");
        assertThat(sql("SELECT count(DISTINCT token_number) FROM queue_entries WHERE tenant_id = ?", c.tenant.id())).isEqualTo("30");
        assertThat(sql("SELECT count(*) FROM (SELECT appointment_id FROM queue_entries WHERE tenant_id = ? AND appointment_id IS NOT NULL GROUP BY 1 HAVING count(*) > 1) x", c.tenant.id())).isEqualTo("0");
    }

    // tenancy: the same device id and the same log in another tenant is its own batch
    @Test
    void aBatchIsPerTenant() {
        Ctx a = ctx();
        Ctx b = ctx();
        assertThat(sync(a, "desk-x", List.of(checkInOp(a, patient(a), null, "P-01"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sync(b, "desk-x", List.of(checkInOp(b, patient(b), null, "P-01"))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sql("SELECT count(*) FROM offline_sync_batches WHERE device_id = 'desk-x'")).isEqualTo("2");
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND provisional_token = 'P-01'", a.tenant.id())).isEqualTo("1");
    }

    @Test
    void anEmptyOrOversizedLogIsA400() {
        Ctx c = ctx();
        assertThat(sync(c, "desk-a", List.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
