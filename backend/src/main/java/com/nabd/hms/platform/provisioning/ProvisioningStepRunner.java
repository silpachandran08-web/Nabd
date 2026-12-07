package com.nabd.hms.platform.provisioning;

import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.CatalogueTemplates;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.WabaProvisioningGateway;
import com.nabd.hms.owner.OwnerService;
import com.nabd.hms.platform.tenant.TenantLifecycleService;
import com.nabd.hms.staff.StaffService;
import com.nabd.hms.staff.presets.RolePresets;
import com.nabd.hms.staff.dto.StaffInviteRequest;
import com.nabd.hms.staff.dto.StaffInviteResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.platform.provisioning.ProvisioningModels.Email;
import static com.nabd.hms.platform.provisioning.ProvisioningModels.Job;
import static com.nabd.hms.platform.provisioning.ProvisioningModels.StepResult;

/**
 * Executes exactly one provisioning step, in its own transaction, called through the Spring proxy
 * from {@link ProvisioningService} (never self-invoked — a self-call would silently skip @Transactional).
 * A step that fails rolls back everything it did this attempt — no half-created owner/brand/tenant
 * row survives a failed create_tenant step. {@link #undo} is the separate, job-level compensation
 * NB-259 adds on top: when a LATER step fails fatally, it undoes the effects of every step that had
 * already committed in an earlier, separate transaction.
 */
@Service
class ProvisioningStepRunner {

    private static final Logger log = LoggerFactory.getLogger(ProvisioningStepRunner.class);

    private static final String PHARMACY_PLAN = "pharmacy_basic";
    private static final String LAB_PLAN = "lab_basic"; // PHL-056

    private final DemoSeedService demoSeed;
    private final com.nabd.hms.common.TenantScope tenantScope;
    private final ProvisioningRepository repo;
    private final com.nabd.hms.pharmacy.api.PharmacyEdition pharmacyEdition;
    private final TenantContext tenantContext;
    private final WabaProvisioningGateway wabaGateway;
    private final CatalogueTemplates catalogueTemplates;
    private final ObjectMapper objectMapper;
    private final TenantLifecycleService lifecycleService;
    private final StaffService staffService;
    private final String frontendBaseUrl;
    private final OwnerService ownerService;
    private final com.nabd.hms.common.EventPublisher events;
    private final com.nabd.hms.organization.api.RegionRules regions;
    private final com.nabd.hms.organization.api.BranchSeriesSeeder branchSeries;
    private final com.nabd.hms.organization.api.CalendarProfiles calendarProfiles;
    private final com.nabd.hms.common.tenantkey.TenantKeyService tenantKeys;
    private final com.nabd.hms.common.ConfigBundle configBundle;
    // PLT-036: owners, roles, staff and departments are written by their owning modules
    private final com.nabd.hms.common.ProvisioningSeeds.Owners ownerSeeds;
    private final com.nabd.hms.common.ProvisioningSeeds.Iam iamSeeds;
    private final com.nabd.hms.common.ProvisioningSeeds.Departments departmentSeeds;
    private final com.nabd.hms.common.ProvisioningSeeds.Templates templateSeeds;

    ProvisioningStepRunner(com.nabd.hms.common.ConfigBundle configBundle, com.nabd.hms.common.tenantkey.TenantKeyService tenantKeys, ProvisioningRepository repo, TenantContext tenantContext,
                            WabaProvisioningGateway wabaGateway, ObjectMapper objectMapper,
                            TenantLifecycleService lifecycleService, StaffService staffService,
                            @Value("${app.frontend-base-url}") String frontendBaseUrl,
                            OwnerService ownerService, com.nabd.hms.common.EventPublisher events,
                            com.nabd.hms.organization.api.RegionRules regions, CatalogueTemplates catalogueTemplates,
                            com.nabd.hms.common.ProvisioningSeeds.Owners ownerSeeds, com.nabd.hms.common.ProvisioningSeeds.Iam iamSeeds,
                            com.nabd.hms.common.ProvisioningSeeds.Departments departmentSeeds,
                            com.nabd.hms.common.ProvisioningSeeds.Templates templateSeeds,
                            com.nabd.hms.pharmacy.api.PharmacyEdition pharmacyEdition,
                            com.nabd.hms.organization.api.BranchSeriesSeeder branchSeries, DemoSeedService demoSeed, com.nabd.hms.common.TenantScope tenantScope,
                            com.nabd.hms.organization.api.CalendarProfiles calendarProfiles) {
        this.calendarProfiles = calendarProfiles;
        this.demoSeed = demoSeed;
        this.tenantScope = tenantScope;
        this.branchSeries = branchSeries;
        this.ownerSeeds = ownerSeeds;
        this.iamSeeds = iamSeeds;
        this.departmentSeeds = departmentSeeds;
        this.templateSeeds = templateSeeds;
        this.pharmacyEdition = pharmacyEdition;
        this.tenantKeys = tenantKeys;
        this.configBundle = configBundle;
        this.catalogueTemplates = catalogueTemplates;
        this.events = events;
        this.regions = regions;
        this.repo = repo;
        this.tenantContext = tenantContext;
        this.wabaGateway = wabaGateway;
        this.objectMapper = objectMapper;
        this.lifecycleService = lifecycleService;
        this.staffService = staffService;
        this.frontendBaseUrl = frontendBaseUrl;
        this.ownerService = ownerService;
    }

