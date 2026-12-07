package com.nabd.hms.identity.link;

import com.nabd.hms.common.FieldCipher;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IDC-033: link a clinic patient to one Nabd Person by WhatsApp OTP (L1) or a verified ABHA (L2), against a real Postgres with the identity
 * plane's own roles and Flyway (as in IDC-032). The Person graph is read with the superuser to prove what was stored; every request goes
 * through the HTTP API with real staff or Edge tokens. Passwords are throwaway test values.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Idc033PersonLinkApiTest extends ApiTestBase {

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
        // Idc017AbhaApiTest counts every blind index in the shared table: take the rows this class added back out
        ABHA_ROWS.forEach(id -> SU.update("DELETE FROM patient_identifiers WHERE id = ?", id));
        // leave the shared container as other suites expect it: no identity schema and no identity roles (as Idc032IdentityRolesTest does)
        SU.execute("DROP OWNED BY nabd_identity CASCADE");
        SU.execute("DROP OWNED BY nabd_identity_owner CASCADE");
        SU.execute("DROP ROLE nabd_identity_owner");
        SU.execute("DROP ROLE nabd_identity");
    }

    @TestConfiguration
    static class OtpCaptor {
        @Bean
        @Primary
        Captor idc033Captor() {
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
    @Autowired FieldCipher fieldCipher;

    private record Clinic(SeededTenant t, String token, String name) {
    }

    private Clinic clinic() {
        return clinic("IN");
    }

    private Clinic clinic(String region) {
        SeededTenant t = "IN".equals(region) ? seedTenant() : tenantIn(region);
        SeededStaff st = seedStaff(t, seedFullAccessRole(t.id()), "i33-" + UUID.randomUUID() + "@a.com", phone(), false);
        return new Clinic(t, loginAndGetAccessToken(st), "Test Clinic " + t.slug());
    }

    /** region_code is immutable once a tenant exists, so another region is inserted as such (same shape as seedTenant). */
    private SeededTenant tenantIn(String region) {
        UUID id = UUID.randomUUID();
        String slug = "t" + id.toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,'active','UTC','live',false,0)",
                id, slug, "Test Clinic " + slug, region);
        inTenantTx(id, () -> jdbc.update("INSERT INTO departments (tenant_id, name, is_default) VALUES (?,'General',true)", id));
        return tenantHandle(id, slug);
    }

    private static String phone() {
        return "+9197" + String.format("%08d", 10_000_000 + N.getAndIncrement());
    }

    private UUID patient(Clinic c, String name, String phone, String dob) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,?::date,'female') RETURNING id",
                UUID.class, c.t().id(), name, phone, dob));
    }

    private static final List<UUID> ABHA_ROWS = new java.util.concurrent.CopyOnWriteArrayList<>();

    private void abha(Clinic c, UUID patient, String number) {
        UUID id = UUID.randomUUID();
        ABHA_ROWS.add(id);
        byte[] sealed = fieldCipher.encrypt(number.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of(c.t().id(), "patient_identifiers", "value_enc", id));
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO patient_identifiers (id, tenant_id, patient_id, id_type, blind_index, value_enc, last4, verified_via) VALUES (?,?,?,'ABHA_NUMBER',?,?,?,'abdm_mobile_otp')",
                id, c.t().id(), patient, com.nabd.hms.common.OpaqueTokens.sha256Hex(c.t().id() + number), sealed, number.substring(number.length() - 4)));
    }

    private String phoneOf(Clinic c, UUID patient) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT phone FROM patients WHERE id = ?", String.class, patient));
    }

    /** POST /link/otp and read the code the sender received. */
    private String[] otp(Clinic c, UUID patient) {
        ResponseEntity<Map> r = exchange("/v1/identity/persons/link/otp", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient)), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return new String[]{(String) r.getBody().get("otpChallengeId"), captor.last.get(phoneOf(c, patient))};
    }

    private ResponseEntity<Map> link(Clinic c, UUID patient, String challenge, String code, UUID confirm) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("tenantId", c.t().id(), "patientId", patient, "otpChallengeId", challenge, "otp", code, "consent", true));
        if (confirm != null) {
            body.put("confirmPersonId", confirm);
        }
        return exchange("/v1/identity/persons/link", HttpMethod.POST, authedJsonBody(c.token(), body), Map.class);
    }

    private ResponseEntity<Map> linkNow(Clinic c, UUID patient) {
        String[] o = otp(c, patient);
        return link(c, patient, o[0], o[1], null);
    }

    private long events(Clinic c) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'identity.person.linked.v1'", Long.class, c.t().id()));
    }

    private String personRefColumn(Clinic c, UUID patient) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT person_ref FROM patients WHERE id = ?", String.class, patient));
    }

    private UUID personOf(Clinic c, UUID patient) {
        return SU.queryForObject("SELECT person_id FROM identity.person_links WHERE tenant_id = ? AND patient_id = ?", UUID.class, c.t().id(), patient);
    }

    // AC1: OTP on the registered mobile creates a Person (L1); person_links holds (tenant, patient) and patients.person_ref the pairwise ref
    @Test
    void ac1_otpCreatesAPersonAtL1_andWritesThePairwiseRef() {
        Clinic a = clinic();
        UUID p = patient(a, "Asha Rao", phone(), "1990-04-02");
        ResponseEntity<Map> r = linkNow(a, p);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("assurance", "L1");
        String ref = (String) r.getBody().get("personRef");
        assertThat(ref).hasSize(43).matches("^[A-Za-z0-9_-]+$");
        assertThat(personRefColumn(a, p)).isEqualTo(ref);
        Map<String, Object> row = SU.queryForMap("SELECT person_ref, assurance, region, facility_name FROM identity.person_links WHERE tenant_id = ? AND patient_id = ?", a.t().id(), p);
        assertThat(row).containsEntry("person_ref", ref).containsEntry("assurance", "L1").containsEntry("region", "IN").containsEntry("facility_name", a.name());
        assertThat(SU.queryForObject("SELECT assurance FROM identity.persons WHERE id = ?", String.class, personOf(a, p))).isEqualTo("L1");
        assertThat(events(a)).isEqualTo(1);
        assertThat(inTenantTx(a.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'identity.person_linked'", Long.class, a.t().id()))).isEqualTo(1L);
        assertThat(inTenantTx(a.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'identity.person_linked' AND after @> '{\"consent\": true}'::jsonb", Long.class, a.t().id())))
                .as("the audit row carries the patient's consent").isEqualTo(1L);
        // stored sealed or hashed: the mobile, the name and the date of birth are nowhere in the identity schema in clear
        String dump = SU.queryForList("SELECT row_to_json(x)::text FROM identity.login_accounts x", String.class).toString()
                + SU.queryForList("SELECT row_to_json(x)::text FROM identity.persons x", String.class)
                + SU.queryForList("SELECT row_to_json(x)::text FROM identity.person_links x", String.class);
        assertThat(dump).doesNotContain("Asha").doesNotContain("1990-04-02").doesNotContain(phoneOf(a, p)).doesNotContain(phoneOf(a, p).replaceAll("\\D", ""));
        // status and idempotency
        ResponseEntity<Map> st = exchange("/v1/identity/persons/" + ref + "/link-status", HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(st.getBody()).containsEntry("linked", true).containsEntry("assurance", "L1");
        SU.update("UPDATE person_link_challenges SET created_at = created_at - interval '1 minute' WHERE patient_id = ?", p); // past the 30 s gap
        ResponseEntity<Map> again = linkNow(a, p);
        assertThat(again.getBody()).containsEntry("personRef", ref);
        assertThat(events(a)).as("a repeat link publishes nothing").isEqualTo(1);
        assertThat(SU.queryForObject("SELECT count(*) FROM identity.persons", Long.class)).isGreaterThanOrEqualTo(1L);
    }

    // the code is single use, bound to the patient and the number, attempt-limited and generic on every failure
    @Test
    void otpIsSingleUseBoundAndLimited() {
        Clinic a = clinic();
        UUID p = patient(a, "Bina Shah", phone(), "1985-01-09");
        UUID other = patient(a, "Chitra Nair", phone(), "1985-01-09");
        String[] o = otp(a, p);
        ResponseEntity<Map> wrong = link(a, p, o[0], o[1].equals("000000") ? "000001" : "000000", null);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // bound to the object: the right code on another patient is refused with the same 401
        assertThat(link(a, other, o[0], o[1], null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(link(a, p, o[0], o[1], null).getStatusCode()).isEqualTo(HttpStatus.OK);
        // single use: replay of the consumed challenge
        assertThat(link(a, p, o[0], o[1], null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // five wrong tries lock a challenge, even for the right code
        String[] o2 = otp(a, other);
        for (int i = 0; i < 5; i++) {
            assertThat(link(a, other, o2[0], o2[1].equals("123456") ? "654321" : "123456", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(link(a, other, o2[0], o2[1], null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(SU.queryForObject("SELECT count(*) FROM identity.person_links WHERE tenant_id = ? AND patient_id = ?", Long.class, a.t().id(), other)).isZero();
        // an unknown challenge id answers like a wrong code
        ResponseEntity<Map> unknown = link(a, other, "A".repeat(24), "123456", null);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unknown.getBody().get("type")).isEqualTo(wrong.getBody().get("type"));
        assertThat(unknown.getBody().get("detail")).isEqualTo(wrong.getBody().get("detail"));
        // the code hash is stored, never the code
        assertThat(SU.queryForList("SELECT otp_hash FROM person_link_challenges WHERE id = ?", String.class, o[0])).singleElement().isNotEqualTo(o[1]);
    }

    @Test
    void otpRateLimitsAndConsent() {
        Clinic a = clinic();
        String shared = phone();
        UUID p = patient(a, "Devi Iyer", shared, "1992-02-02");
        otp(a, p);
        ResponseEntity<Map> tooSoon = exchange("/v1/identity/persons/link/otp", HttpMethod.POST, authedJsonBody(a.token(), Map.of("patientId", p)), Map.class);
        assertThat(tooSoon.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        // five codes an hour per number, however many patients share it
        String hash = SU.queryForObject("SELECT phone_hash FROM person_link_challenges WHERE patient_id = ?", String.class, p);
        for (int i = 0; i < 4; i++) {
            SU.update("INSERT INTO person_link_challenges (id, tenant_id, patient_id, phone_hash, otp_hash, expires_at, created_at) VALUES (?,?,?,?,'x',?,?)",
                    "seed" + UUID.randomUUID().toString().replace("-", ""), a.t().id(), p, hash, Timestamp.from(Instant.now().plus(5, ChronoUnit.MINUTES)), Timestamp.from(Instant.now().minus(10 + i, ChronoUnit.MINUTES)));
        }
        UUID sibling = patient(a, "Esha Iyer", shared, "1995-05-05");
        ResponseEntity<Map> limited = exchange("/v1/identity/persons/link/otp", HttpMethod.POST, authedJsonBody(a.token(), Map.of("patientId", sibling)), Map.class);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        // consent must be given
        UUID q = patient(a, "Farah Khan", phone(), "1991-03-03");
        String[] o = otp(a, q);
        ResponseEntity<Map> noConsent = exchange("/v1/identity/persons/link", HttpMethod.POST, authedJsonBody(a.token(),
                Map.of("tenantId", a.t().id(), "patientId", q, "otpChallengeId", o[0], "otp", o[1], "consent", false)), Map.class);
        assertThat(noConsent.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(link(a, q, o[0], o[1], null).getStatusCode()).as("the code was not spent by the refusal").isEqualTo(HttpStatus.OK);
    }

    // AC2: the same login account at clinic B is offered "is this you?" only on account + exact DOB, and joins only on her confirmation
    @Test
    void ac2_secondClinicIsOfferedTheIdentityAndJoinsOnlyOnConfirmation() {
        Clinic a = clinic();
        Clinic b = clinic();
        String mobile = phone();
        UUID atA = patient(a, "Geeta Menon", mobile, "1988-08-08");
        String refA = (String) linkNow(a, atA).getBody().get("personRef");
        UUID person = personOf(a, atA);

        UUID atB = patient(b, "Geeta Menon", mobile, "1988-08-08");
        String[] o = otp(b, atB);
        ResponseEntity<Map> offer = link(b, atB, o[0], o[1], null);
        assertThat(offer.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        List<Map> candidates = (List<Map>) offer.getBody().get("candidates");
        assertThat(candidates).singleElement().satisfies(c -> {
            assertThat(c).containsEntry("personId", person.toString()).containsEntry("firstName", "Geeta");
            assertThat((List<String>) c.get("facilities")).containsExactly(a.name()); // facility names only
            assertThat(c.keySet()).containsExactlyInAnyOrder("personId", "firstName", "facilities");
        });
        assertThat(SU.queryForObject("SELECT count(*) FROM identity.person_links WHERE tenant_id = ?", Long.class, b.t().id())).as("nothing is linked by the offer").isZero();
        assertThat(personRefColumn(b, atB)).isNull();

        // a made-up Person id is not a candidate; the same code still works afterwards (the offer did not spend it)
        assertThat(link(b, atB, o[0], o[1], UUID.randomUUID()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> joined = link(b, atB, o[0], o[1], person);
        assertThat(joined.getStatusCode()).as(String.valueOf(joined.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(personOf(b, atB)).isEqualTo(person);
        // AC4: the two facilities' refs for one Person differ
        String refB = (String) joined.getBody().get("personRef");
        assertThat(refB).isNotEqualTo(refA).isEqualTo(personRefColumn(b, atB));
        assertThat(personRefColumn(a, atA)).isEqualTo(refA);
        assertThat(SU.queryForObject("SELECT count(DISTINCT person_ref) FROM identity.person_links WHERE person_id = ?", Long.class, person)).isEqualTo(2L);
        assertThat(SU.queryForObject("SELECT count(*) FROM identity.persons", Long.class)).isGreaterThanOrEqualTo(1L);
    }

    // a different date of birth on the same number is a different person: no offer, no merge; another number never matches
    @Test
    void sameNumberDifferentDobOrDifferentNumberNeverMatches() {
        Clinic a = clinic();
        Clinic b = clinic();
        String mobile = phone();
        UUID atA = patient(a, "Hema Das", mobile, "1980-01-01");
        linkNow(a, atA);
        UUID otherDob = patient(b, "Hema Das", mobile, "1980-01-02");
        assertThat(linkNow(b, otherDob).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID otherNumber = patient(b, "Hema Das", phone(), "1980-01-01");
        assertThat(linkNow(b, otherNumber).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(personOf(b, otherDob)).isNotEqualTo(personOf(a, atA));
        assertThat(personOf(b, otherNumber)).isNotEqualTo(personOf(a, atA));
    }

    // AC3 + AC4: a verified ABHA at both clinics resolves to one Person at L2 with no prompt, even on different numbers
    @Test
    void ac3_sameAbhaAtTwoClinicsIsOnePersonAtL2() {
        Clinic a = clinic();
        Clinic b = clinic();
        String number = "91234567890123";
        UUID atA = patient(a, "Indu Pillai", phone(), "1975-07-07");
        UUID atB = patient(b, "Indu Pillai", phone(), "1975-07-07");
        abha(a, atA, number);
        abha(b, atB, number);
        ResponseEntity<Map> ra = linkNow(a, atA);
        ResponseEntity<Map> rb = linkNow(b, atB);
        assertThat(ra.getBody()).containsEntry("assurance", "L2");
        assertThat(rb.getStatusCode()).as(String.valueOf(rb.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(rb.getBody()).containsEntry("assurance", "L2");
        assertThat(personOf(b, atB)).isEqualTo(personOf(a, atA));
        assertThat(rb.getBody().get("personRef")).isNotEqualTo(ra.getBody().get("personRef"));
        Map<String, Object> ident = SU.queryForMap("SELECT last4, verified_via, blind_index, value_enc FROM identity.person_identifiers WHERE person_id = ?", personOf(a, atA));
        assertThat(ident).containsEntry("last4", "0123").containsEntry("verified_via", "ABDM_OTP");
        assertThat(new String((byte[]) ident.get("value_enc"), StandardCharsets.ISO_8859_1)).doesNotContain(number);
        // identifiers are never returned raw
        ResponseEntity<Map> st = exchange("/v1/identity/persons/" + ra.getBody().get("personRef") + "/link-status", HttpMethod.GET, authed(a.token()), Map.class);
        assertThat(st.getBody()).containsEntry("linked", true).containsEntry("assurance", "L2");
        assertThat((List<String>) st.getBody().get("verifiedIds")).containsExactly("ABHA ••••0123");
        assertThat(String.valueOf(st.getBody())).doesNotContain(number);
    }

    // L1 first, ABHA added later: verify raises to L2 once, and an ABHA held by another Person is a 409
    @Test
    void verifyRaisesToL2_andAnotherPersonsAbhaIsRefused() {
        Clinic a = clinic();
        UUID p = patient(a, "Jaya Rao", phone(), "1970-06-06");
        ResponseEntity<Map> l1 = linkNow(a, p);
        assertThat(l1.getBody()).containsEntry("assurance", "L1");
        String ref = (String) l1.getBody().get("personRef");
        ResponseEntity<Map> notYet = exchange("/v1/identity/persons/" + ref + "/verify", HttpMethod.POST, authedJsonBody(a.token(), Map.of("method", "abha", "abhaTxnRef", "txn-0001")), Map.class);
        assertThat(notYet.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        abha(a, p, "98765432109876");
        ResponseEntity<Map> v = exchange("/v1/identity/persons/" + ref + "/verify", HttpMethod.POST, authedJsonBody(a.token(), Map.of("method", "abha", "abhaTxnRef", "txn-0001")), Map.class);
        assertThat(v.getBody()).containsEntry("assurance", "L2");
        assertThat(exchange("/v1/identity/persons/" + ref + "/verify", HttpMethod.POST, authedJsonBody(a.token(), Map.of("method", "abha", "abhaTxnRef", "txn-0001")), Map.class).getBody())
                .containsEntry("assurance", "L2");
        assertThat(events(a)).as("L1 link + the raise to L2, not the repeat").isEqualTo(2L);
        // another Person already holds this ABHA
        Clinic b = clinic();
        UUID q = patient(b, "Kiran Joshi", phone(), "1969-09-09");
        String refB = (String) linkNow(b, q).getBody().get("personRef");
        abha(b, q, "98765432109876");
        ResponseEntity<Map> clash = exchange("/v1/identity/persons/" + refB + "/verify", HttpMethod.POST, authedJsonBody(b.token(), Map.of("method", "abha", "abhaTxnRef", "txn-0002")), Map.class);
        assertThat(clash.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(SU.queryForObject("SELECT assurance FROM identity.persons WHERE id = ?", String.class, personOf(b, q))).isEqualTo("L1");
    }

    // AC5: a family on one number: three Persons on one login account, never merged
    @Test
    void ac5_familyOnOneMobileIsThreePersonsOnOneAccount() {
        Clinic a = clinic();
        String mobile = phone();
        UUID mother = patient(a, "Lata Verma", mobile, "1982-02-02");
        UUID father = patient(a, "Mohan Verma", mobile, "1980-03-03");
        UUID child = patient(a, "Nisha Verma", mobile, "2014-04-04");
        for (UUID p : List.of(mother, father, child)) {
            assertThat(linkNow(a, p).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(Stream.of(mother, father, child).map(p -> personOf(a, p)).distinct()).hasSize(3);
        assertThat(SU.queryForObject("SELECT count(DISTINCT login_account_id) FROM identity.login_account_persons WHERE person_id IN (SELECT person_id FROM identity.person_links WHERE tenant_id = ?)", Long.class, a.t().id())).isEqualTo(1L);
        assertThat(SU.queryForList("SELECT relation FROM identity.login_account_persons WHERE person_id = ?", String.class, personOf(a, mother))).containsExactly("self");
        assertThat(SU.queryForList("SELECT relation FROM identity.login_account_persons WHERE person_id = ?", String.class, personOf(a, child))).containsExactly("dependant");

        // AC6: the Edge's list for any of them is self + dependants with facility names only
        String edge = InternalTestTokens.mint(encoder, "patient-access-edge", a.t().id());
        String ref = inTenantTx(a.t().id(), () -> refs.refFor(child));
        ResponseEntity<List> me = exchange("/internal/v1/tenants/" + a.t().id() + "/identity/me/persons?patientRef=" + ref, HttpMethod.GET, authed(edge), List.class);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> persons = me.getBody();
        assertThat(persons).hasSize(3);
        assertThat(persons).extracting(m -> m.get("name")).containsExactly("Lata", "Mohan", "Nisha");
        assertThat(persons).allSatisfy(m -> {
            assertThat(m.keySet()).containsExactlyInAnyOrder("personRef", "name", "relation", "facilities");
            assertThat((List<Map>) m.get("facilities")).containsExactly(Map.of("name", a.name()));
        });
        assertThat(persons).extracting(m -> m.get("relation")).containsExactly("self", "dependant", "dependant");
        // one of them is also a patient at clinic B: only her own Person (same account, same date of birth) is offered, and the list then shows both clinics
        Clinic b = clinic();
        UUID motherAtB = patient(b, "Lata Verma", mobile, "1982-02-02");
        String[] o = otp(b, motherAtB);
        ResponseEntity<Map> offer = link(b, motherAtB, o[0], o[1], null);
        assertThat(offer.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((List<Map>) offer.getBody().get("candidates")).singleElement().satisfies(c -> assertThat(c).containsEntry("personId", personOf(a, mother).toString()));
        assertThat(link(b, motherAtB, o[0], o[1], personOf(a, mother)).getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map> after = exchange("/internal/v1/tenants/" + a.t().id() + "/identity/me/persons?patientRef=" + ref, HttpMethod.GET, authed(edge), List.class).getBody();
        assertThat(after).hasSize(3);
        assertThat((List<Map>) after.get(0).get("facilities")).extracting(f -> f.get("name")).containsExactly(a.name(), b.name());
        assertThat(String.valueOf(after)).doesNotContain("1982").doesNotContain(mobile);
    }

    // cross-clinic and cross-region boundaries
    @Test
    void tenantsAreIsolated() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID atA = patient(a, "Om Prakash", phone(), "1960-01-01");
        UUID atB = patient(b, "Om Prakash", phone(), "1960-01-01");
        String refA = (String) linkNow(a, atA).getBody().get("personRef");
        // clinic B's staff cannot send a code for, or link, clinic A's patient
        assertThat(exchange("/v1/identity/persons/link/otp", HttpMethod.POST, authedJsonBody(b.token(), Map.of("patientId", atA)), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        String[] o = otp(b, atB);
        ResponseEntity<Map> wrongTenant = exchange("/v1/identity/persons/link", HttpMethod.POST, authedJsonBody(b.token(),
                Map.of("tenantId", a.t().id(), "patientId", atB, "otpChallengeId", o[0], "otp", o[1], "consent", true)), Map.class);
        assertThat(wrongTenant.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(link(b, atA, o[0], o[1], null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // clinic A's reference means nothing at clinic B
        assertThat(exchange("/v1/identity/persons/" + refA + "/link-status", HttpMethod.GET, authed(b.token()), Map.class).getBody()).containsEntry("linked", false);
        assertThat(exchange("/v1/identity/persons/" + refA + "/verify", HttpMethod.POST, authedJsonBody(b.token(), Map.of("method", "abha", "abhaTxnRef", "txn-0003")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a service token for clinic B cannot list clinic A's identities
        String edgeB = InternalTestTokens.mint(encoder, "patient-access-edge", b.t().id());
        String refPatA = inTenantTx(a.t().id(), () -> refs.refFor(atA));
        assertThat(exchange("/internal/v1/tenants/" + a.t().id() + "/identity/me/persons?patientRef=" + refPatA, HttpMethod.GET, authed(edgeB), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/internal/v1/tenants/" + b.t().id() + "/identity/me/persons?patientRef=" + refPatA, HttpMethod.GET, authed(edgeB), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // a staff member without patient edit cannot link
        UUID viewer = seedRole(a.t().id(), "Viewer", false, new com.nabd.hms.common.ModuleGrant("patients", true, false, false, false, false, false, false));
        String viewerToken = loginAndGetAccessToken(seedStaff(a.t(), viewer, "v" + UUID.randomUUID() + "@a.com", phone(), false));
        assertThat(exchange("/v1/identity/persons/link/otp", HttpMethod.POST, authedJsonBody(viewerToken, Map.of("patientId", atA)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // the same mobile and date of birth in another REGION is another login account and another Person: nothing crosses regions
    @Test
    void sameMobileInAnotherRegionNeverMatches() {
        Clinic in = clinic();
        Clinic sa = clinic("SA");
        String mobile = phone();
        UUID atIn = patient(in, "Pari Gupta", mobile, "1993-03-03");
        UUID atSa = patient(sa, "Pari Gupta", mobile, "1993-03-03");
        assertThat(linkNow(in, atIn).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> r = linkNow(sa, atSa);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(personOf(sa, atSa)).isNotEqualTo(personOf(in, atIn));
        assertThat(SU.queryForObject("SELECT count(DISTINCT region) FROM identity.login_accounts WHERE id IN (SELECT login_account_id FROM identity.login_account_persons WHERE person_id IN (?, ?))",
                Long.class, personOf(in, atIn), personOf(sa, atSa))).isEqualTo(2L);
    }

    // no fuzzy cross-tenant matching exists in the code (the spec's security test): matching is equality on keyed hashes only
    @Test
    void noFuzzyMatchingInTheIdentityCode() throws Exception {
        for (String dir : new String[]{"src/main/java/com/nabd/hms/identity/link", "src/main/java/com/nabd/hms/identity/internal"}) {
            try (Stream<Path> files = Files.list(Path.of(dir))) {
                for (Path f : files.toList()) {
                    assertThat(Files.readString(f).toLowerCase()).as(f.toString()).doesNotContain("similarity(").doesNotContain("ilike").doesNotContain("levenshtein")
                            .doesNotContain("soundex").doesNotContain("metaphone").doesNotContain("% ?").doesNotContain("trigram");
                }
            }
        }
    }

    // the chain of custody in logs: no number, name or code in the application log lines this flow wrote is covered by LogPhiCaptureExtension (OPS-028)
}
