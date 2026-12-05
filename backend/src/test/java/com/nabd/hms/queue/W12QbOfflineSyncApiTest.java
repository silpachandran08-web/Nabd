package com.nabd.hms.queue;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 12 QA-B on ACC-034: permissions, cross-tenant payload ids, bad input, token reuse, audit. Independent of Acc034OfflineSyncApiTest. */
@SuppressWarnings({"unchecked", "rawtypes"})
class W12QbOfflineSyncApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(((int) (System.nanoTime() % 100_000)) + 200_000);

    private record Ctx(SeededTenant tenant, SeededStaff doctor, String token) { }

    private Ctx ctx() {
        SeededTenant tenant = seedTenant();
        int n = SEQ.incrementAndGet();
        SeededStaff doctor = seedStaff(tenant, seedFullAccessRole(tenant.id()), "qb" + n + "@a.com", "+9195" + (4000000 + n), false);
        return new Ctx(tenant, doctor, loginAndGetAccessToken(doctor));
    }

    private String limitedToken(Ctx c, ModuleGrant... grants) {
        int n = SEQ.incrementAndGet();
        UUID role = seedRole(c.tenant.id(), "Limited" + n, false, grants);
        return loginAndGetAccessToken(seedStaff(c.tenant, role, "lim" + n + "@a.com", "+9196" + (4000000 + n), false));
    }

    private String patient(Ctx c) {
        int n = SEQ.incrementAndGet();
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token, Map.of(
                "name", UUID.randomUUID().toString().replace("-", "").substring(0, 10) + " Zq", "phone", "+91997" + (4000000 + n),
                "dob", "1980-01-15", "gender", "male")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private Map<String, Object> checkIn(Ctx c, String patientId, String prov) {
        var payload = new HashMap<String, Object>(Map.of("patientId", patientId, "doctorId", c.doctor.id().toString(), "provisionalToken", prov));
        return Map.of("opId", UUID.randomUUID().toString(), "type", "check_in", "payload", payload, "clientTime", Instant.now().minusSeconds(30).toString());
    }

    private ResponseEntity<Map> sync(String token, String device, List<Map<String, Object>> ops) {
        return exchange("/v1/offline/sync", HttpMethod.POST, authedJsonBody(token, Map.of("deviceId", device, "ops", ops)), Map.class);
    }

    private List<Map> results(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return (List<Map>) r.getBody().get("results");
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

    // A34-02 / A34-03 / A34-04 / A34-05
    @Test
    void permissionsAreEnforcedAtTheEndpointAndPerOp() {
        Ctx c = ctx();
        String p = patient(c);
        String noQueue = limitedToken(c, new ModuleGrant("patients", true, true, true, false, false, false, false));
        assertThat(sync(noQueue, "d1", List.of(checkIn(c, p, "P-01"))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", c.tenant.id())).isEqualTo("0");

        String queueOnly = limitedToken(c, new ModuleGrant("queue", true, true, false, false, false, false, false));
        var reg = Map.<String, Object>of("opId", "r1", "type", "register", "payload",
                Map.of("name", "Qb Walkin", "phone", "+91995" + (4000000 + SEQ.incrementAndGet()), "ageYears", 30, "gender", "female"));
        var status = Map.<String, Object>of("opId", "s1", "type", "status", "payload", Map.of("provisionalToken", "P-01", "status", "in_consultation", "expectedStatus", "waiting"));
        List<Map> res = results(sync(queueOnly, "d2", List.of(reg, checkIn(c, p, "P-01"), status)));
        assertThat(res.get(0)).containsEntry("outcome", "rejected").containsEntry("error", "forbidden");
        assertThat(res.get(1)).containsEntry("outcome", "applied");
        assertThat(res.get(2)).containsEntry("outcome", "rejected").containsEntry("error", "forbidden");

        assertThat(exchange("/v1/offline/sync", HttpMethod.POST, authedJsonBody("garbage", Map.of("deviceId", "d", "ops", List.of())), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // A34-08 / A34-09: the provisional counter restarts every clinic day on the same device id (offlineLogic.rollDay)
    @Test
    void aProvisionalTokenReusedByTheSameDeviceForAnotherPatientIsNotSwallowedAsADuplicate() {
        Ctx c = ctx();
        String p1 = patient(c), p2 = patient(c);
        assertThat(results(sync(c.token, "desk-a", List.of(checkIn(c, p1, "P-01")))).get(0)).containsEntry("outcome", "applied");
        // next clinic day: same device, counter back at 1, a different patient
        Map next = results(sync(c.token, "desk-a", List.of(checkIn(c, p2, "P-01")))).get(0);
        assertThat(next.get("outcome")).as("second patient's check-in must not vanish as 'duplicate'").isEqualTo("applied");
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ? AND patient_id = ?", c.tenant.id(), UUID.fromString(p2)))
                .as("the second patient has a queue entry").isEqualTo("1");
    }

    @Test
    void theSameTokenForTwoPatientsInOneBatchLosesNeitherSilently() {
        Ctx c = ctx();
        String p1 = patient(c), p2 = patient(c);
        List<Map> res = results(sync(c.token, "desk-a", List.of(checkIn(c, p1, "P-07"), checkIn(c, p2, "P-07"))));
        long entries = Long.parseLong(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", c.tenant.id()));
        assertThat(entries == 2 || "rejected".equals(res.get(1).get("outcome")))
                .as("second patient is either queued or reported rejected, got " + res.get(1)).isTrue();
    }

    // A34-10 / A34-11 / A34-12: ids from another tenant
    @Test
    void idsFromAnotherTenantAreRejectedAndNothingIsWrittenInEitherTenant() {
        Ctx a = ctx(), b = ctx();
        String pb = patient(b);
        String pa = patient(a);
        List<Map> r1 = results(sync(a.token, "x", List.of(checkIn(a, pb, "P-01"))));
        assertThat(r1.get(0)).containsEntry("outcome", "rejected");
        // b's doctor with a's patient
        var foreignDoctor = new HashMap<String, Object>(Map.of("patientId", pa, "doctorId", b.doctor.id().toString(), "provisionalToken", "P-02"));
        List<Map> r2 = results(sync(a.token, "x", List.of(Map.of("opId", "o2", "type", "check_in", "payload", foreignDoctor))));
        assertThat(r2.get(0)).containsEntry("outcome", "rejected");
        // b's real queue entry, status op from a
        ResponseEntity<Map> online = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(b.token, Map.of("patientId", pb, "doctorId", b.doctor.id().toString())), Map.class);
        assertThat(online.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String entryB = (String) online.getBody().get("id");
        var st = Map.<String, Object>of("opId", "o3", "type", "status", "payload", Map.of("queueEntryId", entryB, "status", "in_consultation", "expectedStatus", "checked_in"));
        List<Map> r3 = results(sync(a.token, "x", List.of(st)));
        assertThat(r3.get(0)).containsEntry("outcome", "rejected");
        assertThat(sql("SELECT status FROM queue_entries WHERE id = ?", UUID.fromString(entryB))).isEqualTo("checked_in");
        assertThat(sql("SELECT count(*) FROM queue_entries WHERE tenant_id = ?", a.tenant.id())).isEqualTo("0");
        // appointment id of another tenant
        var withAppt = new HashMap<String, Object>(Map.of("patientId", pa, "doctorId", a.doctor.id().toString(), "provisionalToken", "P-03", "appointmentId", UUID.randomUUID().toString()));
        assertThat(results(sync(a.token, "x", List.of(Map.of("opId", "o4", "type", "check_in", "payload", withAppt)))).get(0)).containsEntry("outcome", "rejected");
    }

    // A34-14 / A34-15 / A34-16 / A34-18
    @Test
    void badInputIs4xxAtTheEdgeAndARejectedOpInsideNever500() {
        Ctx c = ctx();
        String p = patient(c);
        assertThat(sync(c.token, "d", List.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sync(c.token, " ", List.of(checkIn(c, p, "P-01"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sync(c.token, "d".repeat(65), List.of(checkIn(c, p, "P-01"))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sync(c.token, "d", List.of(Map.of("opId", "o", "type", "delete_all", "payload", Map.of()))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sync(c.token, "d", List.of(Map.of("opId", "o".repeat(65), "type", "status", "payload", Map.of()))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 201; i++) many.add(Map.of("opId", "o" + i, "type", "status", "payload", Map.of("provisionalToken", "Z-" + i, "status", "x", "expectedStatus", "y")));
        assertThat(sync(c.token, "big", many).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sync(c.token, "big", many.subList(0, 200)).getStatusCode()).as("200 ops is the boundary and is allowed").isEqualTo(HttpStatus.OK);

        String doc = c.doctor.id().toString();
        List<Map<String, Object>> bad = List.of(
                Map.of("opId", "b1", "type", "check_in", "payload", Map.of("patientId", "not-a-uuid", "doctorId", doc, "provisionalToken", "P-01")),
                Map.of("opId", "b2", "type", "check_in", "payload", Map.of("patientId", p, "provisionalToken", "P-01")),
                Map.of("opId", "b3", "type", "check_in", "payload", Map.of("patientId", p, "doctorId", doc, "provisionalToken", "P 01 with spaces")),
                Map.of("opId", "b4", "type", "check_in", "payload", Map.of("patientId", p, "doctorId", doc, "provisionalToken", "P".repeat(21))),
                Map.of("opId", "b5", "type", "register", "payload", Map.of("name", "X Y", "phone", "+919991112222", "ageYears", "abc", "gender", "male")),
                Map.of("opId", "b6", "type", "register", "payload", Map.of("name", "X Y", "phone", "12", "ageYears", 999, "gender", "male")),
                Map.of("opId", "b7", "type", "status", "payload", Map.of("provisionalToken", "NOPE", "status", "waiting", "expectedStatus", "waiting")),
                Map.of("opId", "b8", "type", "check_in", "payload", Map.of("patientRef", "never-registered", "doctorId", doc, "provisionalToken", "P-09")),
                Map.of("opId", "b9", "type", "check_in", "payload", Map.of("patientId", Map.of("a", 1), "doctorId", doc, "provisionalToken", "P-10")));
        ResponseEntity<Map> r = sync(c.token, "bad", bad);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(results(r)).extracting(m -> m.get("outcome")).containsOnly("rejected");

        var future = new HashMap<>(checkIn(c, p, "P-20"));
        future.put("clientTime", Instant.now().plusSeconds(86400L * 365).toString());
        assertThat(results(sync(c.token, "fut", List.of(future))).get(0)).containsEntry("outcome", "applied");
    }

    // A34-17
    @Test
    void anAuditEventIsWrittenWithCountsOnlyAndNoPatientData() {
        Ctx c = ctx();
        String p = patient(c);
        results(sync(c.token, "audit-dev", List.of(checkIn(c, p, "P-01"))));
        String after = sql("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'offline.sync'", c.tenant.id());
        assertThat(after).contains("audit-dev").contains("\"applied\"");
        assertThat(after).doesNotContain(p).doesNotContain("Zq");
    }
}
