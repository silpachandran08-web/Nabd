package com.nabd.hms.reports;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-052: avg consult minutes, utilisation and revenue per consult hour per doctor, from the doctor rollup. */
class Adm052DoctorProductivityApiTest extends ApiTestBase {

    @Autowired RollupProjector projector;
    @Autowired ClinicClock clock;

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(String token) {
        return (List<Map<String, Object>>) exchange("/v1/reports/doctor-productivity", HttpMethod.GET, authed(token), Map.class).getBody().get("rows");
    }

    @Test
    void utilisationIsConsultMinutesOverScheduledSessionMinutesAndRevenueIsPerConsultHour() {
        SeededTenant tenant = seedTenant();
        SeededStaff owner = seedStaff(tenant, seedFullAccessRole(tenant.id()), "a52-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false);
        String token = loginAndGetAccessToken(owner);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", "Prod Pat", "phone", "+9199" + (10000000 + (int) (Math.random() * 89999999)), "dob", "1971-01-01", "gender", "male")), Map.class).getBody().get("id");
        String entry = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patient, "doctorId", owner.id().toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + entry + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", s)), Map.class);
        }
        ZoneId zone = clock.zone(tenant.id());
        LocalDate today = clock.today(tenant.id());
        Instant start = today.atTime(9, 10).atZone(zone).toInstant();
        inTenantTx(tenant.id(), () -> {
            jdbc.update("UPDATE queue_entry_events SET occurred_at = ? WHERE tenant_id = ? AND queue_entry_id = ?::uuid AND kind = 'transition' AND to_status = 'in_consult'",
                    Timestamp.from(start), tenant.id(), entry);
            jdbc.update("UPDATE queue_entry_events SET occurred_at = ? WHERE tenant_id = ? AND queue_entry_id = ?::uuid AND kind = 'transition' AND from_status = 'in_consult'",
                    Timestamp.from(start.plusSeconds(1500)), tenant.id(), entry); // a 25 minute consult
            jdbc.update("INSERT INTO doctor_working_hours (tenant_id, doctor_id, day_of_week, start_time, end_time) VALUES (?,?,?,?::time,?::time)",
                    tenant.id(), owner.id(), today.getDayOfWeek().getValue() % 7, "09:00", "11:30"); // 150 scheduled minutes
            projector.recomputeFlow(tenant.id(), today);
            jdbc.update("UPDATE doctor_daily_metrics SET collected = 500 WHERE tenant_id = ? AND doctor_id = ? AND day = ?", tenant.id(), owner.id(), java.sql.Date.valueOf(today));
            return null;
        });
        Map<String, Object> r = rows(token).get(0);
        assertThat(new BigDecimal(r.get("avgConsultMin").toString())).isEqualByComparingTo("25.0");
        assertThat(new BigDecimal(r.get("utilisationPct").toString())).isEqualByComparingTo("16.7");        // 25 / 150
        assertThat(new BigDecimal(r.get("revenuePerHour").toString())).isEqualByComparingTo("1200.00");     // 500 / (25 / 60)
        assertThat(r.toString()).doesNotContain("Prod Pat");
    }
}
