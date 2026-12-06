package com.nabd.hms.identity.internal;

import com.nabd.hms.common.ApiException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * IDC-037: every read and write of identity.practitioners and identity.practitioner_registrations, over the identity plane's own pool.
 * Pure SQL: the name key and the verification decision come from the caller. Every query filters on region. The tenant plane cannot reach
 * these tables (IDC-032).
 */
@Component
public class IdentityPractitioners {

    public record Registration(UUID id, UUID practitionerId, String region, String registry, String number, String specialty, LocalDate validFrom,
                               LocalDate validUntil, String status, String method, Instant verifiedAt, String note, UUID documentRef, UUID createdByTenant,
                               Instant createdAt) {
    }

    /** What to insert for a registration. {@code registry} may be UNSPECIFIED only for a backfilled row. */
    public record NewRegistration(UUID practitionerId, String region, String registry, String number, String specialty, LocalDate validFrom, LocalDate validUntil,
                                  UUID documentRef, UUID createdByTenant) {
    }

    private static final String COLS = "id, practitioner_id, region, registry, number, specialty, valid_from, valid_until, status, verification_method, "
            + "verified_at, note, document_ref, created_by_tenant, created_at";

    private static final RowMapper<Registration> MAP = (rs, i) -> new Registration(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6), rs.getObject(7, LocalDate.class), rs.getObject(8, LocalDate.class), rs.getString(9),
            rs.getString(10), rs.getTimestamp(11) == null ? null : rs.getTimestamp(11).toInstant(), rs.getString(12), rs.getObject(13, UUID.class),
            rs.getObject(14, UUID.class), rs.getTimestamp(15).toInstant());

    private final ObjectProvider<IdentityDb> db;

    IdentityPractitioners(ObjectProvider<IdentityDb> db) {
        this.db = db;
    }

    private IdentityDb plane() {
        IdentityDb d = db.getIfAvailable();
        if (d == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "identity-plane-unavailable", "Identity unavailable", "Nabd identity is not available for this deployment.");
        }
        return d;
    }

    /** Runs the work in one identity-plane transaction. */
    public <T> T inTx(java.util.function.Supplier<T> work) {
        return plane().inTx(work);
    }

    public UUID createPractitioner(String region, String nameKey) {
        return plane().jdbc().queryForObject("INSERT INTO identity.practitioners (region, name_key) VALUES (?, ?) RETURNING id", UUID.class, region, nameKey);
    }

    /** The name key of the Practitioner, empty when she is not in this region. */
    public Optional<String> nameKey(String region, UUID practitionerId) {
        return plane().jdbc().queryForList("SELECT name_key FROM identity.practitioners WHERE region = ? AND id = ?", String.class, region, practitionerId).stream().findFirst();
    }

    /** Removes a Practitioner that holds no registration (the one a staff member left when she joined the holder of a registration). */
    public void deleteIfEmpty(String region, UUID practitionerId) {
        plane().jdbc().update("DELETE FROM identity.practitioners p WHERE p.region = ? AND p.id = ? AND NOT EXISTS "
                + "(SELECT 1 FROM identity.practitioner_registrations r WHERE r.practitioner_id = p.id)", region, practitionerId);
    }

    /** @throws DuplicateKeyException when (region, registry, number) already exists */
    public UUID insertRegistration(NewRegistration n) {
        return plane().jdbc().queryForObject("INSERT INTO identity.practitioner_registrations (practitioner_id, region, registry, number, specialty, valid_from, valid_until, "
                        + "document_ref, created_by_tenant) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id", UUID.class, n.practitionerId(), n.region(), n.registry(), n.number(),
                n.specialty(), n.validFrom() == null ? null : Date.valueOf(n.validFrom()), n.validUntil() == null ? null : Date.valueOf(n.validUntil()), n.documentRef(),
                n.createdByTenant());
    }

    public Optional<Registration> byNumber(String region, String registry, String number) {
        return plane().jdbc().query("SELECT " + COLS + " FROM identity.practitioner_registrations WHERE region = ? AND registry = ? AND lower(number) = lower(?) AND registry <> 'UNSPECIFIED'",
                MAP, region, registry, number).stream().findFirst();
    }

    /** The plane is one region's database and a registration id is unique in it, so the operator path needs no region. */
    public Optional<Registration> byId(UUID id) {
        return plane().jdbc().query("SELECT " + COLS + " FROM identity.practitioner_registrations WHERE id = ?", MAP, id).stream().findFirst();
    }

    public List<Registration> ofPractitioners(String region, Collection<UUID> practitionerIds) {
        if (practitionerIds.isEmpty()) {
            return List.of();
        }
        return plane().jdbc().query("SELECT " + COLS + " FROM identity.practitioner_registrations WHERE region = ? AND practitioner_id = ANY(?) ORDER BY practitioner_id, created_at, id",
                ps -> {
                    ps.setString(1, region);
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", practitionerIds.toArray(UUID[]::new)));
                }, MAP);
    }

    /** The review queue: pending registrations of the plane that carry a document, oldest first. */
    public List<Registration> pendingWithDocument(int limit) {
        return plane().jdbc().query("SELECT " + COLS + " FROM identity.practitioner_registrations WHERE status = 'pending' AND document_ref IS NOT NULL "
                + "ORDER BY created_at, id LIMIT ?", MAP, limit);
    }

    /** Moves a pending registration to verified; false when it was not pending (already verified or rejected). Single statement, so two callers cannot both win. */
    public boolean markVerified(UUID id, String method, UUID by, Instant at, String note) {
        return plane().jdbc().update("UPDATE identity.practitioner_registrations SET status = 'verified', verification_method = ?, verified_at = ?, verified_by = ?, note = ? "
                + "WHERE id = ? AND status = 'pending'", method, java.sql.Timestamp.from(at), by, note, id) == 1;
    }
}
