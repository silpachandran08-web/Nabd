package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EmailSender;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.PhoneNumbers;
import com.nabd.hms.organization.api.RegionRules;
import com.nabd.hms.platform.PlatformAudit;
import com.nabd.hms.platform.provisioning.ProvisioningModels.Branch;
import com.nabd.hms.platform.provisioning.ProvisioningModels.Email;
import com.nabd.hms.platform.provisioning.ProvisioningModels.Job;
import com.nabd.hms.platform.provisioning.ProvisioningModels.StepResult;
import com.nabd.hms.platform.tenant.TenantLifecycleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * PLT-062: the commands the Control Plane's provisioning saga sends this regional cell. The saga itself (order, retry,
 * compensation, the job timeline) lives in the Control Plane; here each command runs the same step code as the in-process
 * provisioning saga ({@link ProvisioningStepRunner}), exactly once per Idempotency-Key.
 * <p>
 * Exactly once: the key is claimed in master.provisioning_command_log, the effect runs and the answer is stored, all in one
 * transaction. A repeat of a command that completed (the response was lost, the saga retried) is answered from the stored
 * row: nothing runs again, so there is never a second tenant. A command that fails stores nothing and can be retried.
 * The tenant row is created in this cell only, and only when the region's cell is this one (app.cell).
 */
@Service
@org.springframework.transaction.annotation.Transactional // the repository calls are inside the claim's transaction (TenancyRulesTest)
class CellProvisioningCommands {

    private static final Logger log = LoggerFactory.getLogger(CellProvisioningCommands.class);

    /** Saga step names, as the Control Plane sends them, and the in-process runner step each one reuses. */
    private static final Map<String, String> UNDO_AS = Map.of("create_tenant", "create_tenant", "seed_presets", "seed_masters",
            "invite_owner", "verify_invite_owner", "copy_config", "copy_config", "go_live", "go_live");
    private static final Set<String> STEPS = Set.of("seed_presets", "invite_owner", "copy_config", "go_live");
    /** Moves that need two different approvers: the operator console's suspend and offboard (PLT-062 AC4). */
    private static final Set<String> NEEDS_TWO_APPROVERS = Set.of("suspended", "offboarding", "offboarded");

    /** What a command answers (stored and replayed as is), what it leaves for later steps, and the mail to send after it commits. */
    private record Outcome(Map<String, Object> result, Map<String, Object> state, List<Email> emails) {
    }

    /** replayed: the stored answer of an earlier completed command with this key. */
    record Reply(Map<String, Object> result, boolean replayed) {
    }

    private final CellCommandLog commands;
    private final ProvisioningStepRunner runner;
    private final ProvisioningRepository repo;
    private final TenantLifecycleService lifecycle;
    private final EventPublisher events;
    private final RegionRules regions;
    private final PlatformAudit audit;
    private final EmailSender emailSender;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final TransactionTemplate isolated;
    private final String cell;

    CellProvisioningCommands(CellCommandLog commands, ProvisioningStepRunner runner, ProvisioningRepository repo, TenantLifecycleService lifecycle,
                             EventPublisher events, RegionRules regions, PlatformAudit audit, EmailSender emailSender, JdbcTemplate jdbc,
                             ObjectMapper json, PlatformTransactionManager txManager, @Value("${app.cell:}") String cell) {
        this.commands = commands;
        this.runner = runner;
        this.repo = repo;
        this.lifecycle = lifecycle;
        this.events = events;
        this.regions = regions;
        this.audit = audit;
        this.emailSender = emailSender;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
        this.isolated = new TransactionTemplate(txManager);
        this.isolated.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.cell = cell == null ? "" : cell.trim();
    }

    // ---- create_tenant ----

