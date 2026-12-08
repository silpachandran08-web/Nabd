package com.nabd.hms.consent.internal;

import com.nabd.hms.common.ApiException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * IDC-040: every read of consent.* and every call of a transition function, over the consent plane's own pool (nabd_exchange: SELECT and
 * EXECUTE only). Pure SQL. A transaction is bound to one facility, so a read returns only artefacts that facility is a party to; the
 * transition functions are definer functions and do not look at the caller, so the service checks the party before it calls one.
 */
@Component
public class ConsentStore {

    public record Row(UUID id, String publicRef, String region, UUID personId, UUID requestingTenantId, UUID providingTenantId, String purposeCode,
                      List<String> categories, String status, boolean breakGlass, Instant reviewDueAt, String storageMode, Instant dataEraseAt,
                      Integer maxAccessCount, int accessCount, String body, String bodyHash, String signatureJws, String signingKid, Instant validUntil,
                      Instant createdAt, Instant activatedAt) {
    }

    public record ApprovalRow(String capacity, String decision, String channel, Instant decidedAt, String approvedBodyHash) {
    }

    public record Created(UUID id, String publicRef) {
    }

    /** IDC-058: one ABDM mirror as stored; scopeJson is what ABDM granted (hiTypes, date range, expiry, care contexts). */
    public record External(UUID id, String publicRef, UUID personId, String status, List<String> categories, Instant validUntil, String bodyHash, String scopeJson) {
    }

    public record Mirrored(UUID id, String publicRef, boolean created) {
    }

    /** Arguments of consent.request(); the body and its hash are the service's (RFC 8785 is not available in SQL). */
    public record NewArtefact(String region, UUID personId, UUID requestingTenantId, UUID providingTenantId, String purposeCode, List<String> categories,
                              Instant validUntil, boolean breakGlass, Instant reviewDueAt, String storageMode, Instant dataEraseAt, Integer maxAccessCount,
                              UUID requestedBy, String bodyJson, String bodyHash, Instant at) {
    }

    private static final String COLS = "id, public_ref, region, person_id, requesting_tenant_id, providing_tenant_id, purpose_code, categories, status, break_glass, "
            + "review_due_at, storage_mode, data_erase_at, max_access_count, access_count, body::text, body_hash, signature_jws, signing_kid, valid_until, created_at, activated_at";

    private final ObjectProvider<ConsentDb> db;

    ConsentStore(ObjectProvider<ConsentDb> db) {
        this.db = db;
    }

    private ConsentDb plane() {
        ConsentDb d = db.getIfAvailable();
        if (d == null) throw ConsentDb.unavailable();
        return d;
    }

    public Optional<Row> find(UUID tenant, UUID id) {
        ConsentDb d = plane();
        return d.inTx(tenant, () -> d.jdbc().query("SELECT " + COLS + " FROM consent.consent_artefacts WHERE id = ?", (rs, i) -> row(rs), id).stream().findFirst());
    }

