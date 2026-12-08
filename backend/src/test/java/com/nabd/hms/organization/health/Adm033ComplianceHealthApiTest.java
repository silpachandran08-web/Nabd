package com.nabd.hms.organization.health;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADM-033: GET /v1/setup/compliance-health. Nine lights in the card's order; licences red within 7 days; the KSA e-invoicing onboarding amber with its due date;
 * retention is the market default and says it cannot be shortened; a data-subject request past its due date is red; the breach drill (not built) is 'unknown'
 * while the other eight render; compliance:view only; cached 5 minutes per clinic.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm033ComplianceHealthApiTest extends ApiTestBase {

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired ComplianceHealthService service;
    @Autowired ClinicClock clinicClock;

    private record Clinic(SeededTenant t, String owner, String setupOnly) {
        UUID id() {
            return t.id();
        }
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("setup"), fullGrant("compliance"), fullGrant("patients"), fullGrant("inbox")), "a33-o-" + u + "@a.com", "+9195" + String.format("%08d", Math.abs(u.hashCode()) % 100_000_000), false);
        SeededStaff setup = seedStaff(t, seedRole(t.id(), "SetupOnly " + u, false, fullGrant("setup")), "a33-s-" + u + "@a.com", "+9194" + String.format("%08d", Math.abs(u.hashCode()) % 100_000_000), false);
        return new Clinic(t, loginAndGetAccessToken(owner), loginAndGetAccessToken(setup));
    }

    private List<Map> lights(Clinic c) {
        service.evict(c.id());
        ResponseEntity<Map> r = exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return (List<Map>) r.getBody().get("lights");
    }

    private Map light(Clinic c, String code) {
        return lights(c).stream().filter(l -> code.equals(l.get("code"))).findFirst().orElseThrow();
    }

    /** region is immutable after provisioning (trigger): flipped as superuser with triggers off, as the clock tests do (one connection, so the setting never leaks into the pool). */
    private void forceRegion(UUID tenantId, String region) {
        try (java.sql.Connection c = superuserConnection(); java.sql.Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("UPDATE tenants SET region_code = '" + region + "' WHERE id = '" + tenantId + "'");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        clinicClock.evict(tenantId);
    }

    @Test
    void nineLightsInTheCardsOrderForTheOwnerAndNothingForOtherRoles() {
        Clinic c = clinic();
        List<Map> l = lights(c);
        assertThat(l).extracting(m -> m.get("code")).containsExactly("licences", "tax_registration", "dpa", "data_residency", "retention", "consent_coverage", "patient_requests", "message_templates", "breach_drill");
        assertThat(l).allSatisfy(m -> assertThat(m.get("status")).isIn("green", "amber", "red", "unknown"));
        assertThat(l).allSatisfy(m -> assertThat(String.valueOf(m.get("summary"))).isNotBlank());
        assertThat(exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(c.setupOnly()), Map.class).getStatusCode()).as("setup:view alone is not enough").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/setup/compliance-health", HttpMethod.GET, new org.springframework.http.HttpEntity<Void>(new org.springframework.http.HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void aLicenceExpiringInThreeDaysIsRedWithTheCountAndALinkToTheRegister() {
        Clinic c = clinic();
        assertThat(light(c, "licences")).containsEntry("status", "amber").containsEntry("summary", "No licences registered yet");
        ResponseEntity<Map> add = exchange("/v1/setup/licences", HttpMethod.POST, authedJsonBody(c.owner(), Map.of("licenceType", "facility", "number", "L-33", "expiryDate", LocalDate.now().plusDays(3).toString(), "region", "IN")), Map.class);
        assertThat(add.getStatusCode()).as(String.valueOf(add.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat(light(c, "licences")).containsEntry("status", "red").containsEntry("summary", "1 expiring within 7 days").containsEntry("fixUrl", "/setup/licences");
    }

    @Test
    void aKsaClinicWithTheEinvoiceOnboardingDueIsAmberWithTheDueDate() {
        Clinic c = clinic();
        forceRegion(c.id(), "SA");
        su.update("UPDATE tenants SET tax_id = '300000000000003' WHERE id = ?", c.id());
        try {
            su.update("UPDATE regions SET einvoice_onboarding_due = DATE '2027-03-31' WHERE code = 'SA'");
            Map tax = light(c, "tax_registration");
            assertThat(tax).containsEntry("status", "amber");
            assertThat((String) tax.get("summary")).contains("ZATCA phase-2 onboarding is not done yet").contains("due 2027-03-31");
            su.update("UPDATE tenants SET tax_id = NULL WHERE id = ?", c.id());
            assertThat(light(c, "tax_registration")).as("no tax id on file").containsEntry("status", "red");
        } finally {
            su.update("UPDATE regions SET einvoice_onboarding_due = NULL WHERE code = 'SA'");
        }
        su.update("UPDATE tenants SET tax_id = '300000000000003' WHERE id = ?", c.id());
        assertThat((String) light(c, "tax_registration").get("summary")).as("no due date set for the market").doesNotContain("due ");
        assertThat(light(c, "data_residency")).as("Opus #4: no residency attestation exists, so it is never green").containsEntry("status", "unknown");
    }

    @Test
    void anIndianClinicWithAGstinAndNoEinvoiceSchemeIsGreen() {
        Clinic c = clinic();
        su.update("UPDATE tenants SET tax_id = '29ABCDE1234F1Z5', tax_id_type = 'GSTIN' WHERE id = ?", c.id());
        assertThat(light(c, "tax_registration")).containsEntry("status", "green");
    }

    @Test
    void retentionIsTheMarketDefaultAndSaysItCannotBeShortened() {
        Clinic c = clinic();
        Map r = light(c, "retention");
        assertThat(r).containsEntry("status", "green");
        assertThat((String) r.get("summary")).contains("Market default for IN").contains("cannot be shortened");
        assertThat(su.queryForObject("SELECT count(*) FROM retention_policies WHERE market = 'IN'", Integer.class)).isPositive();
    }

    @Test
    void residencyAndTheBreachDrillAreUnknownBecauseNothingAttestsThemAndTheOtherSevenStillRender() {
        Clinic c = clinic();
        List<Map> l = lights(c);
        assertThat(l.stream().filter(m -> "unknown".equals(m.get("status"))).map(m -> m.get("code"))).containsExactly("data_residency", "breach_drill");
        assertThat(l.stream().filter(m -> !"unknown".equals(m.get("status")))).hasSize(7);
    }

    @Test
    void aDataSubjectRequestPastItsDueDateMakesPatientRequestsRedAndLinksToThePrivacyQueue() {
        Clinic c = clinic();
        assertThat(light(c, "patient_requests")).containsEntry("status", "green");
        UUID p = inTenantTx(c.id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id",
                UUID.class, c.id(), "Dsr Patient", "+9190" + String.format("%08d", Math.abs(c.id().hashCode()) % 100_000_000)));
        su.update("INSERT INTO dsr_requests (tenant_id, patient_id, requester_type, requester_patient_id, type, channel, received_at, due_at) VALUES (?,?,'patient',?,'access','desk', now() - interval '40 days', now() - interval '10 days')", c.id(), p, p);
        Map l = light(c, "patient_requests");
        assertThat(l).containsEntry("status", "red").containsEntry("fixUrl", "/compliance");
        assertThat((String) l.get("summary")).contains("past the legal due date");
    }

    @Test
    void messageTemplatesAreGreenWhenApprovedAndRedWhenOneIsRejected() {
        Clinic c = clinic();
        assertThat(light(c, "message_templates")).containsEntry("status", "amber");
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, 'appt_reminder_24h', ?, 'en', 'UTILITY', 'x', 'Hi {{1}}', 1, 'approved')",
                c.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        assertThat(light(c, "message_templates")).containsEntry("status", "green");
        inTenantTx(c.id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) VALUES (?, 'recall_due', ?, 'en', 'UTILITY', 'x', 'Hi {{1}}', 1, 'rejected')",
                c.id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        assertThat(light(c, "message_templates")).containsEntry("status", "red");
    }

    @Test
    void theDpaIsRedUntilSignedAndTheCardIsCachedPerClinicUntilEvicted() {
        Clinic c = clinic();
        Clinic other = clinic();
        assertThat(light(c, "dpa")).containsEntry("status", "red");
        su.update("UPDATE tenants SET tax_id = '29ABCDE1234F1Z5' WHERE id = ?", c.id());
        ResponseEntity<Map> first = exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(c.owner()), Map.class);
        su.update("UPDATE tenants SET tax_id = NULL WHERE id = ?", c.id());
        ResponseEntity<Map> cached = exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(cached.getBody()).as("served from the 5-minute cache").isEqualTo(first.getBody());
        service.evict(c.id());
        Map tax = ((List<Map>) exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("lights")).get(1);
        assertThat(tax).containsEntry("status", "red");
        assertThat(((List<Map>) exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(other.owner()), Map.class).getBody().get("lights")).get(1)).as("another clinic has its own card").containsEntry("status", "red");
    }

    @Test
    void theDeclaredGrantsAreTheOwnerOnly() {
        Clinic c = clinic();
        UUID viewer = seedRole(c.id(), "ComplianceViewer " + UUID.randomUUID().toString().substring(0, 6), false, new ModuleGrant("compliance", true, false, false, false, false, false, false));
        String token = loginAndGetAccessToken(seedStaff(c.t(), viewer, "a33-v-" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9193" + String.format("%08d", Math.abs(viewer.hashCode()) % 100_000_000), false));
        assertThat(exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