    /** Returns both reveal-once invite tokens when this step is verify_invite_owner (StepResult.NONE otherwise, never persisted). */
    @Transactional
    StepResult run(Job job, String stepName) {
        return run(job, stepName, null);
    }

    /** PLT-022: what copy_config of an add-branch job will write; null for every other step. Not transactional on purpose:
     * the export opens its own transaction bound to the source clinic, so it must run before {@link #run} binds the new one. */
    com.nabd.hms.common.ConfigBundle.Bundle bundleFor(Job job, String stepName) {
        return job.isBranch() && "copy_config".equals(stepName)
                ? configBundle.export(job.branch().sourceTenantId(), job.branch().copySections()) : null;
    }

    /** PLT-022: bundle is the source clinic's configuration for copy_config (read by the caller before this transaction), else null. */
    @Transactional
    StepResult run(Job job, String stepName, com.nabd.hms.common.ConfigBundle.Bundle bundle) {
        // PLT-058: the effect and its idempotency key commit together, so a retry after a crash never redoes the effect.
        if (repo.effectCommitted(job.id(), stepName)) {
            log.info("provisioning job {} step {} effect already committed; marking done without re-running", job.id(), stepName); // log-phi-ok: workflow step name
            return StepResult.NONE;
        }
        StepResult result = execute(job, stepName, bundle);
        repo.recordEffect(job.id(), stepName);
        return result;
    }

    /** PLT-062: runs one step for a command from the Control Plane. The caller (CellProvisioningCommands) holds the idempotency
     * record in the same transaction, so this skips the job-step bookkeeping of {@link #run}, which needs a master.provisioning_jobs row. */
    @Transactional
    StepResult command(Job job, String stepName, com.nabd.hms.common.ConfigBundle.Bundle bundle) {
        return execute(job, stepName, bundle);
    }

    /** What create_tenant made; the in-process saga keeps these on its job row, the cell command keeps them in its command log. */
    record Created(UUID tenantId, UUID ownerId, UUID brandId, boolean ownerNew, boolean brandNew) {
    }

    private StepResult execute(Job job, String stepName, com.nabd.hms.common.ConfigBundle.Bundle bundle) {
        return switch (stepName) {
            case "copy_config" -> {
                if (job.createdTenantId() == null || bundle == null) {
                    throw new IllegalStateException("copy_config needs the new clinic and the source clinic's configuration");
                }
                configBundle.apply(job.createdTenantId(), bundle); // binds this transaction to the new clinic
                yield StepResult.NONE;
            }
            case "create_tenant" -> {
                createTenant(job);
                yield StepResult.NONE;
            }
            case "seed_presets" -> { // PLT-062: the cell command name of seed_masters
                seedMasters(job);
                yield StepResult.NONE;
            }
            case "invite_owner" -> inviteOwner(job); // PLT-062: the cell command name of verify_invite_owner
            case "migrate_schema" -> {
                // No-op by design: tenancy here is shared-schema + RLS (app.tenant_id), not
                // schema-per-tenant, so there is no per-tenant schema to migrate — the global
                // Flyway migration already applied at boot covers every tenant, this one included.
                yield StepResult.NONE;
            }
            case "seed_masters" -> {
                seedMasters(job);
                yield StepResult.NONE;
            }
            case "provision_whatsapp" -> {
                wabaGateway.provisionNumber(job.tenantSlug());
                catalogueTemplates.instantiateDefaults(job.createdTenantId(), job.region()); // COM-012: queued; submitted in the background
                yield StepResult.NONE;
            }
            case "verify_invite_owner" -> inviteOwner(job);
            case "seed_demo" -> {
                seedDemo(job);
                yield StepResult.NONE;
            }
            case "go_live" -> {
                goLive(job);
                yield StepResult.NONE;
            }
            default -> throw new IllegalStateException("unknown provisioning step " + stepName);
        };
    }

