package com.nabd.hms.exchange.internal.policy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * IDC-029: an explicit care-team member of one encounter (the first leg's queue_entries id). Adding someone widens who can read the
 * patient, so the caller must be the encounter's treating doctor, already on its care team, or hold setup:edit (owner); anyone else
 * gets 404, like a hidden encounter. Audited. A repeat for the same member changes the role.
 */
@RestController
@Transactional
class CareTeamController {

    @Schema(name = "CareTeamMemberRequest")
    record Request(@NotNull UUID staffId, @NotBlank @Size(max = 40) String role) {
    }

    @Schema(name = "CareTeamMember")
    record Member(UUID id, UUID encounterId, UUID staffId, String role) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final AuditService audit;
    private final ActorDirectory actors;

    CareTeamController(JdbcTemplate jdbc, TenantContext tenantContext, AuditService audit, ActorDirectory actors) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.audit = audit;
        this.actors = actors;
    }

    @PostMapping("/v1/clinical/encounters/{id}/care-team")
    @PreAuthorize("hasAuthority('clinical:edit')")
    @ResponseStatus(HttpStatus.CREATED)
    Member add(@AuthenticationPrincipal Jwt jwt, Authentication auth, @PathVariable UUID id, @RequestBody @Valid Request body) {
        UUID t = tenantContext.current();
        UUID caller = UUID.fromString(jwt.getSubject());
        boolean encounter = !jdbc.queryForList("SELECT 1 FROM queue_entries q WHERE q.tenant_id = ? AND q.id = ? AND COALESCE(q.encounter_id, q.id) = q.id",
                t, id).isEmpty();
        boolean mayAdd = encounter && (auth.getAuthorities().stream().anyMatch(a -> "setup:edit".equals(a.getAuthority()))
                || !jdbc.queryForList("SELECT 1 FROM queue_entries q WHERE q.tenant_id = ? AND COALESCE(q.encounter_id, q.id) = ? AND q.doctor_id = ? "
                + "UNION ALL SELECT 1 FROM care_team_members c WHERE c.tenant_id = ? AND c.encounter_id = ? AND c.staff_id = ?", t, id, caller, t, id, caller).isEmpty());
        if (!mayAdd) {
            throw ApiException.notFound();
        }
        if (jdbc.queryForList("SELECT 1 FROM staff WHERE tenant_id = ? AND id = ? AND status = 'active'", t, body.staffId()).isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-care-team", "Invalid care team member", "The staff member was not found or is not active.",
                    Map.of("code", "STAFF_NOT_FOUND"));
        }
        UUID memberId = jdbc.queryForObject("INSERT INTO care_team_members (tenant_id, encounter_id, staff_id, role, added_by) VALUES (?,?,?,?,?) "
                + "ON CONFLICT (tenant_id, encounter_id, staff_id) DO UPDATE SET role = EXCLUDED.role RETURNING id", UUID.class, t, id, body.staffId(), body.role().trim(), caller);
        ActorDirectory.Actor actor = actors.findActor(t, caller).orElseThrow(ApiException::notFound);
        audit.record(t, "staff", caller, actor.name(), actor.role(), null, "clinical.care_team.member_added", "care_team_member", memberId, null,
                Map.of("encounterId", id.toString(), "staffId", body.staffId().toString(), "role", body.role().trim()));
        return new Member(memberId, id, body.staffId(), body.role().trim());
    }
}
