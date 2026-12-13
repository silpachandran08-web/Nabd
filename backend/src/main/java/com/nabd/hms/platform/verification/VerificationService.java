package com.nabd.hms.platform.verification;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.OperatorVerification;
import com.nabd.hms.common.RegistrationLanding;
import com.nabd.hms.common.StepUpVerifier;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.platform.PlatformAudit;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLG-LIVE: the self-serve clinic's registrations and the operator decision behind the hard go-live gate. The owner submits one
 * registration at a time with a single-use step-up bound to "setup-verification"; format is checked here, the number lands in the
 * table that already owns it (staff, pharmacy settings, lab settings) and the row waits as format_valid. Only an operator sets
 * verified or rejected. Numbers never go to logs or audit rows: the audit names the kind and the status.
 */
@Service
public class VerificationService implements OperatorVerification {

    public static final String STEP_UP_TARGET = "setup-verification";

    @Schema(name = "PlgVerificationView")
    public record View(UUID id, String kind, UUID staffId, String number, String state, String status, String rejectReason, Instant verifiedAt) {
    }

    @Schema(name = "PlgVerificationQueueItem")
    public record QueueItem(UUID id, UUID tenantId, String tenantName, String kind, String number, String state, String status, Instant createdAt) {
    }

    private final VerificationRepository repo;
    private final TenantContext tenantContext;
    private final ActorDirectory actors;
    private final StepUpVerifier stepUp;
    private final AuditService audit;
    private final PlatformAudit platformAudit;
    private final List<RegistrationLanding> landings;

    VerificationService(VerificationRepository repo, TenantContext tenantContext, ActorDirectory actors, StepUpVerifier stepUp, AuditService audit,
                        PlatformAudit platformAudit, List<RegistrationLanding> landings) {
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.actors = actors;
        this.stepUp = stepUp;
        this.audit = audit;
        this.platformAudit = platformAudit;
        this.landings = landings;
    }