    /** Compensates a step that already committed 'done' in an earlier transaction. Called in reverse step order. */
    @Transactional
    void undo(Job job, String stepName) {
        switch (stepName) {
            case "copy_config" -> {
                if (job.createdTenantId() != null) {
                    configBundle.remove(job.createdTenantId());
                }
            }
            case "seed_masters" -> undoSeedMasters(job);
            case "create_tenant" -> undoCreateTenant(job);
            case "verify_invite_owner" -> undoInviteOwner(job);
            case "migrate_schema" -> {
                // nothing persisted by run() for this step — see the comment there
            }
            case "provision_whatsapp" -> {
                if (job.createdTenantId() != null) {
                    catalogueTemplates.removeInstantiated(job.createdTenantId()); // COM-012: queued catalogue rows reference the tenant
                }
            }
            case "seed_demo" -> {
                if (job.createdTenantId() != null) {
                    tenantScope.run(job.createdTenantId(), () -> demoSeed.delete(job.createdTenantId()));
                }
            }
            case "go_live" -> {
                // go_live is structurally the last step — nothing can fail after it to trigger an
                // undo of it, and its own transition() call already self-rolls-back on failure like
                // every other step. tenant_lifecycle_events also cascades on tenant deletion (V11),
                // so undoCreateTenant deleting the tenant can never hit an FK violation from this.
            }
            default -> throw new IllegalStateException("unknown provisioning step " + stepName);
        }
    }

    private void undoSeedMasters(Job job) {
        UUID tenantId = job.createdTenantId();
        if (tenantId == null) {
            return;
        }
        tenantContext.set(tenantId);
        repo.deleteSubscription(tenantId); // PHL-032, PHL-056: the pharmacy or lab plan subscription (no-op for a clinic); before the tenant row (FK)
        iamSeeds.deleteSeededRoles(tenantId);
        templateSeeds.deleteAll(tenantId); // before undoCreateTenant deletes the tenant row (FK)
        departmentSeeds.deleteAll(tenantId); // before undoCreateTenant deletes the tenant row (FK)
        calendarProfiles.deleteFor(tenantId); // ADM-029: the calendar profile, before the tenant row (FK)
        branchSeries.remove(tenantId); // PLT-025: the branch's invoice series, before the tenant row (FK)
    }

    private void undoInviteOwner(Job job) {
        UUID tenantId = job.createdTenantId();
        if (tenantId == null) {
            return;
        }
        tenantContext.set(tenantId);
        iamSeeds.deleteStaff(tenantId);
    }

    /** Reverse FK order of createTenant: tenant (child of brand) before brand (child of owner) before owner. */
    private void undoCreateTenant(Job job) {
        // Clear the job's own FKs first — provisioning_jobs.created_*_id references these rows,
        // so they can't be deleted while this job still points at them.
        repo.setJobCreatedRefs(job.id(), null, null, null);
        if (job.createdTenantId() != null) {
            repo.deleteTenant(job.createdTenantId());
        }
        if (job.brandNewlyCreated() && job.createdBrandId() != null) {
            repo.deleteBrand(job.createdBrandId());
        }
        if (job.ownerNewlyCreated() && job.createdOwnerId() != null) {
            ownerSeeds.delete(job.createdOwnerId());
        }
        log.info("provisioning job {} rolled back create_tenant (tenant {}, owner-newly-created={}, brand-newly-created={})",
                job.id(), job.createdTenantId(), job.ownerNewlyCreated(), job.brandNewlyCreated());
    }

