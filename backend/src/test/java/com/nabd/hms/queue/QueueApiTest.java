package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class QueueApiTest extends ApiTestBase {

    private static int pgDayOfWeek(LocalDate date) {
        return date.getDayOfWeek().getValue() % 7;
    }

    private void addWorkingHours(String token, UUID doctorId, Integer maxPatients) {
        for (int d = 0; d <= 1; d++) { // tomorrow too: a slot booked after 23:30 UTC lands on the next day
            Map<String, Object> body = new java.util.HashMap<>(Map.of("dayOfWeek", pgDayOfWeek(LocalDate.now(ZoneOffset.UTC).plusDays(d)),
                    "startTime", "00:00:00", "endTime", "23:45:00", "slotMinutes", 15));
            if (maxPatients != null) {
                body.put("maxPatients", maxPatients);
            }
            exchange("/v1/doctors/" + doctorId + "/working-hours", HttpMethod.POST, authedJsonBody(token, body), Map.class);
        }
    }

    private String registerPatient(String token, String name, String phone) {
        ResponseEntity<Map> resp = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone, "dob", "1990-01-01", "gender", "male")), Map.class);
        return (String) resp.getBody().get("id");
    }

    /** Distinct dob per call — several same-named/similarly-named patients in one tenant with the
     * same dob trip NB-060's fuzzy-duplicate detection and return a DuplicateCandidatesResponse
     * (no "id" field) instead of registering. */
    private static int dobYearCounter = 1970;

    private String registerPatientWithDob(String token, String name, String phone) {
        ResponseEntity<Map> resp = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone, "dob", (dobYearCounter++) + "-01-01", "gender", "male")), Map.class);
        return (String) resp.getBody().get("id");
    }

    /** seedTenant() seeds one default department per tenant (mirrors V37's migration backfill) —
     * the fallback check-in target for a doctor nobody's assigned a department to yet. */
    private Map<String, Object> defaultDepartment(String token) {
        ResponseEntity<List> listResp = exchange("/v1/departments", HttpMethod.GET, authed(token), List.class);
        List<Map<String, Object>> departments = listResp.getBody();
        return departments.stream().filter(d -> Boolean.TRUE.equals(d.get("isDefault"))).findFirst().orElseThrow();
    }

    private String createDepartment(String token, String name) {
        ResponseEntity<Map> resp = exchange("/v1/departments", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "active", true)), Map.class);
        return (String) resp.getBody().get("id");
    }

    /** A department with no workflow picked at all defaults to vitals+consultation (see
     * DepartmentService.resolveStatusSequence's fallback) — explicitly picking the platform's
     * clinic_walkin template with vitals switched off is what "requiresVitals=false" used to mean
     * before NB-355/NB-357 generalized it into a configurable, then platform-authored, flow. */
    private void configureFlowWithoutVitals(String token, String departmentId) {
        exchange("/v1/departments/" + departmentId + "/workflow", HttpMethod.POST, authedJsonBody(token, Map.of(
                "templateCode", "clinic_walkin", "toggles", Map.of("vitals_enabled", false))), Map.class);
    }

    /** checkout() auto-advances the queue on success — this reads the actual persisted status
     * directly rather than inferring it from a subsequent PATCH's legality (a redundant PATCH to
     * the status checkout() already moved the entry to would itself be an illegal self-transition). */
    private String queueStatus(UUID tenantId, String queueEntryId) {
        return inTenantTx(tenantId, () -> jdbc.queryForObject(
                "SELECT status FROM queue_entries WHERE id = ?", String.class, UUID.fromString(queueEntryId)));
    }

    @Test
    void walkInCheckInAssignsToken() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner@a.com", "+919600000001", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);
        String patientId = registerPatient(token, "Q1", "+919999910001");

        ResponseEntity<Map> resp = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp.getBody().get("status")).isEqualTo("checked_in");
        assertThat(((Number) resp.getBody().get("tokenNumber")).intValue()).isGreaterThan(0);
        assertThat(resp.getBody().get("createdAt")).isNotNull(); // NB-095: arrivals board needs this for the "Wait" column
        assertThat(resp.getBody().get("source")).isEqualTo("walk_in"); // NB-079: default when omitted
    }

    @Test
    void checkInCapturesAnExplicitSourceAndRejectsAnUnknownOne() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner1b@a.com", "+919600000011", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);
        String patientId = registerPatient(token, "Q1b", "+919999910011");

        ResponseEntity<Map> resp = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString(), "source", "referral")), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp.getBody().get("source")).isEqualTo("referral");

        // a distinct dob avoids NB-060's fuzzy duplicate-candidate match against "Q1b" registered above
        ResponseEntity<Map> reg2 = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Q1c", "phone", "+919999910012", "dob", "1975-06-15", "gender", "male")), Map.class);
        String patientId2 = (String) reg2.getBody().get("id");
        ResponseEntity<Map> rejected = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId2, "doctorId", staff.id().toString(), "source", "billboard")), Map.class);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // not one of the enforced single-axis values
    }

    @Test
    void walkInCheckInBeyondCapacityIsRejected() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner2@a.com", "+919600000002", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), 1);
        String patientA = registerPatient(token, "Q2", "+919999910002");
        String patientB = registerPatient(token, "Q3", "+919999910003");

        ResponseEntity<Map> first = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientA, "doctorId", staff.id().toString())), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> second = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientB, "doctorId", staff.id().toString())), Map.class);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("type")).asString().contains("session-full");
    }

    private ResponseEntity<Map> walkIn(String token, String patientId, UUID doctorId) {
        return exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctorId.toString())), Map.class);
    }

    /** QA-04: the cap itself is accepted, one over it is not. */
    @Test
    void walkInsUpToExactlyTheCapAreAcceptedAndTheNextIsRejected() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), "cap1@a.com", "+919600000101", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), 3);

        for (int i = 0; i < 3; i++) {
            assertThat(walkIn(token, registerPatientWithDob(token, "Cap" + i, "+91999991010" + i), staff.id())
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        ResponseEntity<Map> over = walkIn(token, registerPatientWithDob(token, "Cap3", "+919999910103"), staff.id());
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(over.getBody().get("type")).asString().contains("session-full");
    }

    /** QA-04 root cause: a booked patient who was seen (appointment completed) used to stop counting,
     * freeing a slot for one more walk-in per completed booking. Completed walk-ins always counted. */
    @Test
    void aCompletedBookingStillCountsTowardTheWalkInCap() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), "cap2@a.com", "+919600000102", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), 2);
        String booked = registerPatientWithDob(token, "CapB", "+919999910110");
        java.time.Instant slot = bookableSlot(); // ACC-004: bookings must sit on the 15-minute grid
        ResponseEntity<Map> appt = exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(token, Map.of(
                "doctorId", staff.id().toString(), "patientId", booked, "startTime", slot.toString())), Map.class);
        assertThat(appt.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID apptId = UUID.fromString((String) appt.getBody().get("id"));
        bookToday(tenant.id(), apptId);
        inTenantTx(tenant.id(), () -> jdbc.update("UPDATE appointments SET status = 'completed' WHERE id = ?", apptId));

        assertThat(walkIn(token, registerPatientWithDob(token, "CapW1", "+919999910111"), staff.id())
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> over = walkIn(token, registerPatientWithDob(token, "CapW2", "+919999910112"), staff.id());
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(over.getBody().get("type")).asString().contains("session-full");
    }

    /** QA-04: re-checking-in the same appointment used to issue a second, uncounted token. */
    @Test
    void anAppointmentCannotBeCheckedInTwice() {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), "cap3@a.com", "+919600000103", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), 1);
        String patient = registerPatientWithDob(token, "CapA", "+919999910120");
        java.time.Instant slot = bookableSlot(); // ACC-004: bookings must sit on the 15-minute grid
        ResponseEntity<Map> appt = exchange("/v1/appointments", HttpMethod.POST, authedJsonBody(token, Map.of(
                "doctorId", staff.id().toString(), "patientId", patient, "startTime", slot.toString())), Map.class);
        assertThat(appt.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        bookToday(tenant.id(), appt.getBody().get("id"));
        Map<String, Object> body = Map.of("appointmentId", appt.getBody().get("id"), "patientId", patient,
                "doctorId", staff.id().toString());

        assertThat(exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, body), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, body), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // ACC-003: was 404
    }

    /** QA-04: two front desks racing for the last slot — the per-doctor-day advisory lock lets exactly one in. */
    @Test
    void concurrentWalkInsForTheLastSlotAdmitExactlyOne() throws Exception {
        SeededTenant tenant = seedTenant();
        SeededStaff staff = seedStaff(tenant, seedFullAccessRole(tenant.id()), "cap4@a.com", "+919600000104", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), 1);
        List<String> patients = List.of(
                registerPatientWithDob(token, "CapC1", "+919999910130"),
                registerPatientWithDob(token, "CapC2", "+919999910131"),
                registerPatientWithDob(token, "CapC3", "+919999910132"));

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(patients.size());
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<HttpStatus>> results = new java.util.ArrayList<>();
            for (String p : patients) {
                results.add(pool.submit(() -> {
                    start.await();
                    return (HttpStatus) walkIn(token, p, staff.id()).getStatusCode();
                }));
            }
            start.countDown();
            List<HttpStatus> statuses = new java.util.ArrayList<>();
            for (var f : results) {
                statuses.add(f.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT, HttpStatus.CONFLICT);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void checkInWithMismatchedAppointmentFails() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner3@a.com", "+919600000003", false);
        String token = loginAndGetAccessToken(staff);
        String patientId = registerPatient(token, "Q4", "+919999910004");

        ResponseEntity<Map> resp = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "appointmentId", UUID.randomUUID().toString(), "patientId", patientId, "doctorId", staff.id().toString())),
                Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void checkInWithUnknownOrOtherTenantPatientOrDoctorIs404() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner4@a.com", "+919600000004", false);
        String token = loginAndGetAccessToken(staff);
        String patientId = registerPatient(token, "Q5", "+919999910005");
        SeededTenant other = seedTenant();
        SeededStaff otherStaff = seedStaff(other, seedFullAccessRole(other.id()), "owner5@b.com", "+919600000005", false);
        String otherPatient = registerPatient(loginAndGetAccessToken(otherStaff), "Q6", "+919999910006");

        ResponseEntity<Map> badPatient = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", UUID.randomUUID().toString(), "doctorId", staff.id().toString())), Map.class);
        assertThat(badPatient.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(badPatient.getBody().get("type")).asString().contains("patient-not-found");

        ResponseEntity<Map> foreignPatient = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", otherPatient, "doctorId", staff.id().toString())), Map.class);
        assertThat(foreignPatient.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map> badDoctor = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", UUID.randomUUID().toString())), Map.class);
        assertThat(badDoctor.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(badDoctor.getBody().get("type")).asString().contains("doctor-not-found");

        ResponseEntity<Map> foreignDoctor = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", otherStaff.id().toString())), Map.class);
        assertThat(foreignDoctor.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(foreignDoctor.getBody().get("type")).asString().contains("doctor-not-found");
    }

    @Test
    void listReturnsCheckedInEntries() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner4@a.com", "+919600000004", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);
        String patientId = registerPatient(token, "Q5", "+919999910005");
        exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);

        ResponseEntity<java.util.List> resp = exchange("/v1/queue?doctorId=" + staff.id(), HttpMethod.GET, authed(token),
                java.util.List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();
    }

    @Test
    void legalTransitionSucceedsAndIllegalTransitionIsBlocked() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner5@a.com", "+919600000005", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);
        String patientId = registerPatient(token, "Q6", "+919999910006");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");

        ResponseEntity<Map> illegal = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "in_consult")), Map.class); // ACC-002: "completed" is now 403 (own test)
        assertThat(illegal.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(illegal.getBody().get("type")).asString().contains("illegal-transition");

        ResponseEntity<Map> legal = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "waiting")), Map.class);
        assertThat(legal.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(legal.getBody().get("status")).isEqualTo("waiting");
    }

    @Test
    void waitingToVitalsPendingIsLegalWhenDepartmentRequiresVitals() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner6@a.com", "+919600000007", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);
        String patientId = registerPatient(token, "Q7", "+919999910007");
        // staff has no department_id assigned -> falls back to the tenant's seeded default, which
        // has no flow configured -> resolveStatusSequence()'s vitals+consultation fallback applies
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "waiting")), Map.class);

        ResponseEntity<Map> toVitalsPending = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "vitals_pending")), Map.class);
        assertThat(toVitalsPending.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> skipToConsult = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "in_consult")), Map.class);
        assertThat(skipToConsult.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void waitingSkipsStraightToInConsultWhenDepartmentDoesNotRequireVitals() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner7@a.com", "+919600000008", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);

        String dentalId = createDepartment(token, "Dental");
        configureFlowWithoutVitals(token, dentalId);
        UUID dentalUuid = UUID.fromString(dentalId);
        inTenantTx(tenant.id(), () -> jdbc.update("UPDATE staff SET department_id = ? WHERE id = ?", dentalUuid, staff.id()));

        String patientId = registerPatient(token, "Q8", "+919999910008");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");
        assertThat(checkin.getBody().get("departmentId")).isEqualTo(dentalId);

        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "waiting")), Map.class);

        ResponseEntity<Map> vitalsBlocked = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "vitals_pending")), Map.class);
        assertThat(vitalsBlocked.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<Map> straightToConsult = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "in_consult")), Map.class);
        assertThat(straightToConsult.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** NB-355: the exact general-clinic example from the ticket — Reception -> Billing (consultation
     * fee) -> Vitals -> Consultation -> Checkout. Proves the interim billing_pending stop charges
     * the consultation fee up front WITHOUT ending the visit, and the terminal checkout_pending
     * stop closes it out on the SAME invoice with zero further payment due. */
    @Test
    void generalClinicFlowChargesTheConsultationFeeUpfrontThenClosesWithNoFurtherPaymentDue() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doctor = seedStaff(tenant, roleId, "gdoc@a.com", "+919600000020", false);
        String token = loginAndGetAccessToken(doctor);
        addWorkingHours(token, doctor.id(), null);

        String generalId = (String) defaultDepartment(token).get("id");
        exchange("/v1/departments/" + generalId + "/workflow", HttpMethod.POST, authedJsonBody(token, Map.of(
                "templateCode", "clinic_walkin_with_billing", "toggles", Map.of("vitals_enabled", true))), Map.class);

        String patientId = registerPatient(token, "Q12", "+919999910020");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");

        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "waiting")), Map.class);
        ResponseEntity<Map> toBilling = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "billing_pending")), Map.class);
        assertThat(toBilling.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> interim = exchange("/v1/billing/checkout/" + entryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "CONSULT", "chargeName", "Consultation fee",
                        "category", "Consultation", "quantity", 1, "unitPrice", 500.00, "taxRatePercent", 0.00)),
                "discount", 0)), Map.class);
        assertThat(interim.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) interim.getBody().get("total")).doubleValue()).isEqualTo(500.00);
        String invoiceId = (String) interim.getBody().get("id");

        // checkout() auto-advances the queue on success -- the visit continues (vitals is next in
        // this department's configured flow), the interim billing stop does NOT end it.
        assertThat(queueStatus(tenant.id(), entryId)).isEqualTo("vitals_pending");

        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "vitals_done")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "in_consult")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "checkout_pending")), Map.class);

        // Nothing else was charged during the visit -- the terminal checkout closes with zero new
        // line items, on the SAME invoice, for the same total ("checkout with 0 payment").
        ResponseEntity<Map> finalCheckout = exchange("/v1/billing/checkout/" + entryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(), "discount", 0)), Map.class);
        assertThat(finalCheckout.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(finalCheckout.getBody().get("id")).isEqualTo(invoiceId);
        assertThat(((Number) finalCheckout.getBody().get("total")).doubleValue()).isEqualTo(500.00);
        assertThat(queueStatus(tenant.id(), entryId)).isEqualTo("completed");
    }

    /** NB-355: the exact dental-clinic example from the ticket — Reception -> Consultation ->
     * Procedures -> Billing -> Checkout. Proves consultation is reachable directly with no vitals
     * step, procedures_pending needs no special backend action to advance past, and two billing
     * checkpoints (the interim one after procedures, the terminal one) accumulate onto ONE invoice. */
    @Test
    void dentalClinicFlowAccumulatesChargesAcrossTwoBillingCheckpointsOnOneInvoice() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff dentist = seedStaff(tenant, roleId, "ddoc@a.com", "+919600000021", false);
        String token = loginAndGetAccessToken(dentist);
        addWorkingHours(token, dentist.id(), null);

        String dentalId = createDepartment(token, "Dental Clinic Flow");
        exchange("/v1/departments/" + dentalId + "/workflow", HttpMethod.POST, authedJsonBody(token, Map.of(
                "templateCode", "dental_procedure", "toggles", Map.of())), Map.class);
        UUID dentalUuid = UUID.fromString(dentalId);
        inTenantTx(tenant.id(), () -> jdbc.update("UPDATE staff SET department_id = ? WHERE id = ?", dentalUuid, dentist.id()));

        String patientId = registerPatient(token, "Q13", "+919999910021");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", dentist.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");
        assertThat(checkin.getBody().get("departmentId")).isEqualTo(dentalId);

        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "waiting")), Map.class);
        ResponseEntity<Map> toConsult = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "in_consult")), Map.class);
        assertThat(toConsult.getStatusCode()).isEqualTo(HttpStatus.OK); // no vitals step configured -- straight from waiting
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "procedures_pending")), Map.class);
        ResponseEntity<Map> toBilling = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "billing_pending")), Map.class);
        assertThat(toBilling.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> firstBill = exchange("/v1/billing/checkout/" + entryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "FILLING", "chargeName", "Tooth filling",
                        "category", "Procedure", "quantity", 1, "unitPrice", 2000.00, "taxRatePercent", 0.00)),
                "discount", 0)), Map.class);
        assertThat(firstBill.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String invoiceId = (String) firstBill.getBody().get("id");
        assertThat(((Number) firstBill.getBody().get("total")).doubleValue()).isEqualTo(2000.00);

        // billing was the last configured step -- checkout() auto-advanced to the fixed terminal
        // checkout_pending on its own; nothing else needs to PATCH it there.
        assertThat(queueStatus(tenant.id(), entryId)).isEqualTo("checkout_pending");

        ResponseEntity<Map> secondBill = exchange("/v1/billing/checkout/" + entryId, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "XRAY", "chargeName", "Dental X-ray",
                        "category", "Procedure", "quantity", 1, "unitPrice", 300.00, "taxRatePercent", 0.00)),
                "discount", 0)), Map.class);
        assertThat(secondBill.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(secondBill.getBody().get("id")).isEqualTo(invoiceId); // same invoice, accumulated
        assertThat(((Number) secondBill.getBody().get("total")).doubleValue()).isEqualTo(2300.00);
        List<Map<String, Object>> lineItems = (List<Map<String, Object>>) secondBill.getBody().get("lineItems");
        assertThat(lineItems).hasSize(2);
        assertThat(queueStatus(tenant.id(), entryId)).isEqualTo("completed");
    }

    @Test
    void transferOpensANewLegInTheTargetDepartmentAndClosesTheCurrentOne() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff generalDoctor = seedStaff(tenant, roleId, "owner8@a.com", "+919600000009", false);
        SeededStaff dentist = seedStaff(tenant, roleId, "dentist2@a.com", "+919600000010", false);
        String token = loginAndGetAccessToken(generalDoctor);
        addWorkingHours(token, generalDoctor.id(), null);
        addWorkingHours(token, dentist.id(), null);

        String generalId = (String) defaultDepartment(token).get("id");
        String dentalId = createDepartment(token, "Dental");
        configureFlowWithoutVitals(token, dentalId);
        UUID dentalUuid = UUID.fromString(dentalId);
        inTenantTx(tenant.id(), () -> jdbc.update("UPDATE staff SET department_id = ? WHERE id = ?", dentalUuid, dentist.id()));
        exchange("/v1/departments/transfers", HttpMethod.POST, authedJsonBody(token, Map.of(
                "edges", List.of(Map.of("fromDepartmentId", generalId, "toDepartmentId", dentalId)))), List.class);

        String patientId = registerPatient(token, "Q9", "+919999910009");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", generalDoctor.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "waiting")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "vitals_pending")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "vitals_done")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "in_consult")), Map.class);

        ResponseEntity<Map> transfer = exchange("/v1/queue/" + entryId + "/transfer", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDepartmentId", dentalId, "doctorId", dentist.id().toString(),
                "reason", "other", "reasonNote", "needs dental review")), Map.class);
        assertThat(transfer.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> closedLeg = (Map<String, Object>) transfer.getBody().get("closedLeg");
        Map<String, Object> newLeg = (Map<String, Object>) transfer.getBody().get("newLeg");
        assertThat(closedLeg.get("status")).isEqualTo("transferred_out");
        assertThat(newLeg.get("status")).isEqualTo("waiting");
        assertThat(newLeg.get("departmentId")).isEqualTo(dentalId);
        assertThat(newLeg.get("parentQueueEntryId")).isEqualTo(entryId);
        assertThat(newLeg.get("doctorId")).isEqualTo(dentist.id().toString());
        assertThat(newLeg.get("transferReason")).isEqualTo("other");
        assertThat(newLeg.get("transferReasonNote")).isEqualTo("needs dental review");
        Integer audited = inTenantTx(tenant.id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'queue.transfer' AND after->>'reason' = 'other'", Integer.class));
        assertThat(audited).isEqualTo(1);

        // NB-360: one visit, two department legs, one encounter — the transfer propagates the
        // original leg's encounter_id onto the new leg rather than each leg minting its own.
        assertThat(newLeg.get("encounterId")).isEqualTo(closedLeg.get("encounterId"));
        assertThat(closedLeg.get("encounterId")).isEqualTo(entryId); // the first leg is its own encounter
        assertThat(closedLeg.get("currentStage")).isEqualTo("COMPLETED"); // transferred_out's stage
        assertThat(newLeg.get("currentStage")).isEqualTo("WAITING");
        assertThat(newLeg.get("encounterClass")).isEqualTo("ambulatory");
    }

    /** NB-360: encounter_id/class/current_stage/workflow_definition_id are DB-trigger-managed (V43)
     * — this exercises them purely through the API to prove the Java layer surfaces what the
     * triggers actually computed, not a hand-maintained Java copy of the same logic. */
    @Test
    void checkInStampsEncounterAndStageColumnsAndStatusUpdatesKeepCurrentStageInSync() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doctor = seedStaff(tenant, roleId, "nb360doc@a.com", "+919600000030", false);
        String token = loginAndGetAccessToken(doctor);
        addWorkingHours(token, doctor.id(), null);

        // Unconfigured department -> workflowDefinitionId stays null, matching DepartmentService's
        // own resolveStatusSequence fallback everywhere else.
        String patientId = registerPatient(token, "Q30", "+919999910030");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class);
        assertThat(checkin.getBody().get("currentStage")).isEqualTo("CHECKED_IN");
        assertThat(checkin.getBody().get("encounterClass")).isEqualTo("ambulatory");
        assertThat(checkin.getBody().get("encounterId")).isEqualTo(checkin.getBody().get("id"));
        assertThat(checkin.getBody().get("workflowDefinitionId")).isNull();

        String entryId = (String) checkin.getBody().get("id");
        ResponseEntity<Map> waiting = exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH,
                authedJsonBody(token, Map.of("status", "waiting")), Map.class);
        assertThat(waiting.getBody().get("currentStage")).isEqualTo("WAITING");

        // Selecting a platform workflow template makes workflowDefinitionId non-null on the next check-in.
        String generalId = (String) defaultDepartment(token).get("id");
        exchange("/v1/departments/" + generalId + "/workflow", HttpMethod.POST, authedJsonBody(token, Map.of(
                "templateCode", "clinic_walkin_with_billing", "toggles", Map.of("vitals_enabled", true))), Map.class);

        String patient2Id = registerPatientWithDob(token, "Q31", "+919999910031");
        ResponseEntity<Map> checkin2 = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patient2Id, "doctorId", doctor.id().toString())), Map.class);
        assertThat(checkin2.getBody().get("workflowDefinitionId")).isNotNull();
    }

    @Test
    void transferIsBlockedWhenNoTransferEdgeExists() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner9@a.com", "+919600000011", false);
        SeededStaff dentist = seedStaff(tenant, roleId, "dentist3@a.com", "+919600000012", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);

        String dentalId = createDepartment(token, "Dental");
        configureFlowWithoutVitals(token, dentalId);
        // deliberately no transfer edge created between the caller's department and Dental

        String patientId = registerPatient(token, "Q10", "+919999910013");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "waiting")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "vitals_pending")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "vitals_done")), Map.class);
        exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", "in_consult")), Map.class);

        ResponseEntity<Map> transfer = exchange("/v1/queue/" + entryId + "/transfer", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDepartmentId", dentalId, "doctorId", dentist.id().toString())), Map.class);
        assertThat(transfer.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(transfer.getBody().get("type")).asString().contains("transfer-not-allowed");
    }

    @Test
    void transferIsBlockedWhenEntryIsNotInConsult() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner10@a.com", "+919600000014", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);

        String generalId = (String) defaultDepartment(token).get("id");
        String dentalId = createDepartment(token, "Dental");
        configureFlowWithoutVitals(token, dentalId);
        exchange("/v1/departments/transfers", HttpMethod.POST, authedJsonBody(token, Map.of(
                "edges", List.of(Map.of("fromDepartmentId", generalId, "toDepartmentId", dentalId)))), List.class);

        String patientId = registerPatient(token, "Q11", "+919999910015");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");
        // still "checked_in" — never reached in_consult

        ResponseEntity<Map> transfer = exchange("/v1/queue/" + entryId + "/transfer", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDepartmentId", dentalId, "doctorId", staff.id().toString())), Map.class);
        assertThat(transfer.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(transfer.getBody().get("type")).asString().contains("illegal-transition");
    }

    @Test
    void reorderSetsPriority() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff staff = seedStaff(tenant, roleId, "owner6@a.com", "+919600000006", false);
        String token = loginAndGetAccessToken(staff);
        addWorkingHours(token, staff.id(), null);
        String patientId = registerPatient(token, "Q7", "+919999910007");
        ResponseEntity<Map> checkin = exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", staff.id().toString())), Map.class);
        String entryId = (String) checkin.getBody().get("id");

        ResponseEntity<Map> resp = exchange("/v1/queue/" + entryId + "/reorder", HttpMethod.POST, authedJsonBody(token, Map.of(
                "priority", true, "reason", "elderly patient")), Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("priority")).isEqualTo(true);
        assertThat(resp.getBody().get("priorityReason")).isEqualTo("elderly patient");
    }

    // NB-101: estimate must land within +/-25% of the true historical average x patients ahead.
    @Test
    void waitEstimateIsWithin25PercentOfHistoricalAverage() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doctor = seedStaff(tenant, roleId, "owner7@a.com", "+919600000007", false);
        String token = loginAndGetAccessToken(doctor);

        // ten past visits alternating 10 and 20 minutes check-in-to-invoice -> true average 15 min
        for (int i = 0; i < 10; i++) {
            int minutes = (i % 2 == 0) ? 10 : 20;
            String patientId = registerPatientWithDob(token, "Hist" + i, "+91960000" + (1100 + i));
            seedCompletedVisit(tenant.id(), doctor.id(), patientId, minutes);
        }

        // two patients currently ahead in today's queue
        String p1 = registerPatientWithDob(token, "Ahead1", "+919600001200");
        String p2 = registerPatientWithDob(token, "Ahead2", "+919600001201");
        exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", p1, "doctorId", doctor.id().toString())), Map.class);
        exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", p2, "doctorId", doctor.id().toString())), Map.class);

        ResponseEntity<Map> resp = exchange("/v1/queue/wait-estimate?doctorId=" + doctor.id(), HttpMethod.GET, authed(token), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("patientsAhead")).isEqualTo(2);
        assertThat(resp.getBody().get("basedOnHistory")).isEqualTo(false); // ACC-017: now the learned consult times (none yet), not billed history
        int estimated = ((Number) resp.getBody().get("estimatedMinutes")).intValue();
        int trueExpected = 30; // 15 min average x 2 patients ahead
        assertThat(estimated).isBetween((int) (trueExpected * 0.75), (int) (trueExpected * 1.25));
    }

    @Test
    void waitEstimateFallsBackToADefaultWithNoHistory() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doctor = seedStaff(tenant, roleId, "owner8@a.com", "+919600000008", false);
        String token = loginAndGetAccessToken(doctor);

        ResponseEntity<Map> resp = exchange("/v1/queue/wait-estimate?doctorId=" + doctor.id(), HttpMethod.GET, authed(token), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("patientsAhead")).isEqualTo(0);
        assertThat(resp.getBody().get("basedOnHistory")).isEqualTo(false);
        assertThat(resp.getBody().get("estimatedMinutes")).isEqualTo(0);
    }

    /** Directly seeds a completed, billed visit whose invoice landed exactly `minutesLater` after check-in. */
    private void seedCompletedVisit(UUID tenantId, UUID doctorId, String patientId, int minutesLater) {
        UUID queueEntryId = UUID.randomUUID();
        UUID invoiceId = UUID.randomUUID();
        inTenantTx(tenantId, () -> {
            jdbc.update("INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, status, created_at) " +
                            "VALUES (?,?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),CURRENT_DATE - INTERVAL '1 day', " +
                            "(SELECT COALESCE(MAX(token_number),0)+1 FROM queue_entries WHERE doctor_id = ?), 'completed', now() - INTERVAL '1 day')",
                    queueEntryId, tenantId, UUID.fromString(patientId), doctorId, tenantId, doctorId);
            jdbc.update("INSERT INTO invoices (id, tenant_id, queue_entry_id, patient_id, doctor_id, subtotal, tax, total, created_by, created_at) " +
                            "VALUES (?,?,?,?,?,100,0,100,?, (SELECT created_at FROM queue_entries WHERE id = ?) + (? || ' minutes')::interval)",
                    invoiceId, tenantId, queueEntryId, UUID.fromString(patientId), doctorId, doctorId, queueEntryId, minutesLater);
            return null;
        });
    }

    @Test
    void transferToAnotherDepartmentRequiresAReason() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff generalDoctor = seedStaff(tenant, roleId, "tr1@a.com", "+919600000031", false);
        SeededStaff dentist = seedStaff(tenant, roleId, "tr2@a.com", "+919600000032", false);
        String token = loginAndGetAccessToken(generalDoctor);
        addWorkingHours(token, generalDoctor.id(), null);
        addWorkingHours(token, dentist.id(), null);
        String generalId = (String) defaultDepartment(token).get("id");
        String dentalId = createDepartment(token, "Dental");
        configureFlowWithoutVitals(token, dentalId);
        exchange("/v1/departments/transfers", HttpMethod.POST, authedJsonBody(token, Map.of(
                "edges", List.of(Map.of("fromDepartmentId", generalId, "toDepartmentId", dentalId)))), List.class);
        String patientId = registerPatient(token, "TR", "+919999910031");
        String entryId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", generalDoctor.id().toString())), Map.class).getBody().get("id");
        for (String st : List.of("waiting", "vitals_pending", "vitals_done", "in_consult")) {
            exchange("/v1/queue/" + entryId + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", st)), Map.class);
        }
        ResponseEntity<Map> noReason = exchange("/v1/queue/" + entryId + "/transfer", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDepartmentId", dentalId, "doctorId", dentist.id().toString())), Map.class);
        assertThat(noReason.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(noReason.getBody().get("type")).asString().contains("transfer-reason-required");
        ResponseEntity<Map> badReason = exchange("/v1/queue/" + entryId + "/transfer", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDepartmentId", dentalId, "doctorId", dentist.id().toString(), "reason", "because")), Map.class);
        assertThat(badReason.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> longNote = exchange("/v1/queue/" + entryId + "/transfer", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDepartmentId", dentalId, "doctorId", dentist.id().toString(), "reason", "other", "reasonNote", "x".repeat(201))), Map.class);
        assertThat(longNote.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // nothing was closed by the rejected attempts
        List<Map<String, Object>> rows = exchange("/v1/queue", HttpMethod.GET, authed(token), List.class).getBody();
        assertThat(rows).filteredOn(r -> entryId.equals(r.get("id"))).extracting(r -> r.get("status")).containsExactly("in_consult");
    }

    @Test
    void worklistRowsCarryPatientDoctorWaitAndVisitTypeFields() {
        SeededTenant tenant = seedTenant();
        UUID roleId = seedFullAccessRole(tenant.id());
        SeededStaff doctor = seedStaff(tenant, roleId, "wl1@a.com", "+919600000033", false);
        String token = loginAndGetAccessToken(doctor);
        addWorkingHours(token, doctor.id(), null);
        String patientId = registerPatientWithDob(token, "Worklist Pat", "+919999910033");
        String entryId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        inTenantTx(tenant.id(), () -> jdbc.update(
                "UPDATE queue_entries SET created_at = now() - interval '12 minutes 30 seconds' WHERE id = ?", UUID.fromString(entryId)));

        List<Map<String, Object>> rows = exchange("/v1/queue", HttpMethod.GET, authed(token), List.class).getBody();
        Map<String, Object> row = rows.stream().filter(r -> entryId.equals(r.get("id"))).findFirst().orElseThrow();
        assertThat(row.get("gender")).isEqualTo("male");
        assertThat(((Number) row.get("ageYears")).intValue()).isGreaterThanOrEqualTo(30);
        assertThat(row.get("doctorName")).isNotNull();
        assertThat(((Number) row.get("waitMinutes")).intValue()).isEqualTo(12);
        assertThat(row.get("tokenNumber")).isEqualTo(1);
        assertThat(row.get("visitType")).isEqualTo("walk_in");
    }

    /** First 15-minute boundary at least 5 minutes ahead (hours in addWorkingHours run 00:00-23:45 UTC). */
    private static java.time.Instant nextQuarterHour() {
        long q = 15 * 60;
        long t = java.time.Instant.now().plusSeconds(5 * 60).getEpochSecond();
        return java.time.Instant.ofEpochSecond((t + q - 1) / q * q);
    }

    /** nextQuarterHour(), except in the last quarter of the UTC day (hours end 23:45, so 23:45 is not bookable):
     * then tomorrow 00:00, and the booking is moved to now so it is still "today" for the cap and check-in rules. */
    private void bookToday(UUID tenantId, Object apptId) {
        inTenantTx(tenantId, () -> jdbc.update(
                "UPDATE appointments SET start_time = now(), end_time = now() + interval '15 minutes' WHERE id = ?::uuid", String.valueOf(apptId)));
    }

    private static java.time.Instant bookableSlot() {
        java.time.Instant s = nextQuarterHour();
        var utc = java.time.ZoneOffset.UTC;
        return s.atZone(utc).toLocalTime().equals(java.time.LocalTime.of(23, 45))
                ? java.time.LocalDate.now(utc).plusDays(1).atStartOfDay(utc).toInstant() : s;
    }
}