    public List<ApprovalRow> approvals(UUID tenant, UUID id) {
        ConsentDb d = plane();
        return d.inTx(tenant, () -> d.jdbc().query("SELECT capacity, decision, channel, decided_at, approved_body_hash FROM consent.consent_approvals WHERE artefact_id = ? ORDER BY decided_at, capacity",
                (rs, i) -> new ApprovalRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getString(5)), id));
    }

    /** role requester | provider | approver (null = any party); newest first; keyset cursor (createdAt, id). One extra row tells the caller there is a next page. */
    public List<Row> list(UUID tenant, UUID staff, String role, String status, Instant afterAt, UUID afterId, int limit) {
        ConsentDb d = plane();
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM consent.consent_artefacts a WHERE true");
        List<Object> args = new ArrayList<>();
        if ("requester".equals(role)) {
            sql.append(" AND requesting_tenant_id = ?");
            args.add(tenant);
        } else if ("provider".equals(role)) {
            sql.append(" AND providing_tenant_id = ?");
            args.add(tenant);
        } else if ("approver".equals(role)) {
            sql.append(" AND EXISTS (SELECT 1 FROM consent.consent_approvals p WHERE p.artefact_id = a.id AND p.approver_ref = ?)");
            args.add(staff);
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        if (afterAt != null) {
            sql.append(" AND (created_at, id) < (?, ?)");
            args.add(Timestamp.from(afterAt));
            args.add(afterId);
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
        args.add(limit + 1);
        return d.inTx(tenant, () -> d.jdbc().query(sql.toString(), (rs, i) -> row(rs), args.toArray()));
    }

    /** IDC-058: the ABDM mirror of one consentId, only when the bound facility is its party (row policy). */
    public Optional<External> findExternal(UUID tenant, String externalRef) {
        ConsentDb d = plane();
        return d.inTx(tenant, () -> d.jdbc().query("SELECT id, public_ref, person_id, status, categories, valid_until, body_hash, external_scope::text FROM consent.consent_artefacts "
                + "WHERE source = 'ABDM' AND external_ref = ?", (rs, i) -> new External(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4),
                Arrays.asList((String[]) rs.getArray(5).getArray()), rs.getTimestamp(6).toInstant(), rs.getString(7), rs.getString(8)), externalRef).stream().findFirst());
    }

    public Mirrored mirrorExternal(UUID tenant, String region, UUID person, String externalRef, String purpose, List<String> categories, Instant validUntil, String scopeJson,
                                   String bodyJson, String bodyHash, Instant at) {
        return call(tenant, d -> d.jdbc().queryForObject("SELECT id, public_ref, created FROM consent.mirror_external(?::text, ?::uuid, ?::uuid, ?::text, ?::text, ?::text[], ?::timestamptz, "
                        + "?::jsonb, ?::jsonb, ?::text, ?::timestamptz)", (rs, i) -> new Mirrored(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3)),
                region, person, tenant, externalRef, purpose, textArray(categories), ts(validUntil), scopeJson, bodyJson, bodyHash, ts(at)));
    }

    public String closeExternal(UUID tenant, UUID id, String status, Instant at) {
        return text(tenant, "SELECT consent.close_external(?::uuid, ?::text, ?::timestamptz)", id, status, ts(at));
    }

    public Created request(UUID tenant, NewArtefact n) {
        return call(tenant, d -> d.jdbc().queryForObject("SELECT id, public_ref FROM consent.request(?::text, ?::uuid, ?::uuid, ?::uuid, ?::text, ?::text[], ?::timestamptz, ?::boolean, "
                        + "?::timestamptz, ?::text, ?::timestamptz, ?::int, ?::uuid, ?::jsonb, ?::text, ?::timestamptz)", (rs, i) -> new Created(rs.getObject(1, UUID.class), rs.getString(2)),
                n.region(), n.personId(), n.requestingTenantId(), n.providingTenantId(), n.purposeCode(), textArray(n.categories()), ts(n.validUntil()), n.breakGlass(),
                ts(n.reviewDueAt()), n.storageMode(), ts(n.dataEraseAt()), n.maxAccessCount(), n.requestedBy(), n.bodyJson(), n.bodyHash(), ts(n.at())));
    }

    public String approve(UUID tenant, UUID id, String capacity, UUID approver, String channel, String bodyHash, Instant at) {
        return text(tenant, "SELECT consent.approve(?::uuid, ?::text, ?::uuid, ?::text, ?::text, ?::timestamptz)", id, capacity, approver, channel, bodyHash, ts(at));
    }

    public String deny(UUID tenant, UUID id, String capacity, UUID approver, String channel, Instant at) {
        return text(tenant, "SELECT consent.deny(?::uuid, ?::text, ?::uuid, ?::text, ?::timestamptz)", id, capacity, approver, channel, ts(at));
    }

    public String cancel(UUID tenant, UUID id, UUID actor, Instant at) {
        return text(tenant, "SELECT consent.cancel(?::uuid, ?::uuid, ?::timestamptz)", id, actor, ts(at));
    }

    public String narrow(UUID tenant, UUID id, List<String> categories, UUID actor, String bodyJson, String bodyHash, String jws, String kid, Instant at) {
        return text(tenant, "SELECT consent.narrow(?::uuid, ?::text[], ?::uuid, ?::jsonb, ?::text, ?::text, ?::text, ?::timestamptz)", id, textArray(categories), actor, bodyJson, bodyHash, jws, kid, ts(at));
    }

    public Instant activate(UUID tenant, UUID id, String bodyHash, String jws, String kid, Instant at) {
        Timestamp t = call(tenant, d -> d.jdbc().queryForObject("SELECT consent.activate(?::uuid, ?::text, ?::text, ?::text, ?::timestamptz)", Timestamp.class, id, bodyHash, jws, kid, ts(at)));
        return t.toInstant();
    }

    public String revoke(UUID tenant, UUID id, String actorType, UUID actor, Instant at) {
        return text(tenant, "SELECT consent.revoke(?::uuid, ?::text, ?::uuid, ?::timestamptz)", id, actorType, actor, ts(at));
    }

    public String expire(UUID tenant, UUID id, Instant at) {
        return text(tenant, "SELECT consent.expire(?::uuid, ?::timestamptz)", id, ts(at));
    }

    public int recordAccess(UUID tenant, UUID id, UUID actor, Instant at) {
        Integer n = call(tenant, d -> d.jdbc().queryForObject("SELECT consent.record_access(?::uuid, ?::uuid, ?::uuid, '{}'::jsonb, ?::timestamptz)", Integer.class, id, tenant, actor, ts(at)));
        return n;
    }

    /** 0 when the chain of {@code kind} (events | access) is intact, else the first broken seq. */
    public long verifyChain(UUID tenant, UUID id, String kind) {
        Long n = call(tenant, d -> d.jdbc().queryForObject("SELECT consent.verify_chain(?::uuid, ?::text)", Long.class, id, kind));
        return n == null ? 0 : n;
    }

    private String text(UUID tenant, String sql, Object... args) {
        return call(tenant, d -> d.jdbc().queryForObject(sql, String.class, args));
    }

    private <T> T call(UUID tenant, java.util.function.Function<ConsentDb, T> work) {
        ConsentDb d = plane();
        try {
            return d.inTx(tenant, () -> work.apply(d));
        } catch (DataAccessException e) {
            throw translate(e);
        }
    }

    /** The SQLSTATEs of V2 (CN001..CN008) as the problem the API returns; a CHECK that the service's own validation missed is a 422, never a 500. */
    static RuntimeException translate(DataAccessException e) {
        String state = null;
        for (Throwable t = e; t != null && state == null; t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null && s.getSQLState().startsWith("CN")) state = s.getSQLState();
        }
        if (state != null) {
            return switch (state) {
                case "CN001" -> ApiException.notFound();
                case "CN002" -> new ApiException(HttpStatus.CONFLICT, "illegal-transition", "Illegal transition", "The consent is not in a state that allows this change.");
                case "CN003" -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "widening-forbidden", "Widening forbidden", "A consent can only be narrowed: the categories must be a smaller set of the current ones.");
                case "CN004" -> new ApiException(HttpStatus.CONFLICT, "stale-body", "The consent changed", "The consent changed since it was shown; reload it.");
                case "CN005" -> new ApiException(HttpStatus.CONFLICT, "access-limit-reached", "Access limit reached", "The consent allows no further access.");
                case "CN006" -> new ApiException(HttpStatus.CONFLICT, "signature-required", "Signature required", "The artefact must be signed.");
                case "CN007" -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "nothing-to-narrow", "Nothing to narrow", "The categories are the same as the current ones.");
                default -> new IllegalStateException("consent plane refused the change (" + state + ")");
            };
        }
        if (e instanceof DataIntegrityViolationException) {
            return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "consent-constraint", "Consent rule violated", "The consent breaks a rule of the artefact (validity cap, break-glass review, stored copy erase date or access limit).");
        }
        return e;
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    /** Category tokens are validated by the service ({@code ^[a-z0-9_.-]{1,40}$}), so a Postgres array literal needs no quoting. */
    private static String textArray(List<String> v) {
        return "{" + String.join(",", v) + "}";
    }

    private static Row row(ResultSet rs) throws SQLException {
        Timestamp review = rs.getTimestamp("review_due_at");
        Timestamp erase = rs.getTimestamp("data_erase_at");
        Timestamp activated = rs.getTimestamp("activated_at");
        int max = rs.getInt("max_access_count");
        Integer maxAccess = rs.wasNull() ? null : max;
        return new Row(rs.getObject("id", UUID.class), rs.getString("public_ref"), rs.getString("region"), rs.getObject("person_id", UUID.class),
                rs.getObject("requesting_tenant_id", UUID.class), rs.getObject("providing_tenant_id", UUID.class), rs.getString("purpose_code"),
                Arrays.asList((String[]) rs.getArray("categories").getArray()), rs.getString("status"), rs.getBoolean("break_glass"),
                review == null ? null : review.toInstant(), rs.getString("storage_mode"), erase == null ? null : erase.toInstant(), maxAccess,
                rs.getInt("access_count"), rs.getString("body"), rs.getString("body_hash"), rs.getString("signature_jws"), rs.getString("signing_kid"),
                rs.getTimestamp("valid_until").toInstant(), rs.getTimestamp("created_at").toInstant(), activated == null ? null : activated.toInstant());
    }
}