    Reply createTenant(UUID key, InternalTenantCommandController.CreateTenantRequest req) {
        return claimed(key, "create_tenant", req.tenantId(), req, () -> {
            String region = req.region();
            String regionCell = regionCell(region);
            if (!cell.isEmpty() && !cell.equals(regionCell)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "WRONG_CELL", "Wrong cell",
                        "Region " + region + " is served by cell " + regionCell + ", not this cell.");
            }
            try {
                ZoneId.of(req.timezone());
            } catch (DateTimeException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "timezone is not a valid IANA time zone.");
            }
            if (req.planCode() != null && !req.planCode().isBlank() && !planExists(req.planCode())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "UNKNOWN_PLAN", "Unknown plan", "No plan has that code.");
            }
            if (tenantExists(req.tenantId())) {
                throw new ApiException(HttpStatus.CONFLICT, "TENANT_EXISTS", "Tenant exists", "This tenant id already exists in this cell.");
            }
            if (repo.slugTaken(req.slug().toLowerCase())) {
                throw new ApiException(HttpStatus.CONFLICT, "SLUG_TAKEN", "Slug taken", "That slug is already in use.");
            }
            Job job = job(req, null, null);
            ProvisioningStepRunner.Created created;
            try {
                created = runner.createTenant(job);
            } catch (FatalProvisioningException e) { // the owner's region lock: this owner's clinics are all in one region
                throw new ApiException(HttpStatus.CONFLICT, "REGION_PINNED", "Region pinned", e.getMessage());
            }
            if (req.branch() == null) {
                repo.setTimezone(created.tenantId(), req.timezone());
            }
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("request", json.convertValue(req, Map.class));
            state.put("ownerId", created.ownerId().toString());
            state.put("brandId", created.brandId().toString());
            state.put("ownerNew", created.ownerNew());
            state.put("brandNew", created.brandNew());
            // no tenant_id on the audit row: it would reference the tenant row that a compensation deletes
            audit.record(null, null, null, "platform_tenant.cell_created", "tenant", created.tenantId(),
                    Map.of("region", region, "cell", regionCell, "slug", req.slug().toLowerCase()));
            return new Outcome(Map.of("tenantId", created.tenantId().toString()), state, List.of());
        });
    }

    // ---- the other saga steps ----

    Reply step(UUID key, UUID tenantId, String step) {
        if (!STEPS.contains(step)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_STEP", "Unknown step", "Step must be one of " + new java.util.TreeSet<>(STEPS) + ".");
        }
        return claimed(key, step, tenantId, Map.of("step", step), () -> {
            CellCommandLog.Entry created = commands.liveCreate(tenantId)
                    .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "STEP_OUT_OF_ORDER", "Step out of order", "create_tenant has not completed for this clinic in this cell."));
            Job job = jobOf(created, tenantId);
            List<Email> emails = List.of();
            switch (step) {
                case "seed_presets" -> {
                    runner.command(job, "seed_presets", null);
                    String plan = requestOf(created).planCode();
                    if (plan != null && !plan.isBlank()) {
                        repo.subscribeToPlan(tenantId, plan, regions.region(job.region()).currency());
                    }
                }
                case "invite_owner" -> {
                    StepResult r = runner.command(job, "invite_owner", null);
                    emails = r.emails(); // the invite tokens stay in the mail: they are reveal-once secrets and never go to the Control Plane
                }
                case "copy_config" -> {
                    if (!job.isBranch()) {
                        throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "NOT_A_BRANCH", "Not a branch", "copy_config applies to a branch clinic only.");
                    }
                    // the export binds its transaction to the SOURCE clinic, so it runs in its own transaction before this one binds the new clinic (see bundleFor)
                    var bundle = isolated.execute(st -> runner.bundleFor(job, "copy_config"));
                    runner.command(job, "copy_config", bundle);
                }
                default -> { // go_live
                    runner.command(job, "go_live", null);
                    List<String> steps = new ArrayList<>(commands.completedSteps(tenantId));
                    steps.add("go_live");
                    events.publish(tenantId, DomainEventType.TENANT_PROVISIONED, tenantId,
                            Map.of("cell", regionCell(job.region()), "steps", steps));
                }
            }
            return new Outcome(Map.of("tenantId", tenantId.toString(), "step", step, "status", "done"), Map.of(), emails);
        });
    }

    // ---- compensations ----

    /** Undoes one completed step, the reverse of {@link #step} / {@link #createTenant}. A clinic that is not here (already undone) is not an error. */
    Reply compensate(UUID key, UUID tenantId, String step) {
        String undoAs = UNDO_AS.get(step);
        if (undoAs == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_STEP", "Unknown step", "Step must be one of " + new java.util.TreeSet<>(UNDO_AS.keySet()) + ".");
        }
        return claimed(key, "compensate", tenantId, Map.of("step", step), () -> {
            var created = commands.liveCreate(tenantId);
            String status = "nothing_to_undo";
            if (created.isPresent()) {
                if (commands.completedSteps(tenantId).contains("go_live")) {
                    // no step of a live clinic is undone (D1: undoing invite_owner or seed_presets would delete its owner and roles). It has audit and outbox rows that pin its tenant row (and sessions may exist): it is not undone by the saga but offboarded by a lifecycle move
                    throw new ApiException(HttpStatus.CONFLICT, "TENANT_LIVE", "Clinic is live", "A clinic that went live cannot be undone by the provisioning saga; offboard it instead.");
                }
                runner.undo(jobOf(created.get(), tenantId), undoAs);
                if ("create_tenant".equals(step)) {
                    commands.markCreateCompensated(tenantId);
                }
                status = "compensated";
            }
            audit.record(null, null, null, "platform_tenant.cell_compensated", "tenant", tenantId, Map.of("step", step, "status", status));
            return new Outcome(Map.of("tenantId", tenantId.toString(), "step", step, "status", status), Map.of(), List.of());
        });
    }

    // ---- lifecycle ----

    Reply lifecycle(UUID key, UUID tenantId, InternalTenantCommandController.LifecycleRequest req) {
        return claimed(key, "lifecycle", tenantId, req, () -> {
            Set<String> approvers = new LinkedHashSet<>();
            if (req.approvedBy() != null) {
                req.approvedBy().stream().filter(a -> a != null && !a.isBlank()).forEach(approvers::add);
            }
            if (NEEDS_TWO_APPROVERS.contains(req.to()) && approvers.size() < 2) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "APPROVAL_REQUIRED", "Second approval required",
                        "Moving a clinic to " + req.to() + " needs two different approvers.");
            }
            // changedBy is null: the operators live in the Control Plane, not in this cell. Sessions are revoked and the owners told by transition (PLT-007).
            lifecycle.transition(tenantId, req.to(), null, req.reason(), null);
            audit.record(tenantId, null, null, "platform_tenant.lifecycle_approved", "tenant", tenantId, Map.of("to", req.to(), "approvedBy", List.copyOf(approvers)));
            return new Outcome(Map.of("tenantId", tenantId.toString(), "status", req.to()), Map.of(), List.of());
        });
    }

    // ---- idempotency ----

    private Reply claimed(UUID key, String step, UUID tenantId, Object request, Supplier<Outcome> effect) {
        String hash = hash(step, tenantId, request);
        List<Email> emails = new ArrayList<>();
        Reply reply = tx.execute(status -> {
            if (!commands.claim(key, step, tenantId, hash)) {
                CellCommandLog.Entry earlier = commands.find(key).orElseThrow();
                if (!earlier.requestHash().equals(hash)) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key reused",
                            "This Idempotency-Key was already used with a different request.");
                }
                return new Reply(earlier.result(), true);
            }
            Outcome o = effect.get();
            commands.complete(key, o.state(), o.result());
            emails.addAll(o.emails());
            return new Reply(o.result(), false);
        });
        for (Email e : emails) { // after the commit, as in the in-process saga: a slow mail server never holds the transaction
            try {
                emailSender.send(e.to(), e.subject(), e.body());
            } catch (Exception ex) {
                log.warn("{} email failed to send for clinic {}", e.what(), tenantId, ex); // log-phi-ok: no address logged
            }
        }
        return reply;
    }

    private String hash(String step, UUID tenantId, Object request) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest((step + "\n" + tenantId + "\n" + json.writeValueAsString(request)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- the synthetic job: the in-process runner works on a Job, a cell command has none, so one is rebuilt from the create request ----

    private InternalTenantCommandController.CreateTenantRequest requestOf(CellCommandLog.Entry created) {
        return json.convertValue(created.state().get("request"), InternalTenantCommandController.CreateTenantRequest.class);
    }

    private Job jobOf(CellCommandLog.Entry created, UUID tenantId) {
        Map<String, Object> s = created.state();
        return job(requestOf(created), UUID.fromString((String) s.get("ownerId")), UUID.fromString((String) s.get("brandId")),
                Boolean.TRUE.equals(s.get("ownerNew")), Boolean.TRUE.equals(s.get("brandNew")));
    }

    private Job job(InternalTenantCommandController.CreateTenantRequest req, UUID ownerId, UUID brandId) {
        return job(req, ownerId, brandId, false, false);
    }

    private Job job(InternalTenantCommandController.CreateTenantRequest req, UUID ownerId, UUID brandId, boolean ownerNew, boolean brandNew) {
        InternalTenantCommandController.OwnerContact o = req.ownerContact();
        String brandName = req.brandName() == null || req.brandName().isBlank() ? req.name() : req.brandName();
        Branch branch = null;
        String region = req.region();
        if (req.branch() != null) {
            InternalTenantCommandController.BranchSpec b = req.branch();
            Map<String, Object> source = jdbc.queryForList("SELECT t.region_code, br.name AS brand_name, ow.email AS owner_email FROM tenants t " +
                    "JOIN brands br ON br.id = t.brand_id JOIN owners ow ON ow.id = br.owner_id WHERE t.id = ?", b.sourceTenantId()).stream().findFirst()
                    .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "SOURCE_TENANT_NOT_HERE", "Source clinic not in this cell",
                            "A branch is created in the same cell as its source clinic."));
            if (!region.equals(String.valueOf(source.get("region_code")))) { // a brand's clinics all live in the brand's region (PLT-062 AC7)
                throw new ApiException(HttpStatus.CONFLICT, "REGION_PINNED", "Region pinned", "A branch must be in its brand's region, " + source.get("region_code") + ".");
            }
            if (!o.email().equalsIgnoreCase(String.valueOf(source.get("owner_email")))) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "OWNER_MISMATCH", "Owner mismatch", "The branch owner must be the owner of the source clinic's brand.");
            }
            brandName = String.valueOf(source.get("brand_name"));
            branch = new Branch(b.sourceTenantId(), null, req.tenantId(), b.code(), b.address(), req.timezone(),
                    b.copySections() == null ? List.of() : b.copySections());
        }
        String edition = req.edition() == null ? "clinic" : req.edition();
        return new Job(req.tenantId(), null, req.slug().toLowerCase(), req.name(), region, o.email().toLowerCase(), o.name(),
                PhoneNumbers.require(o.mobile(), region, "ownerContact.mobile"), brandName, "running", "self_serve", req.tenantId(), ownerId, brandId,
                ownerNew, brandNew, null, null, branch, edition);
    }

    private String regionCell(String region) {
        try {
            return regions.region(region).cell();
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", "Unknown region " + region + ".");
        }
    }

    private boolean tenantExists(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM tenants WHERE id = ?)", Boolean.class, tenantId));
    }

    private boolean planExists(String code) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM master.plans WHERE code = ?)", Boolean.class, code));
    }
}
