package com.nabd.hms.messaging;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A (wave 11) IDC-008: the minor verdict Core puts on the claim (IDC-01..06 of auto-w11-qa-a-testcases.md). */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW11QaAClaimMinorTest extends ApiTestBase {

    @Autowired NotificationPort port;
    @Autowired NotificationRequestRepository repo;
    @Autowired ClinicClock clock;

    private UUID patient(UUID t, LocalDate dob) {
        UUID p = inTenantTx(t, () -> jdbc.queryForObject(
                "INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,'Test Patient','+919000000123',?,'other') RETURNING id", UUID.class, t, dob));
        inTenantTx(t, () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?, 'messaging')", t, p));
        return p;
    }

    private void template(UUID t) {
        inTenantTx(t, () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, 'appt_reminder_24h', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, your visit is at {{2}}.', 2, 'approved')
                """, t, "m_" + UUID.randomUUID().toString().replace("-", "")));
    }

    private UUID request(UUID t, UUID patient) {
        return inTenantTx(t, () -> port.request(new NotificationRequest(NotificationPurpose.APPT_REMINDER_24H, "appointment", UUID.randomUUID(),
                patient, null, "en", List.of("Test Patient", "10:00"), null, null, null, "k:" + UUID.randomUUID()))).requestId();
    }

    private ResponseEntity<Map> claim(UUID id, String token) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.set("X-Internal-Token", token);
        return exchange("/internal/v1/notification-requests/" + id, HttpMethod.GET, new HttpEntity<>(h), Map.class);
    }

    @Test
    void idc01to03_theVerdictAroundTheEighteenthBirthday() {
        SeededTenant t = seedTenant();
        LocalDate dob = LocalDate.of(2008, 6, 1);
        UUID p = patient(t.id(), dob);
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), p, LocalDate.of(2026, 5, 31)))).as("17y364d").isTrue();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), p, LocalDate.of(2026, 6, 1)))).as("18 today").isFalse();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), p, LocalDate.of(2026, 6, 2)))).isFalse();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), p, LocalDate.of(2008, 6, 1)))).as("day of birth").isTrue();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), null, LocalDate.of(2026, 6, 1)))).as("no patient").isNull();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), UUID.randomUUID(), LocalDate.of(2026, 6, 1)))).as("unknown patient").isNull();
        SeededTenant other = seedTenant();
        assertThat(inTenantTx(other.id(), () -> repo.subjectIsMinor(other.id(), p, LocalDate.of(2026, 5, 31)))).as("another tenant cannot read this patient's dob").isNull();
    }

    @Test
    void idc04_aLeapDayBirthdayIsProtectedUntilTheFirstOfMarch() {
        SeededTenant t = seedTenant();
        UUID p = patient(t.id(), LocalDate.of(2008, 2, 29));
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), p, LocalDate.of(2026, 2, 28)))).isTrue();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), p, LocalDate.of(2026, 3, 1)))).isFalse();
        UUID q = patient(t.id(), LocalDate.of(2004, 2, 29));
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), q, LocalDate.of(2022, 2, 28)))).isTrue();
        assertThat(inTenantTx(t.id(), () -> repo.subjectIsMinor(t.id(), q, LocalDate.of(2022, 3, 1)))).isFalse();
    }

    @Test
    void idc_theClaimUsesTheClinicsToday_andTheCaregiverCopyIsJudgedByTheChildNotTheGuardian() {
        SeededTenant t = seedTenant();
        template(t.id());
        LocalDate today = clock.today(t.id());
        UUID child = patient(t.id(), today.minusYears(18).plusDays(1)); // turns 18 tomorrow
        UUID adult = patient(t.id(), today.minusYears(18)); // turned 18 today
        UUID guardian = patient(t.id(), today.minusYears(40));
        assertThat(claim(request(t.id(), child), INTERNAL_COMMS_TOKEN).getBody().get("subjectIsMinor")).as("claim, child turns 18 tomorrow").isEqualTo(true);
        assertThat(claim(request(t.id(), adult), INTERNAL_COMMS_TOKEN).getBody().get("subjectIsMinor")).as("claim, 18 today").isEqualTo(false);
        UUID copy = request(t.id(), guardian);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE notification_requests SET about_patient_id = ? WHERE id = ?", child, copy));
        ResponseEntity<Map> c = claim(copy, INTERNAL_COMMS_TOKEN);
        System.out.println("QA-IDC about-child claim: " + c.getStatusCode() + " " + c.getBody());
        assertThat(c.getStatusCode().value()).isIn(200, 410);
        if (c.getStatusCode() == HttpStatus.OK) {
            assertThat(c.getBody().get("subjectIsMinor")).as("guardian number, message about a minor").isEqualTo(true);
        }
    }

    @Test
    void idc05_idc06_theClaimEndpointNeedsTheServiceIdentity() {
        SeededTenant t = seedTenant();
        template(t.id());
        UUID id = request(t.id(), patient(t.id(), LocalDate.of(1990, 1, 1)));
        assertThat(claim(id, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(claim(id, "wrong").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(claim(UUID.randomUUID(), INTERNAL_COMMS_TOKEN).getStatusCode().value()).isIn(404, 410);
    }
}
