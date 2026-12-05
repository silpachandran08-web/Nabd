package com.nabd.hms.patient;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.Idempotent;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** COM-041: the desk's open alerts (a patient whose phone is locked for re-verification, an assisted consent to confirm) and "mark done". */
@RestController
@Transactional
class DeskTaskController {

    record DeskTask(UUID id, String kind, UUID patientId, String patientName, String mrn, java.time.Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final AuditService audit;
    private final ActorDirectory actors;

    DeskTaskController(JdbcTemplate jdbc, TenantContext tenantContext, AuditService audit, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.audit = audit;
        this.actors = actors;
    }

    @GetMapping("/v1/patients/desk-tasks")
    @PreAuthorize("hasAuthority('patients:edit')")
    List<DeskTask> open() {
        return jdbc.query("""
                SELECT t.id, t.kind, t.patient_id, p.name, p.mrn, t.created_at
                FROM patient_desk_tasks t JOIN patients p ON p.id = t.patient_id AND p.tenant_id = t.tenant_id
                WHERE t.tenant_id = app_tenant_id() AND t.status = 'open' ORDER BY t.created_at LIMIT 200""",
                (rs, i) -> new DeskTask(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getObject("patient_id", UUID.class),
                        rs.getString("name"), rs.getString("mrn"), rs.getTimestamp("created_at").toInstant()));
    }

    @Idempotent
    @PostMapping("/v1/patients/desk-tasks/{id}/done")
    @PreAuthorize("hasAuthority('patients:edit')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void done(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        UUID tenant = tenantContext.current();
        UUID staffId = UUID.fromString(jwt.getSubject());
        List<Map<String, Object>> row = jdbc.queryForList(
                "UPDATE patient_desk_tasks SET status = 'done', done_at = now() WHERE id = ? AND tenant_id = app_tenant_id() AND status = 'open' RETURNING kind, patient_id", id);
        if (row.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "The requested resource was not found.");
        }
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "staff-not-found", "Forbidden", "Forbidden"));
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), null, "patient.desk_task_done", "patient", (UUID) row.get(0).get("patient_id"), null,
                Map.of("kind", row.get(0).get("kind")));
    }
}
