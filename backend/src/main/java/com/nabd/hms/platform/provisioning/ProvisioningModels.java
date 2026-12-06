package com.nabd.hms.platform.provisioning;

import java.util.List;

import java.time.Instant;
import java.util.UUID;

final class ProvisioningModels {

    private ProvisioningModels() {
    }

    record Job(UUID id, UUID requestedBy, String tenantSlug, String tenantName, String region,
               String ownerEmail, String ownerName, String ownerMobile, String brandName, String status, String path,
               UUID createdTenantId, UUID createdOwnerId, UUID createdBrandId,
               boolean ownerNewlyCreated, boolean brandNewlyCreated,
               Instant approvedAt, UUID approvedBy, Branch branch, String edition,
               String origin, String demoSpecialty, UUID trialSignupId) {

        /** PLT-022: started by an owner to add a branch; requestedBy (an operator) is null for these. */
        boolean isBranch() {
            return branch != null;
        }

        /** PHL-032: a pharmacy-only tenant. An add-branch job is never one; the default edition is a clinic. */
        boolean pharmacy() {
            return branch == null && "pharmacy".equals(edition);
        }

        /** PHL-056: a lab-only tenant; never an add-branch job. */
        boolean lab() {
            return branch == null && "lab".equals(edition);
        }

        /** ADM-003: a self-serve trial; its job also loads the synthetic demo clinic (seed_demo). */
        boolean isTrial() {
            return trialSignupId != null;
        }

        boolean isGatedAndUnapproved() {
            return "enterprise".equals(path) && approvedAt == null;
        }
    }

    /** PLT-022: what an owner asked for. The region is not here on purpose: it is always the source clinic's. */
    record Branch(UUID sourceTenantId, UUID requestedByStaff, UUID plannedTenantId, String code, String address, String timezone,
                  List<String> copySections) {
    }

    record JobStep(UUID id, UUID jobId, String stepName, int stepOrder, String status,
                   Instant startedAt, Instant completedAt, String errorDetail) {
    }

    record JobWithSteps(Job job, List<JobStep> steps) {
    }

    /** Only verify_invite_owner ever populates either field — every other step yields NONE. Two
     * separate invites now exist for the same real-world owner: the per-tenant staff row (accept at
     * /accept-invite) and the top-level Owner account PIN (accept at /owner/accept-invite) that lets
     * the same person log into every clinic they own from one place (NB-350). */
    record StepResult(String staffInviteToken, String ownerAccountInviteToken, List<Email> emails) {
        static final StepResult NONE = new StepResult(null, null, List.of());
    }

    /** OPS-012: an email a step wants sent. The step only returns it; ProvisioningService sends it after the step's
     * transaction committed, so a slow or blocked SMTP server never holds a DB connection. */
    record Email(String to, String subject, String body, String what) {
    }
}
