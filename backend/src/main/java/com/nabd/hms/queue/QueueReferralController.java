package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.CurrentStaff;
import com.nabd.hms.common.RequestMeta;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.shared.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** FIN-034: the desk records (or clears) who referred a visit. The visit module is the only writer of queue_entries.referral_source_id. */
@RestController
@RequestMapping("/v1/queue")
class QueueReferralController {

    public record ReferralSourceRequest(UUID referralSourceId) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ActorDirectory actors;
    private final AuditService audit;

    QueueReferralController(JdbcTemplate jdbc, TenantContext tenantContext, ActorDirectory actors, AuditService audit) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.actors = actors;
        this.audit = audit;
    }

    /** referralSourceId null clears it. 404 for an unknown visit or source. */
    @Idempotent
    @PutMapping("/{id}/referral-source")
    @PreAuthorize("hasAuthority('queue:create')")
    @Transactional
    Map<String, Object> set(@CurrentStaff UUID staffId, @PathVariable UUID id, @Valid @RequestBody ReferralSourceRequest req, HttpServletRequest http) {
        UUID tenantId = tenantContext.current();
        if (req.referralSourceId() != null && Boolean.FALSE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM referral_sources WHERE tenant_id = ? AND id = ? AND active)", Boolean.class, tenantId, req.referralSourceId()))) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "Referral source not found.");
        }
        if (jdbc.update("UPDATE queue_entries SET referral_source_id = ? WHERE tenant_id = ? AND id = ?", req.referralSourceId(), tenantId, id) == 0) {
            throw ApiException.notFound("Visit not found.");
        }
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(new ActorDirectory.Actor(staffId, "Unknown", "Unknown", false));
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), RequestMeta.clientIp(http), "queue.referral_source_set", "queue_entry", id, null,
                Map.of("referralSourceId", String.valueOf(req.referralSourceId())));
        return Map.of("id", id, "referralSourceId", req.referralSourceId() == null ? "" : req.referralSourceId().toString());
    }
}
