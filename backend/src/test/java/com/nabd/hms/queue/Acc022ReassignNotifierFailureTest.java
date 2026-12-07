package com.nabd.hms.queue;

import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.shared.notify.NotificationRequest;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** ACC-022: a notifier failure of any kind (not only a missing template) must never abort the reassign. */
class Acc022ReassignNotifierFailureTest extends ApiTestBase {

    @MockitoBean NotificationService port;

    @Test
    void reassignStillSucceedsWhenTheNotifierThrowsARuntimeException() {
        when(port.request(any(NotificationRequest.class))).thenThrow(new IllegalStateException("boom"));
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff a = seedStaff(t, role, "a" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        SeededStaff b = seedStaff(t, role, "b" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
        String token = loginAndGetAccessToken(a);
        String pid = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Aye Zed", "phone", "+919771234560", "dob", "1950-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", pid, "doctorId", a.id().toString())), Map.class).getBody().get("id");
        var r = exchange("/v1/queue/" + entry + "/reassign", HttpMethod.POST, authedJsonBody(token, Map.of(
                "toDoctorId", b.id().toString(), "expectedStatus", "checked_in", "reasonCode", "balance_load")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
