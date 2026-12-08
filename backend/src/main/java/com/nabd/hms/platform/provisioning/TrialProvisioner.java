package com.nabd.hms.platform.provisioning;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

/**
 * ADM-003: the entry the public trial sign-up uses to turn a verified mobile into a tenant. It queues a self-serve job with the
 * synthetic-demo step and starts it on the background worker once the sign-up's own transaction has committed. The owner has no
 * email or stored mobile, so the job carries a non-deliverable placeholder (.invalid) and has no invite step (how the owner signs in
 * is a pending decision).
 */
@Component
public class TrialProvisioner {

    static final List<String> STEPS = List.of("create_tenant", "migrate_schema", "seed_masters", "provision_whatsapp",
            "seed_demo", "go_live");

    /** PLG-OTP: the sign-up's specialty names differ from PricingService/V2910's; without this the derma starter list never applies. */
    public static final java.util.Map<String, String> SPECIALTY_CODES = java.util.Map.of("dermatology", "derma", "general_practice", "gp", "paediatrics", "paediatric");

    /** status is the job's own (queued, running, done, failed, rolled_back); step is the next unfinished one, null when none. */
    public record Progress(String status, String step) {
    }

    private final ProvisioningRepository repo;
    private final BranchProvisioningWorker worker;

    TrialProvisioner(ProvisioningRepository repo, BranchProvisioningWorker worker) {
        this.repo = repo;
        this.worker = worker;
    }

    @Transactional
    public UUID start(UUID signupId, String clinicName, String region, String specialty, String edition) {
        UUID jobId = UUID.randomUUID();
        String slug = "trial-" + signupId.toString().replace("-", "").substring(0, 12);
        repo.insertTrialJob(jobId, signupId, slug, clinicName, region, "trial-" + signupId + "@trial.nabd.invalid", "Clinic owner", clinicName, SPECIALTY_CODES.getOrDefault(specialty, specialty));
        if ("pharmacy".equals(edition) || "lab".equals(edition)) {
            repo.setJobEdition(jobId, edition); // a polyclinic is a clinic tenant; the job edition only knows clinic, pharmacy and lab
        }
        for (int i = 0; i < STEPS.size(); i++) {
            repo.insertStep(UUID.randomUUID(), jobId, STEPS.get(i), i + 1);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                worker.kick(jobId);
            }
        });
        return jobId;
    }

    @Transactional(readOnly = true)
    public Progress progress(UUID jobId) {
        String status = repo.findJob(jobId).map(ProvisioningModels.Job::status).orElse("unknown");
        return new Progress(status, repo.findNextIncompleteStep(jobId).map(ProvisioningModels.JobStep::stepName).orElse(null));
    }
}
