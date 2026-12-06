package com.nabd.hms.identity.link;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.identity.api.HealthIds;
import com.nabd.hms.identity.internal.IdentityPersons;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.patient.api.PersonLinkSubjects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * IDC-033: links a clinic patient to one Nabd Person. L1 = the patient answered a WhatsApp OTP sent to their registered number (the
 * challenge is bound to that patient and number, stored only as a keyed hash, single use and attempt-limited). L2 = a verified ABHA
 * is attached (IDC-017), after which the same ABHA at another clinic resolves to the same Person with no prompt. A mobile number
 * identifies a login account only: a second record on the same account is offered as "is this you?" and joined only when the
 * patient confirms it and the date of birth matches exactly; a shared number never merges two Persons. No cross-tenant fuzzy
 * matching exists: matching is equality on keyed hashes inside one region. No name, number or code is logged; audit rows hold ids,
 * the assurance level and the last four ABHA digits.
 */
@Service
@Transactional
public class PersonLinkService {

    static final Duration OTP_TTL = Duration.ofMinutes(10);
    static final Duration OTP_GAP = Duration.ofSeconds(30);
    static final int OTP_MAX_ATTEMPTS = 5;
    static final int OTP_PER_NUMBER_PER_HOUR = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Otp(String challengeId, String phone, String code, Instant expiresAt) {
    }

    public record Candidate(UUID personId, String firstName, List<String> facilities) {
    }

    public enum Kind { LINKED, CONFIRM_PERSON, OTP_INVALID }

    public record Result(Kind kind, String personRef, String assurance, List<Candidate> candidates) {
    }

    public record Status(boolean linked, String assurance, List<String> verifiedIds) {
    }

    public record Member(String personRef, String name, String relation, List<String> facilities) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final PersonLinkSubjects subjects;
    private final PatientRefs patientRefs;
    private final HealthIds healthIds;
    private final IdentityPersons persons;
    private final LinkKeys keys;
    private final FieldCipher cipher;
    private final AuditService audit;
    private final EventPublisher events;
    private final ActorDirectory actors;

    PersonLinkService(JdbcTemplate jdbc, TenantContext tenantContext, ClinicClock clock, PersonLinkSubjects subjects, PatientRefs patientRefs, HealthIds healthIds,
                      IdentityPersons persons, LinkKeys keys, FieldCipher cipher, AuditService audit, EventPublisher events, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.subjects = subjects;
        this.patientRefs = patientRefs;
        this.healthIds = healthIds;
        this.persons = persons;
        this.keys = keys;
        this.cipher = cipher;
        this.audit = audit;
        this.events = events;
        this.actors = actors;
    }

    // ---- step 1: the challenge ----

