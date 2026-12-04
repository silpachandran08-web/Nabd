package com.nabd.control.provisioning;

import com.nabd.control.provisioning.CellClient.CellException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-062 AC4: suspending or offboarding a clinic needs a second operator. One operator requests, a DIFFERENT operator approves,
 * and only then is the cell called with both ids. The cell revokes the clinic's sessions (PLT-007), notifies the owner and
 * answers 409 INVALID_TRANSITION for a move its lifecycle does not allow; the request id is the Idempotency-Key, so approving
 * again after a dropped answer cannot apply the move twice.
 *
 * shortcut: operator ids are plain strings from the caller; there is no operator sign-in in this service yet, so the caller
 * (the future operator API) must authenticate them. Not tested against a real operator session.
 */
@Service
public class LifecycleApprovals {

    private final JdbcTemplate jdbc;
    private final CellClient cells;

    public LifecycleApprovals(JdbcTemplate jdbc, CellClient cells) {
        this.jdbc = jdbc;
        this.cells = cells;
    }

    public UUID request(UUID tenantId, String to, String reason, String requestedBy) {
        String cell = jdbc.query("SELECT cell FROM tenant_directory WHERE tenant_id = ?", rs -> rs.next() ? rs.getString(1) : null, tenantId);
        if (cell == null) throw new CellException(404, "TENANT_NOT_FOUND", "No clinic with a pinned cell has that id.", false);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO master.tenant_lifecycle_requests (id, tenant_id, cell, to_status, reason, requested_by) VALUES (?, ?, ?, ?, ?, ?)",
                id, tenantId, cell, to, reason, norm(requestedBy));
        return id;
    }

    private static String norm(String id) {
        return id.trim();
    }

    /** Returns the request's final status: executed, or rejected (the cell refused the move). A dropped network leaves it pending. */
    public String approve(UUID requestId, String approver) {
        approver = norm(approver);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT tenant_id, cell, to_status, reason, requested_by, approved_by, status "
                + "FROM master.tenant_lifecycle_requests WHERE id = ?", requestId);
        if (rows.isEmpty()) throw new CellException(404, "REQUEST_NOT_FOUND", "No such lifecycle request.", false);
        Map<String, Object> r = rows.get(0);
        if (!"pending".equals(r.get("status"))) return (String) r.get("status");
        if (approver.equalsIgnoreCase(norm((String) r.get("requested_by")))) {
            throw new CellException(403, "SELF_APPROVAL", "A second operator must approve.", false);
        }
        if (r.get("approved_by") != null && !approver.equalsIgnoreCase(norm((String) r.get("approved_by")))) {
            throw new CellException(409, "ALREADY_APPROVED", "Another operator already approved this request.", false);
        }
        jdbc.update("UPDATE master.tenant_lifecycle_requests SET approved_by = ? WHERE id = ?", approver, requestId);
        try {
            cells.lifecycle((String) r.get("cell"), requestId, (UUID) r.get("tenant_id"), Map.of("to", r.get("to_status"), "reason", r.get("reason"),
                    "approvedBy", List.of((String) r.get("requested_by"), approver)));
        } catch (CellException e) {
            if (e.retryable()) throw e;
            jdbc.update("UPDATE master.tenant_lifecycle_requests SET status = 'rejected', result_code = ?, decided_at = now() WHERE id = ?", e.code(), requestId);
            return "rejected";
        }
        jdbc.update("UPDATE master.tenant_lifecycle_requests SET status = 'executed', decided_at = now() WHERE id = ?", requestId);
        return "executed";
    }
}