    // ---- the gate ----------------------------------------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public boolean isVerified(Need need) {
        UUID tenant = tenantContext.current();
        return !repo.gateApplies(tenant) || repo.anyVerified(tenant, need == Need.CONTROLLED_DRUGS ? List.of("drug_licence") : List.of("nmc_reg", "state_council_reg", "cea_reg"));
    }

    @Override
    @Transactional(readOnly = true)
    public void require(Need need) {
        if (!isVerified(need)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "VERIFICATION_REQUIRED", "VERIFICATION_REQUIRED", need == Need.CONTROLLED_DRUGS
                    ? "Controlled drugs stay off until a Nabd operator has verified your drug licence."
                    : "The national health-exchange link stays off until a Nabd operator has verified your registration.");
        }
    }

    // ---- owner -------------------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<View> mine() {
        return repo.forTenant(tenantContext.current()).stream().map(VerificationService::view).toList();
    }

    @Transactional
    public View submit(UUID staffId, String ip, String kind, String number, String state, UUID forStaff, String licenceKey, String stepUpToken) {
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor owner = actors.findActor(tenant, staffId).filter(a -> "Owner".equals(a.role()))
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "NOT_OWNER", "NOT_OWNER", "Only the clinic owner can submit registrations."));
        StepUpVerifier.StepUp su = stepUp.requireFor(stepUpToken, staffId, STEP_UP_TARGET);
        if (!repo.regionAsksForVerification(tenant)) {
            throw new ApiException(HttpStatus.CONFLICT, "VERIFICATION_NOT_REQUIRED", "VERIFICATION_NOT_REQUIRED", "This clinic's region does not use registration verification.");
        }
        String no = VerificationFormats.normal(number);
        String st = state == null || state.isBlank() ? null : state.strip();
        VerificationFormats.problem(kind, no, st).ifPresent(p -> {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_FORMAT", "INVALID_FORMAT", p);
        });
        boolean person = "nmc_reg".equals(kind) || "state_council_reg".equals(kind);
        UUID subject = VerificationRepository.NO_STAFF;
        if (person) {
            subject = forStaff == null ? staffId : forStaff;
            if (actors.findActor(tenant, subject).isEmpty()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "UNKNOWN_STAFF", "UNKNOWN_STAFF", "That staff member is not in this clinic.");
            }
        }
        if ("drug_licence".equals(kind) && (licenceKey == null || licenceKey.isBlank())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_FORMAT", "INVALID_FORMAT", "Say which licence form this number belongs to.");
        }
        UUID id = repo.upsert(tenant, kind, subject, no, st, staffId);
        if (!repo.consume(su.assertionId(), id, tenant, staffId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "STEP_UP_REUSED", "STEP_UP_REUSED", "This confirmation was already used. Confirm again.");
        }
        for (RegistrationLanding l : landings) {
            if (l.supports(kind)) {
                l.land(kind, person ? subject : null, licenceKey == null ? null : licenceKey.strip(), no);
            }
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("kind", kind);
        after.put("status", repo.find(id).orElseThrow().status());
        audit.record(tenant, "staff", staffId, owner.name(), owner.role(), ip, "setup.verification_submitted", "tenant_verification", id, null, after);
        return repo.find(id).map(VerificationService::view).orElseThrow();
    }

    // ---- operator ----------------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<QueueItem> queue(String status) {
        return repo.queue(status).stream().map(r -> new QueueItem(r.id(), r.tenantId(), r.tenantName(), r.kind(), r.number(), r.state(), r.status(), r.createdAt())).toList();
    }

    public static String operatorStepUpTarget(String action, UUID id) {
        return "platform-verification:" + action + ":" + id;
    }

    @Transactional
    public View decide(UUID id, boolean verified, String reason, UUID operatorId, String ip, String stepUpToken) {
        stepUp.requireOperatorFor(stepUpToken, operatorId, operatorStepUpTarget(verified ? "verify" : "reject", id));
        VerificationRepository.Row r = repo.find(id).orElseThrow(() -> ApiException.notFound("No such registration."));
        if (!repo.decide(id, verified ? "verified" : "rejected", operatorId, verified ? null : reason)) {
            throw new ApiException(HttpStatus.CONFLICT, "ALREADY_DECIDED", "ALREADY_DECIDED", "This registration was already decided or was changed by the clinic.");
        }
        platformAudit.record(r.tenantId(), operatorId, ip, verified ? "platform_verification.verified" : "platform_verification.rejected", "tenant_verification", id,
                Map.of("kind", r.kind(), "status", verified ? "verified" : "rejected"));
        return repo.find(id).map(VerificationService::view).orElseThrow();
    }

    /** IN4-O11: an operator withdraws a verification (licence lapsed, wrong number verified). The gate closes at once; entries already in the registers stay. */
    @Transactional
    public View revoke(UUID id, String reason, UUID operatorId, String ip, String stepUpToken) {
        stepUp.requireOperatorFor(stepUpToken, operatorId, operatorStepUpTarget("revoke", id));
        VerificationRepository.Row r = repo.find(id).orElseThrow(() -> ApiException.notFound("No such registration."));
        if (!repo.revoke(id, reason)) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_VERIFIED", "NOT_VERIFIED", "Only a verified registration can be revoked.");
        }
        platformAudit.record(r.tenantId(), operatorId, ip, "platform_verification.revoked", "tenant_verification", id, Map.of("kind", r.kind(), "status", "rejected"));
        return repo.find(id).map(VerificationService::view).orElseThrow();
    }

    private static View view(VerificationRepository.Row r) {
        return new View(r.id(), r.kind(), VerificationRepository.NO_STAFF.equals(r.subjectStaffId()) ? null : r.subjectStaffId(), r.number(), r.state(), r.status(),
                r.rejectReason(), r.verifiedAt());
    }
}
