package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-049: legal holds. A hold on a patient (or a case of that patient) or on the whole clinic stops retention deletion and erasure for
 * what it covers until it is released; the readers are {@link RetentionService} and {@link ErasureService}. Placing needs the owner's
 * step-up (one use, bound to the scope); both actions are audited with ids and codes only: the free-text reason lives in legal_holds, never in a log.
 */
@Service
public class LegalHoldService implements com.nabd.hms.patient.api.LegalHolds {

    /** The step-up token must name the scope: "legal-hold:" + the patient id, or "legal-hold:tenant". */
    public static final String STEP_UP_TARGET = "legal-hold:";

    @Schema(name = "LegalHoldPlaced")
    public record Placed(UUID holdId) {
    }

    @Schema(name = "LegalHold")
    public record Hold(UUID id, String scope, UUID patientId, Instant placedAt, UUID placedBy, Instant releasedAt) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final AuditService audit;
    private final ActorDirectory actors;

    LegalHoldService(JdbcTemplate jdbc, TenantContext tenantContext, AuditService audit, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public Placed place(UUID staffId, String ip, String scope, UUID patientId, String reason, UUID stepUpId) {
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(ApiException::notFound);
        if (scope == null || !List.of("patient", "tenant", "case").contains(scope)) {
            throw invalid("SCOPE_INVALID", "The scope must be patient, tenant or case.");
        }
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw invalid("REASON_REQUIRED", "A reason of up to 500 characters is required.");
        }
        if ("tenant".equals(scope) ? patientId != null : patientId == null) {
            throw invalid("PATIENT_SCOPE", "A tenant hold names no patient; a patient or case hold names one.");
        }
        if (patientId != null && jdbc.queryForList("SELECT 1 FROM patients WHERE tenant_id = ? AND id = ?", tenant, patientId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The patient was not found.", Map.of("code", "PATIENT_NOT_FOUND"));
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("INSERT INTO legal_holds (id, tenant_id, scope, patient_id, reason, placed_by, step_up_id) VALUES (?,?,?,?,?,?,?)",
                    id, tenant, scope, patientId, reason.trim(), staffId, stepUpId);
        } catch (DuplicateKeyException e) { // uq_legal_holds_step_up: a confirmation is good for one hold
            throw new ApiException(HttpStatus.FORBIDDEN, "step-up-required", "Step-up verification required", "This confirmation was already used; confirm again.",
                    Map.of("code", "STEP_UP_REQUIRED"));
        }
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "retention.legal_hold_placed", "legal_hold", id, null,
                Map.of("scope", scope, "patientId", String.valueOf(patientId)));
        return new Placed(id);
    }

    @Transactional
    public void release(UUID staffId, String ip, UUID id, String reason) {
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(ApiException::notFound);
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw invalid("REASON_REQUIRED", "A reason of up to 500 characters is required.");
        }
        int n = jdbc.update("UPDATE legal_holds SET released_at = now(), released_by = ?, release_reason = ? WHERE tenant_id = ? AND id = ? AND released_at IS NULL",
                staffId, reason.trim(), tenant, id);
        if (n == 0) {
            if (jdbc.queryForList("SELECT 1 FROM legal_holds WHERE tenant_id = ? AND id = ?", tenant, id).isEmpty()) {
                throw ApiException.notFound();
            }
            throw new ApiException(HttpStatus.CONFLICT, "already-released", "Already released", "This legal hold was already released.", Map.of("code", "ALREADY_RELEASED"));
        }
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "retention.legal_hold_released", "legal_hold", id, null, Map.of());
    }

    /** Open holds first (the reason text is not returned: it may name a case). */
    @Transactional(readOnly = true)
    public List<Hold> list() {
        return jdbc.query("SELECT id, scope, patient_id, placed_at, placed_by, released_at FROM legal_holds WHERE tenant_id = ? ORDER BY released_at IS NOT NULL, placed_at DESC LIMIT 200",
                (rs, i) -> new Hold(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getTimestamp(4).toInstant(), rs.getObject(5, UUID.class),
                        rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant()), tenantContext.current());
    }

    @Override
    @Transactional(readOnly = true)
    public boolean anyActive() {
        return !jdbc.queryForList("SELECT 1 FROM legal_holds WHERE tenant_id = ? AND released_at IS NULL LIMIT 1", tenantContext.current()).isEmpty();
    }

    private static ApiException invalid(String code, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-hold", "Invalid legal hold", detail, Map.of("code", code));
    }
}
