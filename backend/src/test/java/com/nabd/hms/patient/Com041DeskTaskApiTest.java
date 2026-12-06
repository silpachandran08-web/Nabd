package com.nabd.hms.patient;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-041: the desk sees open alerts (a locked phone) for its own clinic only, and marks one done once, with an audit row. */
@SuppressWarnings({"rawtypes", "unchecked"})
class Com041DeskTaskApiTest extends ApiTestBase {

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private String staff(SeededTenant t) throws Exception {
        return loginAndGetAccessToken(seedStaff(t, seedFullAccessRole(t.id()), "dt" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false));
    }

    private UUID task(SeededTenant t) {
        UUID p = inTenantTx(t.id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,'Asha Rao',?,'1988-08-14','female') RETURNING id",
                UUID.class, t.id(), "+9197" + (10000000 + (int) (Math.random() * 89999999))));
        return inTenantTx(t.id(), () -> jdbc.queryForObject("INSERT INTO patient_desk_tasks (tenant_id, kind, patient_id) VALUES (?, 'phone_reverify_locked', ?) RETURNING id", UUID.class, t.id(), p));
    }

    @Test
    void listsOpenAlertsOfOwnClinicOnlyAndDoneIsOnceAndAudited() throws Exception {
        SeededTenant a = seedTenant(), b = seedTenant();
        String sa = staff(a), sb = staff(b);
        UUID t = task(a);
        task(b);

        ResponseEntity<List> list = exchange("/v1/patients/desk-tasks", HttpMethod.GET, new HttpEntity<>(authed(sa).getHeaders()), List.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list.getBody()).hasSize(1);
        Map row = (Map) list.getBody().get(0);
        assertThat(row.get("id")).isEqualTo(t.toString());
        assertThat(row.get("kind")).isEqualTo("phone_reverify_locked");
        assertThat(row.get("patientName")).isEqualTo("Asha Rao");

        assertThat(exchange("/v1/patients/desk-tasks/" + t + "/done", HttpMethod.POST, authed(sb), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/patients/desk-tasks/" + t + "/done", HttpMethod.POST, authed(sa), Map.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(exchange("/v1/patients/desk-tasks/" + t + "/done", HttpMethod.POST, authed(sa), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, new HttpEntity<>(authed(sa).getHeaders()), List.class).getBody()).isEmpty();
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'patient.desk_task_done'", Integer.class, a.id())).isEqualTo(1);
        assertThat(exchange("/v1/patients/desk-tasks", HttpMethod.GET, HttpEntity.EMPTY, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
