package com.nabd.hms.identity.internal;

import com.nabd.hms.common.ApiException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * IDC-033: every read and write of the Person graph (identity.*), over the identity plane's own pool. Pure SQL: sealing, blind
 * indexes and the pairwise reference are computed by the caller (identity.link), so no key reaches this class. Every query filters
 * on region. The tenant plane cannot reach these tables (IDC-032); a Person is only ever matched through the login account that proved
 * itself by OTP and through a verified identifier, never by a name or a number alone.
 */
@Component
public class IdentityPersons {

    public record Candidate(UUID personId, byte[] nameEnc, List<String> facilities) {
    }

    public record Abha(String blindIndex, byte[] valueEnc, String last4) {
    }

    /** What to write for one link. {@code nameEnc} is sealed against {@code newPersonId}; it is only used when a Person is created. */
    public record Link(String region, UUID tenantId, UUID patientId, String facilityName, String mobileBlindIndex, UUID newAccountId, byte[] mobileEnc,
                       UUID newPersonId, byte[] nameEnc, String dobBlindIndex, UUID confirmPersonId, Abha abha) {
    }

    public record Linked(UUID personId, String personRef, String assurance) {
    }

    public record FacilityLink(String facilityName) {
    }

    /** IDC-044: the clinic patient this Person is linked to at one clinic (the custodian's own record), if any. */
    public Optional<UUID> patientAt(String region, UUID personId, UUID tenantId) {
        return plane().jdbc().queryForList("SELECT patient_id FROM identity.person_links WHERE region = ? AND person_id = ? AND tenant_id = ?", UUID.class, region, personId, tenantId)
                .stream().findFirst();
    }

    /** IDC-054: one clinic record of a Person who has not opted out of the chain directory. */
    public record Peer(UUID personId, UUID tenantId, UUID patientId, byte[] nameEnc) {
    }

    public record Listed(UUID personId, byte[] nameEnc, String relation, List<String> facilities) {
    }

    private final ObjectProvider<IdentityDb> db;

    IdentityPersons(ObjectProvider<IdentityDb> db) {
        this.db = db;
    }

