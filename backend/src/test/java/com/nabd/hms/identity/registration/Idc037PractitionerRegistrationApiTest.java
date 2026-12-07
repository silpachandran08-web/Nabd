package com.nabd.hms.identity.registration;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.identity.integration.AbdmGateway;
import com.nabd.hms.identity.internal.IdentityMigrateMain;
import com.nabd.hms.organization.licence.LicenceLifecycleJob;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IDC-037: a doctor's council registrations are verified once (HPR registry API, or an operator's review of an uploaded document) and shown
 * as verified to every facility whose staff point at her Practitioner; an expired registration reaches the licence lifecycle. Against a real
 * Postgres with the identity plane's own roles and Flyway (as Idc033PersonLinkApiTest); the HPR gateway is a fake. Passwords are throwaway.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@Import(Idc037PractitionerRegistrationApiTest.Fake.class)
class Idc037PractitionerRegistrationApiTest extends ApiTestBase {

    private static final String OWNER_PW = "t_" + UUID.randomUUID();
    private static final String RUNTIME_PW = "t_" + UUID.randomUUID();
    private static final JdbcTemplate SU = new JdbcTemplate(superuserDataSource());
    private static final AtomicInteger N = new AtomicInteger((int) (System.nanoTime() % 1_000_000));

    static {
        try {
            String sql = Files.readString(Path.of("../infra/db/bootstrap-identity-roles.sql"))
                    .replace(":'identity_owner_pw'", "'" + OWNER_PW + "'").replace(":'identity_pw'", "'" + RUNTIME_PW + "'");
            SU.execute(sql);
            IdentityMigrateMain.migrate(superuserDataSource().getUrl(), "nabd_identity_owner", OWNER_PW, "filesystem:../db/identity/migrations");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void identityPlane(DynamicPropertyRegistry r) {
        r.add("app.identity.db.url", () -> superuserDataSource().getUrl());
        r.add("app.identity.db.user", () -> "nabd_identity");
        r.add("app.identity.db.password", () -> RUNTIME_PW);
    }

    @AfterAll
    static void cleanUp() {
        // leave the shared container as other suites expect it: no identity schema and no identity roles
        SU.execute("DROP OWNED BY nabd_identity CASCADE");
        SU.execute("DROP OWNED BY nabd_identity_owner CASCADE");
        SU.execute("DROP ROLE nabd_identity_owner");
        SU.execute("DROP ROLE nabd_identity");
    }

    static final class FakeGateway implements AbdmGateway {
        final List<String> calls = new CopyOnWriteArrayList<>();
        
        @Override public boolean facilityExists(String id) { return true; }

        @Override
        public boolean professionalExists(String id) {
            calls.add(id);
            if ("down@abdm".equals(id)) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "abdm-unavailable", "ABDM unavailable", "down");
            }
            return id.startsWith("dr.known");
        }
    }

    static final FakeGateway GATEWAY = new FakeGateway();

    @TestConfiguration
    static class Fake {
        @Bean @Primary AbdmGateway fakeAbdmGateway() { return GATEWAY; }
    }

    @Autowired LicenceLifecycleJob licenceJob;