    /** Stores a keyed hash of a fresh code and returns the code with the patient's registered number; the caller sends it after the commit. */
    public Otp requestOtp(UUID patientId) {
        UUID tenant = tenantContext.current();
        PersonLinkSubjects.Subject s = subject(patientId);
        String digits = digits(s.phone());
        if (digits.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "no-phone", "No mobile number", "This patient has no registered mobile number to send a code to.");
        }
        Instant now = clock.now();
        String phoneHash = keys.blind("LINK_PHONE", region(tenant), digits);
        Timestamp recent = jdbc.queryForObject("SELECT max(created_at) FROM person_link_challenges WHERE tenant_id = ? AND patient_id = ?", Timestamp.class, tenant, patientId); // gap per patient: a family on one number is served in turn
        if (recent != null && recent.toInstant().plus(OTP_GAP).isAfter(now)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "otp-too-soon", "Please wait", "A code was sent a moment ago.");
        }
        Integer lastHour = jdbc.queryForObject("SELECT count(*) FROM person_link_challenges WHERE tenant_id = ? AND phone_hash = ? AND created_at > ?", Integer.class,
                tenant, phoneHash, Timestamp.from(now.minus(Duration.ofHours(1))));
        if (lastHour != null && lastHour >= OTP_PER_NUMBER_PER_HOUR) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "otp-rate-limited", "Too many codes", "Too many codes were requested for this number. Try again later.");
        }
        String id = OpaqueTokens.generate();
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        Instant expires = now.plus(OTP_TTL);
        jdbc.update("INSERT INTO person_link_challenges (id, tenant_id, patient_id, phone_hash, otp_hash, expires_at, created_at) VALUES (?,?,?,?,?,?,?)",
                id, tenant, patientId, phoneHash, keys.otpHash(id, code), Timestamp.from(expires), Timestamp.from(now));
        return new Otp(id, s.phone(), code, expires);
    }

    // ---- step 2: the link ----

    /**
     * Never throws for a wrong code (the attempt count must commit): the caller maps OTP_INVALID to the generic 401. The challenge is
     * consumed only when a link is made; a CONFIRM_PERSON answer leaves it live so the patient can confirm with the same code.
     */
    public Result link(UUID bodyTenantId, UUID patientId, String challengeId, String code, UUID confirmPersonId, UUID staffId, String ip) {
        UUID tenant = tenantContext.current();
        if (!tenant.equals(bodyTenantId)) { // never act for a clinic other than the token's
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "You may only link patients of your own clinic.");
        }
        PersonLinkSubjects.Subject s = subject(patientId);
        String digits = digits(s.phone());
        String region = region(tenant);
        if (!codeAccepted(tenant, patientId, challengeId, code, digits.isEmpty() ? null : keys.blind("LINK_PHONE", region, digits))) {
            return new Result(Kind.OTP_INVALID, null, null, List.of());
        }
        String mobileBi = keys.blind("MOBILE", region, digits);
        String dobBi = keys.blind("DOB", region, s.dob().toString());
        IdentityPersons.Abha abha = abhaOf(region, patientId);
        if (abha == null && confirmPersonId == null && s.personRef() == null) {
            List<IdentityPersons.Candidate> found = persons.candidates(region, tenant, mobileBi, dobBi);
            if (!found.isEmpty()) {
                return new Result(Kind.CONFIRM_PERSON, null, null, found.stream().map(c -> new Candidate(c.personId(), firstName(c.personId(), c.nameEnc()), c.facilities())).toList());
            }
        }
        UUID newPerson = UUID.randomUUID();
        UUID newAccount = UUID.randomUUID();
        IdentityPersons.Linked linked = persons.link(new IdentityPersons.Link(region, tenant, patientId, subjects.facilityName(), mobileBi, newAccount,
                seal("login_accounts", "mobile_enc", newAccount, digits), newPerson, seal("persons", "name_enc", newPerson, s.name()), dobBi, confirmPersonId, abha),
                p -> keys.personRef(p, tenant));
        boolean fresh = s.personRef() == null;
        if (!linked.personRef().equals(s.personRef())) {
            subjects.setPersonRef(patientId, linked.personRef());
        }
        jdbc.update("UPDATE person_link_challenges SET consumed_at = ? WHERE tenant_id = ? AND id = ?", Timestamp.from(clock.now()), tenant, challengeId);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("assurance", linked.assurance());
        after.put("personRef", linked.personRef());
        after.put("consent", true); // the controller refuses without it; the audit row is the evidence (DPDP/PDPL)
        after.put("consentPurpose", "identity_link");
        if (abha != null) {
            after.put("abhaLast4", abha.last4());
        }
        audit(tenant, staffId, ip, "identity.person_linked", patientId, after);
        if (fresh) {
            publish(tenant, linked.personId(), patientId, region, linked.assurance());
        }
        return new Result(Kind.LINKED, linked.personRef(), linked.assurance(), List.of());
    }

    /** L2: attaches the patient's verified ABHA (IDC-017) to the Person behind their clinic reference. */
    public String verifyAbha(String personRef, String abhaTxnRef, UUID staffId, String ip) {
        UUID tenant = tenantContext.current();
        UUID patient = subjects.findByPersonRef(personRef).orElseThrow(ApiException::notFound);
        String region = region(tenant);
        IdentityPersons.Abha abha = abhaOf(region, patient);
        if (abha == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "abha-not-verified", "ABHA not verified", "This patient has no ABHA verified at this clinic yet.");
        }
        boolean wasL2 = persons.status(region, tenant, personRef).map(r -> "L2".equals(r.assurance())).orElse(false);
        String assurance = persons.verifyAbha(region, tenant, personRef, abha).orElseThrow(ApiException::notFound);
        audit(tenant, staffId, ip, "identity.person_verified_l2", patient, Map.of("assurance", assurance, "abhaLast4", abha.last4(), "abhaTxnRef", abhaTxnRef));
        if (!wasL2) {
            publish(tenant, personIdOf(tenant, patient), patient, region, assurance);
        }
        return assurance;
    }

    @Transactional(readOnly = true)
    public Status status(String personRef) {
        UUID tenant = tenantContext.current();
        return persons.status(region(tenant), tenant, personRef).map(r -> new Status(true, r.assurance(), r.abhaLast4().stream().map(l -> "ABHA ••••" + l).toList()))
                .orElse(new Status(false, null, List.of()));
    }

    /** The patient's login account: self and dependants with the names of the clinics each is linked at, never record contents. */
    @Transactional(readOnly = true)
    public List<Member> myPersons(String patientRef) {
        UUID tenant = tenantContext.current();
        UUID patient = patientRefs.patientIdFor(patientRef).orElseThrow(ApiException::notFound);
        String region = region(tenant);
        UUID person = personIdOf(tenant, patient);
        if (person == null) {
            return List.of();
        }
        return persons.accountPersons(region, person).stream().map(l -> new Member(keys.personRef(l.personId(), tenant), firstName(l.personId(), l.nameEnc()), l.relation(), l.facilities())).toList();
    }

    // ---- helpers ----

    private UUID personIdOf(UUID tenant, UUID patient) {
        return persons.linkedPerson(region(tenant), tenant, patient).orElse(null);
    }

    /** Constant-time check of an unconsumed, unexpired, attempt-limited challenge bound to this patient and number. A wrong code costs an attempt. */
    private boolean codeAccepted(UUID tenant, UUID patientId, String challengeId, String code, String phoneHash) {
        Map<String, Object> c = jdbc.queryForList("SELECT otp_hash, attempts, expires_at, consumed_at, phone_hash FROM person_link_challenges WHERE id = ? AND tenant_id = ? AND patient_id = ? FOR UPDATE",
                challengeId, tenant, patientId).stream().findFirst().orElse(null);
        if (c == null || c.get("consumed_at") != null || ((Timestamp) c.get("expires_at")).toInstant().isBefore(clock.now()) || (Integer) c.get("attempts") >= OTP_MAX_ATTEMPTS) {
            return false;
        }
        boolean ok = phoneHash != null && phoneHash.equals(c.get("phone_hash")) && code != null
                && MessageDigest.isEqual(keys.otpHash(challengeId, code).getBytes(StandardCharsets.UTF_8), String.valueOf(c.get("otp_hash")).getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            jdbc.update("UPDATE person_link_challenges SET attempts = attempts + 1 WHERE tenant_id = ? AND id = ?", tenant, challengeId);
        }
        return ok;
    }

    private IdentityPersons.Abha abhaOf(String region, UUID patientId) {
        // patient_identifiers.verified_via is NOT NULL and limited to ABDM methods, so every ABHA read here was ABDM-verified (gate #3)
        String number = healthIds.ofPatient(patientId).abhaNumber();
        if (number == null) {
            return null;
        }
        String norm = number.replaceAll("\\D", "");
        UUID rowId = UUID.randomUUID();
        return new IdentityPersons.Abha(keys.blind("ABHA_NUMBER", region, norm), seal("person_identifiers", "value_enc", rowId, norm), norm.substring(Math.max(0, norm.length() - 4)));
    }

    private PersonLinkSubjects.Subject subject(UUID patientId) {
        return subjects.find(patientId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "No such patient."));
    }

    private String region(UUID tenant) {
        String r = clock.region(tenant);
        if (r == null) {
            throw ApiException.notFound();
        }
        return r;
    }

    private static String digits(String phone) {
        return phone == null ? "" : phone.replaceAll("\\D", "");
    }

    private byte[] seal(String table, String column, UUID rowId, String value) {
        return cipher.encrypt(value.getBytes(StandardCharsets.UTF_8), FieldCipher.Aad.of("identity", table, column, rowId));
    }

    private String firstName(UUID personId, byte[] nameEnc) {
        String name = new String(cipher.decrypt(nameEnc, FieldCipher.Aad.of("identity", "persons", "name_enc", personId)), StandardCharsets.UTF_8);
        int sp = name.indexOf(' ');
        return sp > 0 ? name.substring(0, sp) : name;
    }

    private void audit(UUID tenant, UUID staffId, String ip, String action, UUID patientId, Map<String, ?> after) {
        ActorDirectory.Actor a = actors.findActor(tenant, staffId).orElse(null);
        audit.record(tenant, "staff", staffId, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), ip, action, "patient", patientId, null, after);
    }

    private void publish(UUID tenant, UUID personId, UUID patientId, String region, String assurance) {
        events.publish(tenant, DomainEventType.IDENTITY_PERSON_LINKED, patientId, eventData(region, personId, patientId, assurance));
    }

    private static Map<String, Object> eventData(String region, UUID personId, UUID patientId, String assurance) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("region", region);
        d.put("personId", personId);
        d.put("patientId", patientId);
        d.put("assurance", assurance);
        return d;
    }
}