    private IdentityDb plane() {
        IdentityDb d = db.getIfAvailable();
        if (d == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "identity-plane-unavailable", "Identity unavailable", "Nabd identity linking is not available for this deployment.");
        }
        return d;
    }

    /** The person this clinic patient is already linked to, with its assurance. */
    public Optional<UUID> linkedPerson(String region, UUID tenantId, UUID patientId) {
        return plane().jdbc().queryForList("SELECT person_id FROM identity.person_links WHERE region = ? AND tenant_id = ? AND patient_id = ?", UUID.class, region, tenantId, patientId)
                .stream().findFirst();
    }

    /**
     * IDC-054: clinic records (other than the caller's own clinic) of the Persons on the login account with this mobile. A Person who opted
     * out of the chain directory is never returned. Which of the clinics are siblings is decided by the tenant plane, not here.
     */
    public List<Peer> peersByMobile(String region, UUID callerTenant, String mobileBlindIndex, int limit) {
        return plane().jdbc().query("""
                SELECT p.id, l.tenant_id, l.patient_id, p.name_enc FROM identity.login_accounts a
                JOIN identity.login_account_persons ap ON ap.login_account_id = a.id
                JOIN identity.persons p ON p.id = ap.person_id AND p.region = ? AND NOT p.chain_directory_opt_out
                JOIN identity.person_links l ON l.person_id = p.id AND l.region = ? AND l.tenant_id <> ?
                WHERE a.region = ? AND a.mobile_blind_index = ? ORDER BY l.linked_at, l.id LIMIT ?""",
                (rs, i) -> new Peer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getBytes(4)),
                region, region, callerTenant, region, mobileBlindIndex, limit);
    }

    /** IDC-054: the same by date of birth (a keyed hash); the caller narrows by name after unsealing. */
    public List<Peer> peersByDob(String region, UUID callerTenant, String dobBlindIndex, int limit) {
        return plane().jdbc().query("""
                SELECT p.id, l.tenant_id, l.patient_id, p.name_enc FROM identity.persons p
                JOIN identity.person_links l ON l.person_id = p.id AND l.region = ? AND l.tenant_id <> ?
                WHERE p.region = ? AND p.dob_blind_index = ? AND NOT p.chain_directory_opt_out ORDER BY l.linked_at, l.id LIMIT ?""",
                (rs, i) -> new Peer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getBytes(4)),
                region, callerTenant, region, dobBlindIndex, limit);
    }

    /** IDC-054: the patient's choice for her Person. False when the patient is not linked to a Person. */
    public boolean setChainDirectoryOptOut(String region, UUID tenantId, UUID patientId, boolean optOut) {
        return linkedPerson(region, tenantId, patientId)
                .map(person -> plane().jdbc().update("UPDATE identity.persons SET chain_directory_opt_out = ? WHERE id = ? AND region = ?", optOut, person, region) > 0)
                .orElse(false);
    }

    /** Same login account (proven by OTP), same date of birth, and not yet linked at this clinic. Nothing fuzzy: equality on two keyed hashes. */
    public List<Candidate> candidates(String region, UUID tenantId, String mobileBlindIndex, String dobBlindIndex) {
        JdbcTemplate j = plane().jdbc();
        List<Candidate> out = new ArrayList<>();
        for (var r : j.queryForList("""
                SELECT p.id, p.name_enc FROM identity.login_accounts a
                JOIN identity.login_account_persons ap ON ap.login_account_id = a.id
                JOIN identity.persons p ON p.id = ap.person_id
                WHERE a.region = ? AND a.mobile_blind_index = ? AND p.region = ? AND p.dob_blind_index = ?
                  AND NOT EXISTS (SELECT 1 FROM identity.person_links l WHERE l.person_id = p.id AND l.tenant_id = ?)
                ORDER BY p.created_at, p.id""", region, mobileBlindIndex, region, dobBlindIndex, tenantId)) {
            UUID id = (UUID) r.get("id");
            out.add(new Candidate(id, (byte[]) r.get("name_enc"), j.queryForList("SELECT facility_name FROM identity.person_links WHERE person_id = ? AND region = ? ORDER BY linked_at", String.class, id, region)));
        }
        return out;
    }

    /**
     * Links a clinic patient to a Person in one identity transaction. Idempotent per (clinic, patient). A verified ABHA that already
     * belongs to a Person selects that Person (L2); otherwise {@code confirmPersonId} must be one of this account's candidates, or a new
     * Person is made. Conflicts are 409 link-conflict.
     */
    public Linked link(Link cmd, Function<UUID, String> personRef) {
        IdentityDb d = plane();
        try {
            return d.inTx(() -> linkTx(d.jdbc(), cmd, personRef));
        } catch (DuplicateKeyException race) { // a concurrent link of the same patient or Person won the unique key
            throw conflict();
        }
    }

    private Linked linkTx(JdbcTemplate j, Link c, Function<UUID, String> personRef) {
        UUID existing = linkedPerson(c.region(), c.tenantId(), c.patientId()).orElse(null);
        UUID account = j.queryForObject("""
                WITH ins AS (INSERT INTO identity.login_accounts (id, region, mobile_blind_index, mobile_enc) VALUES (?,?,?,?) ON CONFLICT DO NOTHING RETURNING id)
                SELECT id FROM ins UNION ALL SELECT id FROM identity.login_accounts WHERE region = ? AND mobile_blind_index = ? LIMIT 1""", UUID.class,
                c.newAccountId(), c.region(), c.mobileBlindIndex(), c.mobileEnc(), c.region(), c.mobileBlindIndex());
        UUID person = existing;
        if (person == null) {
            UUID byAbha = c.abha() == null ? null : j.queryForList("SELECT person_id FROM identity.person_identifiers WHERE region = ? AND id_type = 'ABHA_NUMBER' AND blind_index = ?",
                    UUID.class, c.region(), c.abha().blindIndex()).stream().findFirst().orElse(null);
            if (byAbha != null) {
                person = byAbha;
            } else if (c.confirmPersonId() != null) {
                person = candidates(c.region(), c.tenantId(), c.mobileBlindIndex(), c.dobBlindIndex()).stream().map(Candidate::personId)
                        .filter(c.confirmPersonId()::equals).findFirst().orElseThrow(IdentityPersons::conflict);
            } else {
                person = c.newPersonId();
                j.update("INSERT INTO identity.persons (id, region, name_enc, dob_blind_index) VALUES (?,?,?,?)", person, c.region(), c.nameEnc(), c.dobBlindIndex());
            }
            if (j.queryForObject("SELECT count(*) FROM identity.person_links WHERE person_id = ? AND tenant_id = ?", Integer.class, person, c.tenantId()) > 0) {
                throw conflict(); // that Person already has another record at this clinic
            }
        }
        boolean first = j.queryForObject("SELECT count(*) FROM identity.login_account_persons WHERE login_account_id = ?", Integer.class, account) == 0;
        j.update("INSERT INTO identity.login_account_persons (login_account_id, person_id, relation) VALUES (?,?,?) ON CONFLICT DO NOTHING", account, person, first ? "self" : "dependant");
        if (c.abha() != null) {
            attachAbha(j, c.region(), person, c.abha());
        }
        String assurance = j.queryForObject("SELECT assurance FROM identity.persons WHERE id = ?", String.class, person);
        if (existing == null) {
            j.update("INSERT INTO identity.person_links (person_id, region, tenant_id, patient_id, person_ref, facility_name, assurance) VALUES (?,?,?,?,?,?,?)",
                    person, c.region(), c.tenantId(), c.patientId(), personRef.apply(person), c.facilityName(), assurance);
        } else {
            j.update("UPDATE identity.person_links SET assurance = ? WHERE person_id = ? AND tenant_id = ? AND patient_id = ?", assurance, person, c.tenantId(), c.patientId());
        }
        String ref = j.queryForObject("SELECT person_ref FROM identity.person_links WHERE tenant_id = ? AND patient_id = ?", String.class, c.tenantId(), c.patientId());
        return new Linked(person, ref, assurance);
    }

    /** L2: attaches a verified ABHA to the Person behind a clinic's reference. 409 identifier-on-other-person when another Person holds it. */
    public Optional<String> verifyAbha(String region, UUID tenantId, String personRef, Abha abha) {
        IdentityDb d = plane();
        return d.inTx(() -> {
            UUID person = d.jdbc().queryForList("SELECT person_id FROM identity.person_links WHERE region = ? AND tenant_id = ? AND person_ref = ?", UUID.class, region, tenantId, personRef)
                    .stream().findFirst().orElse(null);
            if (person == null) {
                return Optional.<String>empty();
            }
            attachAbha(d.jdbc(), region, person, abha);
            d.jdbc().update("UPDATE identity.person_links SET assurance = 'L2' WHERE person_id = ?", person);
            return Optional.of("L2");
        });
    }

    private static void attachAbha(JdbcTemplate j, String region, UUID person, Abha abha) {
        UUID owner = j.queryForList("SELECT person_id FROM identity.person_identifiers WHERE region = ? AND id_type = 'ABHA_NUMBER' AND blind_index = ?", UUID.class, region, abha.blindIndex())
                .stream().findFirst().orElse(null);
        if (owner != null && !owner.equals(person)) {
            throw new ApiException(HttpStatus.CONFLICT, "identifier-on-other-person", "Identifier already linked", "That identifier belongs to a different Nabd identity.");
        }
        if (owner == null) {
            UUID existing = j.queryForList("SELECT id FROM identity.person_identifiers WHERE person_id = ? AND id_type = 'ABHA_NUMBER'", UUID.class, person).stream().findFirst().orElse(null);
            if (existing != null) { // a Person has one ABHA number; a different verified one is a conflict, not a merge
                throw new ApiException(HttpStatus.CONFLICT, "identifier-on-other-person", "Identifier already linked", "This identity already has a different verified ABHA.");
            }
            j.update("INSERT INTO identity.person_identifiers (person_id, region, id_type, blind_index, value_enc, last4, verified_via) VALUES (?,?,'ABHA_NUMBER',?,?,?,'ABDM_OTP')",
                    person, region, abha.blindIndex(), abha.valueEnc(), abha.last4());
        }
        j.update("UPDATE identity.persons SET assurance = 'L2' WHERE id = ?", person);
    }

    /** Link status of a clinic reference: assurance and the masked identifiers (never a raw value). */
    public Optional<StatusRow> status(String region, UUID tenantId, String personRef) {
        JdbcTemplate j = plane().jdbc();
        return j.query("SELECT l.person_id, l.assurance FROM identity.person_links l WHERE l.region = ? AND l.tenant_id = ? AND l.person_ref = ?",
                (rs, i) -> new UUID[]{rs.getObject(1, UUID.class)}, region, tenantId, personRef).stream().findFirst().map(p -> new StatusRow(
                j.queryForObject("SELECT assurance FROM identity.persons WHERE id = ?", String.class, p[0]),
                j.queryForList("SELECT last4 FROM identity.person_identifiers WHERE person_id = ? AND id_type = 'ABHA_NUMBER'", String.class, p[0])));
    }

    public record StatusRow(String assurance, List<String> abhaLast4) {
    }

    /** Every Person on the login accounts the given Person belongs to, with the names of the clinics each is linked at. */
    public List<Listed> accountPersons(String region, UUID anyPersonOfTheAccount) {
        JdbcTemplate j = plane().jdbc();
        List<Listed> out = new ArrayList<>();
        for (var r : j.queryForList("""
                SELECT DISTINCT p.id, p.name_enc, ap2.relation, p.created_at FROM identity.login_account_persons mine
                JOIN identity.login_account_persons ap2 ON ap2.login_account_id = mine.login_account_id
                JOIN identity.persons p ON p.id = ap2.person_id
                WHERE mine.person_id = ? AND p.region = ? ORDER BY p.created_at, p.id""", anyPersonOfTheAccount, region)) {
            UUID id = (UUID) r.get("id");
            out.add(new Listed(id, (byte[]) r.get("name_enc"), (String) r.get("relation"),
                    j.queryForList("SELECT facility_name FROM identity.person_links WHERE person_id = ? AND region = ? ORDER BY linked_at", String.class, id, region)));
        }
        return out;
    }

    private static ApiException conflict() {
        return new ApiException(HttpStatus.CONFLICT, "link-conflict", "Link conflict", "This record cannot be linked to that identity.");
    }
}