    @BeforeEach
    void reset() {
        GATEWAY.calls.clear();
    }

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, SeededStaff doctor, String doctorToken) {
    }

    private static String phone() {
        return "+9197" + String.format("%08d", 10_000_000 + N.getAndIncrement());
    }

    /** An owner (staff:edit, staff:view) and a doctor without staff rights, both named so a second clinic can match or not match. */
    private Clinic clinic(String doctorName, boolean abdm) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o37-" + UUID.randomUUID() + "@a.com", phone(), false);
        UUID doctorRole = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, doctorRole, "d37-" + UUID.randomUUID() + "@a.com", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET name = ?, is_clinician = true WHERE id = ?", doctorName, doctor.id()));
        if (abdm) {
            inTenantTx(t.id(), () -> jdbc.update("INSERT INTO tenant_integrations_abdm (tenant_id, enabled, hfr_id, verified_at, updated_by) VALUES (?, true, 'HFR-1', now(), ?)", t.id(), owner.id()));
        }
        return new Clinic(t, owner, loginAndGetAccessToken(owner), doctor, loginAndGetAccessToken(doctor));
    }

    private static String doctorName() {
        return "Asha Rao " + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private ResponseEntity<Map> post(String token, String path, Object body) {
        return exchange(path, HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private UUID link(Clinic c, SeededStaff who, String token) {
        ResponseEntity<Map> r = post(token, "/v1/identity/practitioners", Map.of("staffId", who.id().toString()));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return UUID.fromString((String) r.getBody().get("practitionerId"));
    }

    private ResponseEntity<Map> addReg(String token, UUID practitioner, String registry, String number, Object validUntil, UUID doc) {
        java.util.Map<String, Object> b = new java.util.LinkedHashMap<>();
        b.put("registry", registry);
        b.put("number", number);
        b.put("specialty", "General medicine");
        if (validUntil != null) {
            b.put("validUntil", validUntil.toString());
        }
        if (doc != null) {
            b.put("documentRef", doc.toString());
        }
        return post(token, "/v1/identity/practitioners/" + practitioner + "/registrations", b);
    }

    private List<Map<String, Object>> staffRegs(String token) {
        ResponseEntity<List> r = exchange("/v1/identity/staff-registrations", HttpMethod.GET, authed(token), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private long events(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'identity.registration.verified.v1'", Long.class, c.t().id()));
    }

    private long audits(Clinic c, String action) {
        return SU.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Long.class, c.t().id(), action);
    }

    /** A number the fake registry knows; unique per call because a registration number is held once per region. */
    private static String hpr() {
        return "dr.known" + N.incrementAndGet() + "@abdm";
    }

    // ---- AC1: HPR registry verification, REGISTRY_API ----

    @Test
    void hprRegistrationIsVerifiedThroughTheRegistryOnceAndSharedWithTheLicenceRegister() {
        Clinic c = clinic(doctorName(), true);
        UUID p = link(c, c.doctor(), c.doctorToken()); // the doctor links herself
        ResponseEntity<Map> added = addReg(c.doctorToken(), p, "HPR", hpr(), LocalDate.now().plusYears(2), null);
        assertThat(added.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(added.getBody()).containsEntry("status", "pending");
        String reg = (String) added.getBody().get("registrationId");

        assertThat(post(c.doctorToken(), "/v1/identity/registrations/" + reg + "/verify", Map.of("method", "REGISTRY_API")).getStatusCode())
                .as("a doctor without staff:edit does not verify").isEqualTo(HttpStatus.FORBIDDEN);
        long t0 = System.nanoTime();
        ResponseEntity<Map> v = post(c.ownerToken(), "/v1/identity/registrations/" + reg + "/verify", Map.of("method", "REGISTRY_API"));
        assertThat(v.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(System.nanoTime() - t0).as("with the registry answering, well inside 10 s").isLessThan(10_000_000_000L);
        assertThat(v.getBody()).containsEntry("method", "REGISTRY_API").containsKey("verifiedAt");

        Map<String, Object> row = SU.queryForMap("SELECT status, verification_method, verified_at, verified_by FROM identity.practitioner_registrations WHERE id = ?::uuid", reg);
        assertThat(row).containsEntry("status", "verified").containsEntry("verification_method", "REGISTRY_API");
        assertThat(row.get("verified_at")).isNotNull();
        assertThat(events(c)).isEqualTo(1);
        assertThat(audits(c, "identity.registration_verified")).isEqualTo(1);

        // idempotent: same answer, no second registry call, event or audit row
        ResponseEntity<Map> again = post(c.ownerToken(), "/v1/identity/registrations/" + reg + "/verify", Map.of("method", "REGISTRY_API"));
        assertThat(again.getBody().get("verifiedAt")).isEqualTo(v.getBody().get("verifiedAt"));
        assertThat(GATEWAY.calls).hasSize(1);
        assertThat(events(c)).isEqualTo(1);

        // the clinician entry reached the register (expiry alerts and booking follow ADM-032)
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM licence_registry WHERE tenant_id = ? AND holder_id = ? AND licence_type = 'clinician' AND issuing_body = 'HPR'",
                Long.class, c.t().id(), c.doctor().id()))).isEqualTo(1L);
        List<Map<String, Object>> list = staffRegs(c.ownerToken());
        assertThat(list).hasSize(1);
        Map<String, Object> only = ((List<Map<String, Object>>) list.get(0).get("registrations")).get(0);
        assertThat(only).containsEntry("registry", "HPR").containsEntry("state", "verified").containsEntry("verificationMethod", "REGISTRY_API");
        assertThat(String.valueOf(only.get("numberHint"))).doesNotContain("known");
    }

    @Test
    void registryRefusesUnknownNumbersAndRegistriesWithoutAnApiAndAFailingRegistryIsNeverCachedAsKnown() {
        Clinic c = clinic(doctorName(), true);
        UUID p = link(c, c.doctor(), c.doctorToken());
        String unknown = (String) addReg(c.ownerToken(), p, "HPR", "nobody" + N.incrementAndGet() + "@abdm", null, null).getBody().get("registrationId");
        ResponseEntity<Map> r = post(c.ownerToken(), "/v1/identity/registrations/" + unknown + "/verify", Map.of("method", "REGISTRY_API"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(r.getBody().get("type"))).endsWith("registry-mismatch");

        String dha = (String) addReg(c.ownerToken(), p, "DHA", "DHA-123", null, UUID.randomUUID()).getBody().get("registrationId");
        assertThat(String.valueOf(post(c.ownerToken(), "/v1/identity/registrations/" + dha + "/verify", Map.of("method", "REGISTRY_API")).getBody().get("type"))).endsWith("registry-mismatch");
        assertThat(String.valueOf(post(c.ownerToken(), "/v1/identity/registrations/" + dha + "/verify", Map.of("method", "DOCUMENT_REVIEW")).getBody().get("type")))
                .as("a clinic never reviews documents").endsWith("operator-review-only");

        String down = (String) addReg(c.ownerToken(), p, "HPR", "down@abdm", null, null).getBody().get("registrationId");
        assertThat(post(c.ownerToken(), "/v1/identity/registrations/" + down + "/verify", Map.of("method", "REGISTRY_API")).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(SU.queryForObject("SELECT status FROM identity.practitioner_registrations WHERE id = ?::uuid", String.class, down)).isEqualTo("pending");
        assertThat(events(c)).isZero();
    }

    @Test
    void aClinicWithAbdmOffCannotCallTheRegistry() {
        Clinic c = clinic(doctorName(), false);
        UUID p = link(c, c.doctor(), c.ownerToken());
        String reg = (String) addReg(c.ownerToken(), p, "HPR", hpr(), null, null).getBody().get("registrationId");
        ResponseEntity<Map> r = post(c.ownerToken(), "/v1/identity/registrations/" + reg + "/verify", Map.of("method", "REGISTRY_API"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(GATEWAY.calls).isEmpty();
    }

    // ---- AC2: document upload + operator approval ----

    @Test
    void anOperatorApprovesAnUploadedDhaLicenceAndTheVerifiedAtIsRecorded() {
        Clinic c = clinic(doctorName(), false);
        UUID p = link(c, c.doctor(), c.doctorToken());
        UUID doc = UUID.randomUUID();
        String reg = (String) addReg(c.doctorToken(), p, "DHA", "DHA-" + N.incrementAndGet(), LocalDate.now().plusYears(1), doc).getBody().get("registrationId");
        String noDoc = (String) addReg(c.doctorToken(), p, "SCFHS", "SC-" + N.incrementAndGet(), null, null).getBody().get("registrationId");

        String op = platformLoginAndGetAccessToken(seedOperator("sup37-" + UUID.randomUUID() + "@nabd.health", "support_engineer", false));
        String billing = platformLoginAndGetAccessToken(seedOperator("bil37-" + UUID.randomUUID() + "@nabd.health", "billing", false));
        assertThat(exchange("/v1/platform/identity/registrations", HttpMethod.GET, authed(billing), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/platform/identity/registrations", HttpMethod.GET, authed(c.ownerToken()), Map.class).getStatusCode().value())
                .as("a clinic token opens nothing on the operator API").isIn(401, 403);

        List<Map<String, Object>> queue = exchange("/v1/platform/identity/registrations", HttpMethod.GET, authed(op), List.class).getBody();
        assertThat(queue).extracting(m -> m.get("registrationId")).contains(reg).doesNotContain(noDoc);

        assertThat(post(billing, "/v1/platform/identity/registrations/" + reg + "/verify", Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(post(op, "/v1/platform/identity/registrations/" + noDoc + "/verify", Map.of()).getBody().get("type"))).endsWith("document-missing");

        ResponseEntity<Map> ok = post(op, "/v1/platform/identity/registrations/" + reg + "/verify", Map.of("note", "document matches the register"));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("method", "DOCUMENT_REVIEW").containsEntry("changed", true);
        Map<String, Object> row = SU.queryForMap("SELECT status, verification_method, verified_at FROM identity.practitioner_registrations WHERE id = ?::uuid", reg);
        assertThat(row).containsEntry("status", "verified").containsEntry("verification_method", "DOCUMENT_REVIEW");
        assertThat(row.get("verified_at")).isNotNull();
        assertThat(events(c)).as("the facility that asked hears of it").isEqualTo(1);
        assertThat(audits(c, "platform.practitioner_registration_verified")).isEqualTo(1);

        ResponseEntity<Map> again = post(op, "/v1/platform/identity/registrations/" + reg + "/verify", Map.of());
        assertThat(again.getBody()).containsEntry("changed", false);
        assertThat(events(c)).isEqualTo(1);
        assertThat(audits(c, "platform.practitioner_registration_verified")).isEqualTo(1);

        // the clinic's next lifecycle pass picks the operator's approval up and puts it in the register
        licenceJob.runOnce();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM licence_registry WHERE tenant_id = ? AND holder_id = ? AND issuing_body = 'DHA'",
                Long.class, c.t().id(), c.doctor().id()))).isEqualTo(1L);
    }

    // ---- AC3: backfill ----

    @Test
    void backfillCreatesPractitionersAndUnverifiedRegistrationsAndARerunChangesNothing() {
        Clinic c = clinic(doctorName(), false);
        String number = "MC-" + N.incrementAndGet();
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE staff SET professional_registration_no = ?, hpr_id = ?, hpr_verified_at = now() WHERE id = ?", number, "bf" + N.incrementAndGet() + "@abdm", c.doctor().id()));

        ResponseEntity<Map> dry = post(c.ownerToken(), "/v1/identity/practitioners/backfill", Map.of());
        assertThat(dry.getBody()).containsEntry("dryRun", true).containsEntry("practitioners", 1).containsEntry("registrations", 2);
        assertThat(SU.queryForObject("SELECT count(*) FROM identity.practitioner_registrations WHERE number = ?", Long.class, number)).isZero();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT practitioner_ref FROM staff WHERE id = ?", String.class, c.doctor().id()))).isNull();

        ResponseEntity<Map> real = exchange("/v1/identity/practitioners/backfill?dryRun=false", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of()), Map.class);
        assertThat(real.getBody()).containsEntry("dryRun", false).containsEntry("practitioners", 1).containsEntry("registrations", 2);
        String ref = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT practitioner_ref FROM staff WHERE id = ?", String.class, c.doctor().id()));
        assertThat(ref).isNotNull();
        assertThat(SU.queryForList("SELECT registry || ':' || status FROM identity.practitioner_registrations WHERE practitioner_id = ?::uuid ORDER BY registry", String.class, ref))
                .containsExactly("HPR:pending", "UNSPECIFIED:pending");

        ResponseEntity<Map> rerun = exchange("/v1/identity/practitioners/backfill?dryRun=false", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of()), Map.class);
        assertThat(rerun.getBody()).containsEntry("practitioners", 0).containsEntry("registrations", 0);
        assertThat(post(c.doctorToken(), "/v1/identity/practitioners/backfill", Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---- AC4: expiry ----

    @Test
    void anExpiredRegistrationShowsExpiredHidesTheDoctorFromBookingAndAlertsTheOwner() {
        Clinic c = clinic(doctorName(), true);
        UUID p = link(c, c.doctor(), c.ownerToken());
        String reg = (String) addReg(c.ownerToken(), p, "HPR", "nobody" + N.incrementAndGet() + "@abdm", LocalDate.now().plusDays(1), null).getBody().get("registrationId");
        assertThat(post(c.ownerToken(), "/v1/identity/registrations/" + reg + "/verify", Map.of("method", "REGISTRY_API")).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT); // unknown id: stays pending
        // verified once with a date still ahead, then the date passes
        String ok = (String) addReg(c.ownerToken(), p, "HPR", hpr(), LocalDate.now().plusDays(1), null).getBody().get("registrationId");
        assertThat(post(c.ownerToken(), "/v1/identity/registrations/" + ok + "/verify", Map.of("method", "REGISTRY_API")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT bookable_online FROM staff WHERE id = ?", Boolean.class, c.doctor().id()))).isTrue();

        SU.update("UPDATE identity.practitioner_registrations SET valid_until = ?::date, valid_from = NULL WHERE id = ?::uuid", LocalDate.now().minusDays(2).toString(), ok);
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE licence_registry SET expiry_date = ?::date WHERE holder_id = ?", LocalDate.now().minusDays(2).toString(), c.doctor().id()));
        licenceJob.runOnce(); // sync sees the date moved, the lifecycle lapses it

        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT bookable_online FROM staff WHERE id = ?", Boolean.class, c.doctor().id()))).isFalse();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'organization.licence.lapsed.v1'", Long.class, c.t().id())))
                .as("the owner is alerted through the ADM-032 licence event").isEqualTo(1L);
        Map<String, Object> shown = ((List<Map<String, Object>>) staffRegs(c.ownerToken()).get(0).get("registrations")).stream().filter(m -> ok.equals(m.get("id"))).findFirst().orElseThrow();
        assertThat(shown).containsEntry("state", "expired");
    }

    // ---- sharing and isolation ----

    @Test
    void theSameDoctorAtAnotherFacilityJoinsTheVerifiedRegistrationAndAnotherDoctorCannotClaimIt() {
        String name = doctorName();
        Clinic a = clinic(name, true);
        UUID pa = link(a, a.doctor(), a.ownerToken());
        String number = "SC-" + N.incrementAndGet();
        String reg = (String) addReg(a.ownerToken(), pa, "SCFHS", number, LocalDate.now().plusYears(1), UUID.randomUUID()).getBody().get("registrationId");
        String op = platformLoginAndGetAccessToken(seedOperator("sup37b-" + UUID.randomUUID() + "@nabd.health", "super_admin", false));
        assertThat(post(op, "/v1/platform/identity/registrations/" + reg + "/verify", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);

        Clinic b = clinic(name, false); // same doctor, another facility
        UUID pb = link(b, b.doctor(), b.doctorToken());
        ResponseEntity<Map> joined = addReg(b.doctorToken(), pb, "SCFHS", number.toLowerCase(), LocalDate.now().plusYears(1), null);
        assertThat(joined.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(joined.getBody()).containsEntry("status", "verified").containsEntry("practitionerId", pa.toString());
        Map<String, Object> seenByB = staffRegs(b.ownerToken()).get(0);
        assertThat(seenByB).containsEntry("practitionerId", pa.toString());
        assertThat(((List<Map<String, Object>>) seenByB.get("registrations")).get(0)).containsEntry("state", "verified").containsEntry("verificationMethod", "DOCUMENT_REVIEW");
        assertThat(SU.queryForObject("SELECT count(*) FROM identity.practitioners WHERE id = ?::uuid", Long.class, pb.toString())).as("her empty second record is gone").isZero();

        Clinic x = clinic(doctorName(), false); // somebody else claiming the number
        UUID px = link(x, x.doctor(), x.doctorToken());
        ResponseEntity<Map> claim = addReg(x.doctorToken(), px, "SCFHS", number, null, null);
        assertThat(claim.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(claim.getBody().get("type"))).endsWith("registration-exists");
        assertThat(addReg(a.ownerToken(), pa, "SCFHS", number, null, null).getStatusCode()).as("the same practitioner twice").isEqualTo(HttpStatus.CONFLICT);

        // a clinic never touches another clinic's practitioner or registration
        assertThat(addReg(x.ownerToken(), pa, "NMC", "N-" + N.incrementAndGet(), null, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(x.ownerToken(), "/v1/identity/registrations/" + reg + "/verify", Map.of("method", "REGISTRY_API")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(staffRegs(x.ownerToken())).extracting(m -> m.get("practitionerId")).containsExactly(px.toString());
        // her second record is gone: the clinic's staff now point at the first one
        assertThat(addReg(b.ownerToken(), pb, "NMC", "N-" + N.incrementAndGet(), null, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aDoctorCannotLinkAnotherStaffMemberAndAnInvalidBodyIsRejected() {
        Clinic c = clinic(doctorName(), false);
        assertThat(post(c.doctorToken(), "/v1/identity/practitioners", Map.of("staffId", c.owner().id().toString())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID p = link(c, c.doctor(), c.doctorToken());
        assertThat(link(c, c.doctor(), c.doctorToken())).as("linking twice answers the same practitioner").isEqualTo(p);
        assertThat(addReg(c.doctorToken(), p, "BOGUS", "X1", null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(addReg(c.doctorToken(), p, "NMC", "bad number!", null, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(c.doctorToken(), "/v1/identity/practitioners/" + p + "/registrations", Map.of("registry", "NMC", "number", "N1", "validFrom", "2030-01-02", "validUntil", "2030-01-01")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