    Created createTenant(Job job) {
        Optional<UUID> existingOwner = repo.findOwnerByEmail(job.ownerEmail());
        boolean ownerIsNew = existingOwner.isEmpty();
        UUID ownerId = existingOwner.orElseGet(() -> ownerSeeds.create(job.ownerName(), job.ownerEmail()));

        // NB-002's region lock is irreversible and owner-wide: an owner's first clinic sets the
        // region, every clinic after that must match. A brand-new owner has no prior region to
        // conflict with. This must fail before anything is inserted, not after — see FatalProvisioningException.
        if (!ownerIsNew) {
            repo.findAnyRegionForOwner(ownerId).ifPresent(existingRegion -> {
                if (!existingRegion.equals(job.region())) {
                    throw new FatalProvisioningException("Owner already has a clinic in region " + existingRegion +
                            "; cannot provision a new clinic in region " + job.region() + " for the same owner.");
                }
            });
        }

        Optional<UUID> existingBrand = repo.findBrandByOwnerAndName(ownerId, job.brandName());
        boolean brandIsNew = existingBrand.isEmpty();
        UUID brandId = existingBrand.orElseGet(() -> repo.insertBrand(ownerId, job.brandName()));

        UUID tenantId = job.isBranch() ? repo.insertBranchTenant(job.branch(), job.tenantSlug(), job.tenantName(), brandId)
                : repo.insertTenant(job.createdTenantId() == null ? UUID.randomUUID() : job.createdTenantId(), // PLT-062: the Control Plane chose the id
                        job.tenantSlug(), job.tenantName(), job.region(), brandId);
        if (job.pharmacy() || job.lab()) repo.setFacilityType(tenantId, job.edition()); // PHL-032, PHL-056 (never true for an add-branch job)
        repo.setJobCreatedRefs(job.id(), tenantId, ownerId, brandId);
        repo.setJobCreationFlags(job.id(), ownerIsNew, brandIsNew);
        tenantKeys.provision(tenantId, job.region()); // PLT-045: the tenant's DEK exists before any patient row can be written
        log.info("provisioning job {} created tenant {} (owner {}, brand {})", job.id(), tenantId, ownerId, brandId);
        return new Created(tenantId, ownerId, brandId, ownerIsNew, brandIsNew);
    }

