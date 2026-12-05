package com.nabd.hms.queue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** W10 QA-A, CLN-043: the packageSession flag on appointments (P1-P5). */
@SuppressWarnings({"unchecked", "rawtypes"})
class W10QaAPackageChipApiTest extends BookingRequestTestBase {

    private String soldPackage(Clinic c) {
        ResponseEntity<Map> pkg = post("/v1/packages", c.staffToken(), Map.of("name", "Laser 3", "packageType", "session", "price", 3000.00, "taxInclusive", false,
                "validityDays", 60, "validityStarts", "purchase_date", "graceDays", 7, "eligibleDoctorIds", List.of(c.doctorId().toString()),
                "items", List.of(Map.of("itemType", "service_session", "name", "Laser", "quantity", 3, "unitListPrice", 1200.00, "taxRatePercent", 0))));
        String packageId = (String) pkg.getBody().get("id");
        post("/v1/packages/" + packageId + "/activate", c.staffToken(), Map.of());
        return (String) post("/v1/packages/sell", c.staffToken(), Map.of("patientId", c.patientA().toString(), "packageId", packageId, "paymentMethod", "cash")).getBody().get("id");
    }

    private Map<String, Object> listed(String token, UUID patient, Object appointmentId) {
        ResponseEntity<Map> r = exchange("/v1/appointments?patientId=" + patient, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return ((List<Map<String, Object>>) r.getBody().get("data")).stream().filter(a -> appointmentId.toString().equals(a.get("id"))).findFirst().orElseThrow();
    }

    @Test
    void chipIsTrueOnlyForABookedOrRedeemedPackageSessionAndIsTenantScoped() {
        Clinic c = clinic();
        setPolicy(c, "auto", 40, 10);
        String instance = soldPackage(c);
        ResponseEntity<Map> ok = route(c, c.refA(), c.slot(1), Map.of("packageInstanceId", instance));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID pkgAppt = UUID.fromString((String) ok.getBody().get("appointmentId"));

        // P1 + P4
        assertThat(listed(c.staffToken(), c.patientA(), pkgAppt)).containsEntry("packageSession", true);
        ResponseEntity<Map> one = exchange("/v1/appointments/" + pkgAppt, HttpMethod.GET, authed(c.staffToken()), Map.class);
        assertThat(one.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one.getBody()).containsEntry("packageSession", true);

        // P2: a plain appointment of the same patient
        giveHistory(c, c.patientA());
        ResponseEntity<Map> all = exchange("/v1/appointments?patientId=" + c.patientA(), HttpMethod.GET, authed(c.staffToken()), Map.class);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) all.getBody().get("data");
        assertThat(rows).hasSize(2);
        assertThat(rows).filteredOn(a -> !pkgAppt.toString().equals(a.get("id"))).allSatisfy(a -> assertThat(a).containsEntry("packageSession", false));

        // redeemed still counts, cancelled does not (P3)
        su().update("UPDATE package_redemptions SET status = 'redeemed' WHERE appointment_id = ?", pkgAppt);
        assertThat(listed(c.staffToken(), c.patientA(), pkgAppt)).containsEntry("packageSession", true);
        su().update("UPDATE package_redemptions SET status = 'cancelled' WHERE appointment_id = ?", pkgAppt);
        assertThat(listed(c.staffToken(), c.patientA(), pkgAppt)).containsEntry("packageSession", false);
        assertThat(exchange("/v1/appointments/" + pkgAppt, HttpMethod.GET, authed(c.staffToken()), Map.class).getBody()).containsEntry("packageSession", false);

        // P5: another clinic sees neither the appointment nor a chip
        Clinic other = clinic();
        ResponseEntity<Map> theirs = exchange("/v1/appointments?patientId=" + c.patientA(), HttpMethod.GET, authed(other.staffToken()), Map.class);
        assertThat((List) theirs.getBody().get("data")).isEmpty();
        assertThat(exchange("/v1/appointments/" + pkgAppt, HttpMethod.GET, authed(other.staffToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
