package com.nabd.hms.exchange;

import com.nabd.hms.common.WhatsAppOtpSender;
import com.nabd.hms.identity.internal.IdentityMigrateMain;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IDC-054: the group directory over the Person graph, against a real Postgres with the identity plane (as Idc033PersonLinkApiTest).
 * Patients are linked to Persons through the real OTP flow; every lookup goes through the HTTP API with real staff tokens. Passwords are
 * throwaway test values.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc054ChainDirectoryApiTest extends ApiTestBase {

    private static final String OWNER_PW = "t_" + UUID.randomUUID();
    private static final String RUNTIME_PW = "t_" + UUID.randomUUID();
    private static final JdbcTemplate SU = new JdbcTemplate(superuserDataSource());
    private static final AtomicInteger N = new AtomicInteger((int) (System.nanoTime() % 1_000_000));
    private static final String DOB = "1988-08-08";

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

    @TestConfiguration
    static class OtpCaptor {
        @Bean
        @Primary
        Captor idc054Captor() {
            return new Captor();
        }
    }

    static class Captor implements WhatsAppOtpSender {
        final Map<String, String> last = new ConcurrentHashMap<>();

        @Override
        public void send(String mobilePhone, String code) {
            last.put(mobilePhone, code);
        }
    }

    @Autowired Captor captor;
    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;

    private record Clinic(SeededTenant t, String deskToken, String label) {
    }

    private record Chain(SeededBrand brand, Clinic a, Clinic b) {
    }

    private static String tag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String phone() {
        return "+9197" + String.format("%08d", 10_000_000 + N.getAndIncrement());
    }

    private Clinic clinic(SeededBrand brand) {
        SeededTenant t = seedClinicInBrand(brand);
        UUID deskRole = seedRole(t.id(), "Front Desk", false, fullGrant("patients"));
        SeededStaff desk = seedStaff(t, deskRole, "desk-" + tag() + "@idc054.test", "+9196" + N.incrementAndGet(), false);
        String label = "Branch " + tag();
        jdbc.update("UPDATE tenants SET branch_label = ? WHERE id = ?", label, t.id());
        return new Clinic(t, loginAndGetAccessToken(desk), label);
    }

    private Chain chain(String profile) {
        SeededOwner account = seedOwner("owner-" + tag() + "@idc054.test");
        SeededBrand brand = seedBrand(account, "Brand " + tag());
        Chain c = new Chain(brand, clinic(brand), clinic(brand));
        jdbc.update("UPDATE brands SET chain_sharing_profile = ? WHERE id = ?", profile, brand.id());
        return c;
    }

    private UUID patient(Clinic c, String name, String phone, String dob) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,?::date,'female') RETURNING id",
                UUID.class, c.t().id(), name, phone, dob));
    }

    private String mrn(Clinic c, UUID patient) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT mrn FROM patients WHERE id = ?", String.class, patient));
    }

    /** Links through the real OTP flow; joins an existing Person of the same account when it is offered. */
    private ResponseEntity<Map> link(Clinic c, UUID patient, String phone) {
        ResponseEntity<Map> o = exchange("/v1/identity/persons/link/otp", HttpMethod.POST, authedJsonBody(c.deskToken(), Map.of("patientId", patient)), Map.class);
        assertThat(o.getStatusCode()).as(String.valueOf(o.getBody())).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = new java.util.HashMap<>(Map.of("tenantId", c.t().id(), "patientId", patient, "otpChallengeId", o.getBody().get("otpChallengeId"),
                "otp", captor.last.get(phone), "consent", true));
        ResponseEntity<Map> r = exchange("/v1/identity/persons/link", HttpMethod.POST, authedJsonBody(c.deskToken(), body), Map.class);
        if (r.getStatusCode() == HttpStatus.CONFLICT) {
            body.put("confirmPersonId", ((List<Map>) r.getBody().get("candidates")).get(0).get("personId"));
            r = exchange("/v1/identity/persons/link", HttpMethod.POST, authedJsonBody(c.deskToken(), body), Map.class);
        }
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return r;
    }

    private ResponseEntity<Map> search(Clinic from, String query) {
        return exchange("/v1/exchange/chain-directory/persons?" + query, HttpMethod.GET, authed(from.deskToken()), Map.class);
    }

    private List<Map<String, Object>> items(ResponseEntity<Map> r) {
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private long count(String sql, Object... args) {
        return SU.queryForObject(sql, Long.class, args);
    }

    private long lookups(UUID tenant) {
        return count("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND purpose_code = 'brand_directory_lookup'", tenant);
    }

    private String edgeOptOut(Clinic c, UUID patient, boolean optOut) {
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", c.t().id());
        String ref = inTenantTx(c.t().id(), () -> refs.refFor(patient));
        return exchange("/internal/v1/tenants/" + c.t().id() + "/identity/me/hie-preferences?patientRef=" + ref, HttpMethod.PUT,
                authedJsonBody(edge, Map.of("chainDirectoryOptOut", optOut)), String.class).getStatusCode().toString();
    }

    // AC1: profile DEMOGRAPHICS, phone search at a sibling: masked phone and the sibling MRN, demographics only; also by name + dob; logged in both clinics
    @Test
    void ac1_phoneAndNameSearchReturnDemographicsOnly_andEveryLookupIsLogged() {
        Chain c = chain("DEMOGRAPHICS");
        String mobile = phone();
        UUID atA = patient(c.a(), "Geeta Menon", mobile, DOB);
        link(c.a(), atA, mobile);

        List<Map<String, Object>> byPhone = items(search(c.b(), "phone=" + mobile.substring(3)));
        assertThat(byPhone).singleElement().satisfies(m -> {
            assertThat(m.keySet()).containsExactlyInAnyOrder("personRef", "name", "dob", "sex", "phoneMasked", "siblingFacility", "siblingMrn");
            assertThat(m).containsEntry("name", "Geeta Menon").containsEntry("dob", DOB).containsEntry("sex", "female")
                    .containsEntry("siblingFacility", c.a().label()).containsEntry("siblingMrn", mrn(c.a(), atA));
            assertThat((String) m.get("personRef")).hasSize(43);
            String masked = (String) m.get("phoneMasked");
            assertThat(masked).endsWith(mobile.substring(mobile.length() - 4)).contains("*").isNotEqualTo(mobile);
        });
        assertThat(items(search(c.b(), "name=geeta  MENON&dob=" + DOB))).hasSize(1);
        assertThat(items(search(c.b(), "name=Geeta Menon&dob=1988-08-09"))).isEmpty();
        assertThat(items(search(c.b(), "name=Someone Else&dob=" + DOB))).isEmpty();

        // AC3: logged in both clinics, and the patient's own clinic can list it
        assertThat(lookups(c.a().t().id())).isEqualTo(2);
        assertThat(lookups(c.b().t().id())).isEqualTo(2);
        Map<String, Object> source = SU.queryForMap("SELECT patient_id, actor_type, resource_id FROM phi_read_log WHERE tenant_id = ? AND purpose_code = 'brand_directory_lookup' LIMIT 1", c.a().t().id());
        assertThat(source).containsEntry("patient_id", atA).containsEntry("actor_type", "system").containsEntry("resource_id", c.b().t().id());
        assertThat(count("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND patient_id = ?", c.b().t().id(), atA)).as("the searching clinic never stores the source patient id").isZero();
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'exchange.chain_directory.searched'", c.b().t().id())).isEqualTo(4); // matches or not
        assertThat(SU.queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'exchange.chain_directory.searched'", String.class, c.b().t().id()).toString())
                .doesNotContain("Geeta").doesNotContain(mobile).doesNotContain(DOB);
        assertThat(count("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'exchange.chain_directory.looked_up.v1'", c.b().t().id())).isEqualTo(2);
        UUID complianceRole = seedRole(c.a().t().id(), "Compliance " + tag(), false, fullGrant("compliance"));
        String compliance = loginAndGetAccessToken(seedStaff(c.a().t(), complianceRole, "cmp-" + tag() + "@idc054.test", "+9196" + N.incrementAndGet(), false));
        List<Map<String, Object>> history = (List<Map<String, Object>>) exchange("/v1/patients/brand-directory/lookups", HttpMethod.GET, authed(compliance), Map.class).getBody().get("items");
        assertThat(history).isNotEmpty().allSatisfy(i -> assertThat(i).containsEntry("direction", "incoming").containsEntry("kind", "lookup").containsEntry("branchLabel", c.b().label()));
        // the searching clinic's own records are never listed back to it
        assertThat(items(search(c.a(), "phone=" + mobile.substring(3)))).isEmpty();
    }

    // AC2: a Person who opted out (through the Edge) is not returned, and can opt back in; a patient-level PLT-024 opt-out also hides her
    @Test
    void ac2_optedOutPersonIsNeverReturned() {
        Chain c = chain("DEMOGRAPHICS");
        String mobile = phone();
        UUID atA = patient(c.a(), "Geeta Menon", mobile, DOB);
        link(c.a(), atA, mobile);
        assertThat(items(search(c.b(), "phone=" + mobile.substring(3)))).hasSize(1);
        long readsBefore = lookups(c.a().t().id());

        assertThat(edgeOptOut(c.a(), atA, true)).startsWith("200");
        assertThat(items(search(c.b(), "phone=" + mobile.substring(3)))).isEmpty();
        assertThat(items(search(c.b(), "name=Geeta Menon&dob=" + DOB))).isEmpty();
        assertThat(lookups(c.a().t().id())).as("an opted-out Person's record is not even read").isEqualTo(readsBefore);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'identity.chain_directory_opt_out_changed'", c.a().t().id())).isEqualTo(1);

        assertThat(edgeOptOut(c.a(), atA, false)).startsWith("200");
        assertThat(items(search(c.b(), "phone=" + mobile.substring(3)))).hasSize(1);
        inTenantTx(c.a().t().id(), () -> jdbc.update("UPDATE patients SET brand_directory_opt_out = true WHERE id = ?", atA));
        assertThat(items(search(c.b(), "phone=" + mobile.substring(3)))).isEmpty();
    }

    // the opt-out endpoint is the Edge's: bound to the clinic of the service token, 404 for a patient with no Person, 400 for a missing flag
    @Test
    void optOutEndpointIsBoundToTheClinicAndThePerson() {
        Chain c = chain("DEMOGRAPHICS");
        String mobile = phone();
        UUID unlinked = patient(c.a(), "Not Linked", mobile, DOB);
        assertThat(edgeOptOut(c.a(), unlinked, true)).startsWith("404");
        UUID linked = patient(c.a(), "Linked Person", phone(), DOB);
        String m2 = inTenantTx(c.a().t().id(), () -> jdbc.queryForObject("SELECT phone FROM patients WHERE id = ?", String.class, linked));
        link(c.a(), linked, m2);
        String edgeB = InternalTestTokens.mint(encoder, "patient-access-edge", c.b().t().id());
        String refA = inTenantTx(c.a().t().id(), () -> refs.refFor(linked));
        assertThat(exchange("/internal/v1/tenants/" + c.a().t().id() + "/identity/me/hie-preferences?patientRef=" + refA, HttpMethod.PUT,
                authedJsonBody(edgeB, Map.of("chainDirectoryOptOut", true)), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", c.a().t().id());
        assertThat(exchange("/internal/v1/tenants/" + c.a().t().id() + "/identity/me/hie-preferences?patientRef=" + refA, HttpMethod.PUT,
                authedJsonBody(edge, Map.of()), String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/internal/v1/tenants/" + c.a().t().id() + "/identity/me/hie-preferences?patientRef=" + refA, HttpMethod.PUT,
                authedJsonBody(c.a().deskToken(), Map.of("chainDirectoryOptOut", true)), String.class).getStatusCode().is2xxSuccessful()).as("a staff token is not the Edge").isFalse();
    }

    // AC4: profile NONE answers 403 chain-directory-off and reads nothing
    @Test
    void ac4_profileNoneIsForbidden() {
        Chain c = chain("NONE");
        String mobile = phone();
        UUID atA = patient(c.a(), "Geeta Menon", mobile, DOB);
        link(c.a(), atA, mobile);
        ResponseEntity<Map> r = search(c.b(), "phone=" + mobile.substring(3));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(r.getBody()).containsEntry("code", "chain-directory-off");
        assertThat(lookups(c.a().t().id())).isZero();
        // the database function refuses too, whatever the API does
        assertThat(inTenantTx(c.b().t().id(), () -> jdbc.queryForList("SELECT * FROM exchange_chain_directory_read(?::jsonb, ?, NULL, NULL)", "[{\"tenantId\":\"" + c.a().t().id() + "\",\"patientId\":\"" + atA + "\"}]", UUID.randomUUID()))).isEmpty();
        // no permission, no directory
        UUID noPatients = seedRole(c.b().t().id(), "Billing " + tag(), false, fullGrant("billing"));
        String billing = loginAndGetAccessToken(seedStaff(c.b().t(), noPatients, "bill-" + tag() + "@idc054.test", "+9196" + N.incrementAndGet(), false));
        assertThat(exchange("/v1/exchange/chain-directory/persons?phone=1", HttpMethod.GET, authed(billing), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // the boundary: another brand's clinic, a forged pair and a minor are never returned; bad parameters are 400; 30 a minute
    @Test
    void boundariesLimitsAndValidation() {
        Chain mine = chain("DEMOGRAPHICS");
        Chain other = chain("DEMOGRAPHICS");
        String mobile = phone();
        UUID atOther = patient(other.a(), "Geeta Menon", mobile, DOB);
        link(other.a(), atOther, mobile);
        assertThat(items(search(mine.b(), "phone=" + mobile.substring(3)))).isEmpty();
        assertThat(lookups(other.a().t().id())).as("another brand's patient is not read").isZero();
        // a forged pair for another brand's patient reveals nothing even to the function
        assertThat(inTenantTx(mine.b().t().id(), () -> jdbc.queryForList("SELECT * FROM exchange_chain_directory_read(?::jsonb, ?, NULL, NULL)",
                "[{\"tenantId\":\"" + other.a().t().id() + "\",\"patientId\":\"" + atOther + "\"}]", UUID.randomUUID()))).isEmpty();

        String minorPhone = phone();
        UUID minor = patient(mine.a(), "Young Person", minorPhone, java.time.LocalDate.now().minusYears(10).toString());
        link(mine.a(), minor, minorPhone);
        assertThat(items(search(mine.b(), "phone=" + minorPhone.substring(3)))).as("a minor is registered in person").isEmpty();

        assertThat(search(mine.b(), "").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(search(mine.b(), "name=Geeta").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(search(mine.b(), "dob=" + DOB).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(search(mine.b(), "phone=" + mobile.substring(3) + "&name=Geeta&dob=" + DOB).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(search(mine.b(), "phone=abc").getStatusCode().is4xxClientError()).isTrue();

        for (int i = 0; i < 30; i++) {
            ResponseEntity<Map> r = search(mine.a(), "phone=" + phone().substring(3));
            if (r.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) {
                break;
            }
        }
        assertThat(search(mine.a(), "phone=" + phone().substring(3)).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    // AC5: the desk registers the found patient; linking the new record to the Person offers the same Person and joins it on confirmation
    @Test
    void ac5_registeringAtTheSiblingJoinsTheSamePerson() {
        Chain c = chain("DEMOGRAPHICS");
        String mobile = phone();
        UUID atA = patient(c.a(), "Geeta Menon", mobile, DOB);
        link(c.a(), atA, mobile);
        Map<String, Object> found = items(search(c.b(), "phone=" + mobile.substring(3))).get(0);
        UUID atB = patient(c.b(), (String) found.get("name"), mobile, (String) found.get("dob")); // the copied demographics
        link(c.b(), atB, mobile);
        assertThat(count("SELECT count(DISTINCT person_id) FROM identity.person_links WHERE tenant_id IN (?, ?)", c.a().t().id(), c.b().t().id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM identity.person_links WHERE tenant_id IN (?, ?)", c.a().t().id(), c.b().t().id())).isEqualTo(2);
    }
}