    /** PLT-016: seeds the preset role bundles from the iam preset catalogue (RolePresets). */
    private void seedMasters(Job job) {
        UUID tenantId = job.createdTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("seed_masters ran before create_tenant recorded a tenant id");
        }
        // roles is RLS-protected — app.tenant_id must be set before ANY query against it, including
        // the idempotency check below, or the bare tenant_isolation policy cast ('' ::uuid) throws.
        tenantContext.set(tenantId);
        if (repo.hasBuiltInRole(tenantId)) {
            return; // retry after a later step failed — already seeded (all presets in this one transaction), nothing to redo
        }
        for (RolePresets.Preset p : RolePresets.forEdition(job.pharmacy() || job.lab() ? job.edition() : "clinic")) {
            iamSeeds.insertPresetRole(tenantId, p.name(), p.builtIn(), writeGrantsJson(p.grants()), p.code(), RolePresets.VERSION);
        }
        departmentSeeds.seedDefault(tenantId);
        if (job.isBranch()) branchSeries.seed(tenantId, job.branch().code()); // PLT-025: BLR2-26-27-00001 for this branch only
        templateSeeds.seedStarters(tenantId); // CLN-044: one empty clinic starter per specialty profile
        calendarProfiles.seedDefaults(tenantId, job.region()); // ADM-029: the region's weekend, Friday break and Hijri display
        if (job.pharmacy()) { // PHL-032: the pharmacy edition keeps stock in-house from day one and sells on the pharmacy plan
            pharmacyEdition.startInHouse(tenantId);
            repo.subscribeToPlan(tenantId, PHARMACY_PLAN, regions.region(job.region()).currency());
        }
        if (job.lab()) { // PHL-056: the lab edition sells on the lab plan (lab and billing modules); the catalogue is loaded in the wizard
            repo.subscribeToPlan(tenantId, LAB_PLAN, regions.region(job.region()).currency());
        }
    }

    /** NB-353: reuses StaffService's existing invite/accept machinery instead of inventing a second
     * temp-PIN mechanism — same "raw token relayed to the caller, only its hash persisted" shape
     * regular staff invites already use (see StaffInviteResponse's doc comment). NB-354 additionally
     * invites the owner's top-level account (separate from this per-tenant staff row) whenever they
     * don't have a PIN yet — OwnerService.invite() itself skips this for an owner who's already
     * activated (e.g. provisioning a second clinic for the same person). */
    private StepResult inviteOwner(Job job) {
        UUID tenantId = job.createdTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("verify_invite_owner ran before create_tenant recorded a tenant id");
        }
        tenantContext.set(tenantId);
        String ownerAccountInviteToken = ownerService.invite(job.createdOwnerId()).orElse(null);
        List<Email> emails = new ArrayList<>(); // OPS-012: sent by ProvisioningService after this transaction commits
        if (ownerAccountInviteToken != null) {
            String accountLink = frontendBaseUrl + "/owner/accept-invite/" + ownerAccountInviteToken;
            emails.add(new Email(job.ownerEmail(), "Set up your Nabd owner account",
                    "Hi " + job.ownerName() + ",\n\n" +
                            "Set a PIN for your Nabd owner account — this is separate from any one clinic's " +
                            "login and lets you switch between every clinic you own from one place, as you " +
                            "add more.\n\n" +
                            "Set your PIN here (link expires in 72 hours):\n" + accountLink + "\n\n" +
                            "If you weren't expecting this, you can ignore this email.", "owner account invite"));
        }

        if (repo.hasOwnerStaff(tenantId)) {
            // retry after a later step failed — this clinic's own staff invite already went out and
            // was already revealed once, but the owner-account invite above still needed evaluating
            // (a second clinic for an already-activated owner correctly sends nothing at all).
            // OPS-012: a resend after a failed SMTP send re-issues the still-pending staff invite (a retry never reveals the old token)
            String renewed = staffService.renewPendingInvite(tenantId, job.ownerEmail()).orElse(null);
            if (renewed != null) {
                emails.add(new Email(job.ownerEmail(), "You're invited to " + job.tenantName() + " on Nabd",
                        "Hi " + job.ownerName() + ",\n\n" +
                                "Your clinic \"" + job.tenantName() + "\" is ready on Nabd.\n\n" +
                                "Set your PIN and sign in here (link expires in 72 hours):\n" + frontendBaseUrl + "/accept-invite/" + renewed + "\n\n" +
                                "If you weren't expecting this, you can ignore this email.", "owner invite"));
            }
            return new StepResult(renewed, ownerAccountInviteToken, emails);
        }
        UUID roleId = repo.findBuiltInRoleId(tenantId)
                .orElseThrow(() -> new IllegalStateException("verify_invite_owner ran before seed_masters created the Owner role"));
        StaffInviteResponse invite = staffService.invite(tenantId, null,
                new StaffInviteRequest(job.ownerEmail(), job.ownerName(), job.ownerMobile(), roleId, "all_clinic_patients", null));
        String link = frontendBaseUrl + "/accept-invite/" + invite.inviteToken();
        emails.add(new Email(job.ownerEmail(), "You're invited to " + job.tenantName() + " on Nabd",
                "Hi " + job.ownerName() + ",\n\n" +
                        "Your clinic \"" + job.tenantName() + "\" is ready on Nabd.\n\n" +
                        "Set your PIN and sign in here (link expires in 72 hours):\n" + link + "\n\n" +
                        "If you weren't expecting this, you can ignore this email.", "owner invite"));
        // Still returned even though the email may deliver it too — same
        // reveal-once value shown as a manual-relay fallback if the email never arrives (unconfigured
        // SMTP, spam filter, wrong address typed at provisioning time).
        return new StepResult(invite.inviteToken(), ownerAccountInviteToken, emails);
    }

    /** ADM-003: 120 synthetic patients, 3 doctors and a running queue, so the owner lands in a working clinic. A retry adds nothing. */
    private void seedDemo(Job job) {
        if (job.createdTenantId() == null) {
            throw new IllegalStateException("seed_demo ran before create_tenant recorded a tenant id");
        }
        tenantScope.run(job.createdTenantId(), () -> demoSeed.seed(job.createdTenantId(), regions.region(job.region()), job.demoSpecialty()));
    }

    private void goLive(Job job) {
        UUID tenantId = job.createdTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("go_live ran before create_tenant recorded a tenant id");
        }
        lifecycleService.transition(tenantId, "trialing", job.requestedBy(), "provisioning completed", null);
        // OPS-061: the region is now immutable; the control plane records the tenant's cell routing from this
        events.publish(tenantId, com.nabd.hms.common.DomainEventType.TENANT_REGION_PINNED, tenantId,
                java.util.Map.of("regionCode", job.region(), "cell", regions.region(job.region()).cell()));
        if (job.isTrial()) { // ADM-003: ids and codes only, no mobile or clinic name
            events.publish(tenantId, com.nabd.hms.common.DomainEventType.PROVISIONING_JOB_COMPLETED, job.id(), java.util.Map.of(
                    "tenantId", tenantId, "jobId", job.id(), "region", job.region(), "origin", job.origin()));
            events.publish(tenantId, com.nabd.hms.common.DomainEventType.PROVISIONING_TRIAL_STARTED, job.trialSignupId(), java.util.Map.of(
                    "tenantId", tenantId, "signupId", job.trialSignupId(), "jobId", job.id(), "market", job.region(), "specialty", job.demoSpecialty()));
        }
        if (job.isBranch()) { // PLT-022: subscriptions and the template gateway learn about the new branch
            events.publish(tenantId, com.nabd.hms.common.DomainEventType.ORGANIZATION_BRANCH_CREATED, tenantId, java.util.Map.of(
                    "ownerId", job.createdOwnerId(), "brandId", job.createdBrandId(), "sourceTenantId", job.branch().sourceTenantId()));
        }
    }

    private String writeGrantsJson(List<ModuleGrant> grants) {
        try {
            return objectMapper.writeValueAsString(grants);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize role grants", e);
        }
    }
}
