package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.ConfigBundle;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.nabd.hms.platform.provisioning.ProvisioningModels.Branch;
import static com.nabd.hms.platform.provisioning.ProvisioningModels.Job;
import static org.assertj.core.api.Assertions.assertThat;

/** Wave 4 QA-B: PLT-022 owner cancel of a stopped branch job: permissions, replay, races, tenant isolation, audit, rollback failure. */
@SuppressWarnings({"rawtypes", "unchecked"})
class AutoW4QaBOwnerBranchCancelApiTest extends ApiTestBase {

    @Autowired ProvisioningRepository repo;
    @Autowired ProvisioningStepRunner stepRunner;

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private record Owned(SeededOwner owner, SeededBrand brand, SeededTenant clinic, String token) {
    }

    private record Failed(UUID jobId, UUID branch) {
    }

    private static String tag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private Owned owned() {
        SeededOwner owner = seedOwner("owner-" + tag() + "@qab.test");
        SeededBrand brand = seedBrand(owner, "Brand " + tag());
        SeededTenant clinic = seedClinicInBrand(brand);
        ResponseEntity<Map> r = exchange("/v1/owners/workspaces/select", HttpMethod.POST,
                authedJsonBody(ownerLoginPendingToken(owner), Map.of("clinicId", clinic.id().toString())), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return new Owned(owner, brand, clinic, (String) r.getBody().get("accessToken"));
    }

    /** A branch job that finished create_tenant and seed_masters, then stopped on provision_whatsapp ('failed'). */
    private Failed failedJob(Owned o) {
        UUID jobId = UUID.randomUUID();
        Branch b = new Branch(o.clinic().id(), UUID.randomUUID(), UUID.randomUUID(), "Q" + tag().substring(0, 4), "1 Cancel Street", "Asia/Kolkata", ConfigBundle.SECTIONS);
        inTenantTx(o.clinic().id(), () -> {
            repo.insertBranchJob(jobId, b, o.clinic().slug() + "-q" + tag(), "QA Branch", "IN", o.owner().email(), "Test Owner", o.brand().name(), UUID.randomUUID());
            List<String> steps = List.of("create_tenant", "seed_masters", "provision_whatsapp");
            for (int i = 0; i < steps.size(); i++) repo.insertStep(UUID.randomUUID(), jobId, steps.get(i), i + 1);
        });
        stepRunner.run(repo.findJob(jobId).orElseThrow(), "create_tenant");
        Job job = repo.findJob(jobId).orElseThrow();
        stepRunner.run(job, "seed_masters");
        inTenantTx(o.clinic().id(), () -> {
            for (String st : List.of("create_tenant", "seed_masters")) {
                jdbc.update("UPDATE master.provisioning_job_steps SET status = 'done' WHERE job_id = ? AND step_name = ?", jobId, st);
            }
            jdbc.update("UPDATE master.provisioning_job_steps SET status = 'failed' WHERE job_id = ? AND step_name = 'provision_whatsapp'", jobId);
        });
        jdbc.update("UPDATE master.provisioning_jobs SET status = 'failed' WHERE id = ?", jobId);
        return new Failed(jobId, job.createdTenantId());
    }

    private ResponseEntity<Map> cancel(String token, Object jobId) {
        HttpEntity<?> e = token == null ? new HttpEntity<>(new HttpHeaders()) : authed(token);
        return exchange("/v1/owner/branches/jobs/" + jobId + "/cancel", HttpMethod.POST, e, Map.class);
    }

    private String status(UUID jobId) {
        return jdbc.queryForObject("SELECT status FROM master.provisioning_jobs WHERE id = ?", String.class, jobId);
    }

    private int tenants(UUID id) {
        return su.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, id);
    }

    private int audits(Owned o, UUID jobId) {
        return inTenantTx(o.clinic().id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'setup.branch_add_cancelled' AND entity_id = ?", Integer.class, o.clinic().id(), jobId));
    }

    // B02, B03, B04, B05
    @Test
    void onlyTheOwnerWithSetupEditMayCancel_andBadIdsAreNot500() {
        Owned o = owned();
        Failed f = failedJob(o);
        UUID src = o.clinic().id();
        SeededStaff manager = seedStaff(o.clinic(), seedRole(src, "Manager", false, fullGrant("setup")), "mgr-" + tag() + "@qab.test", "+9195" + (10000000 + (int) (Math.random() * 8999999)), false);
        ResponseEntity<Map> byManager = cancel(loginAndGetAccessToken(manager), f.jobId());
        assertThat(byManager.getStatusCode()).as("manager with setup:edit who is not the owner").isEqualTo(HttpStatus.FORBIDDEN);
        UUID viewerRole = seedRole(src, "Setup Viewer", false, new ModuleGrant("setup", true, false, false, false, false, false, false));
        SeededStaff viewer = seedStaff(o.clinic(), viewerRole, "sv-" + tag() + "@qab.test", "+9195" + (10000000 + (int) (Math.random() * 8999999)), false);
        assertThat(cancel(loginAndGetAccessToken(viewer), f.jobId()).getStatusCode()).as("no setup:edit").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(cancel(null, f.jobId()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(cancel(o.token(), UUID.randomUUID()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(cancel(o.token(), "not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(status(f.jobId())).isEqualTo("failed");
        assertThat(tenants(f.branch())).isOne();
        assertThat(audits(o, f.jobId())).isZero();
    }

    // B01, B06, B07, B10
    @Test
    void cancelRollsBackOnce_replayAndOtherStatesAre409_otherOwnerGets404_andRefusalsAreNotAudited() {
        Owned o = owned();
        Owned stranger = owned();
        Failed f = failedJob(o);
        assertThat(cancel(stranger.token(), f.jobId()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(f.jobId())).isEqualTo("failed");
        assertThat(audits(o, f.jobId()) + audits(stranger, f.jobId())).isZero();

        ResponseEntity<Map> r = cancel(o.token(), f.jobId());
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(status(f.jobId())).isEqualTo("rolled_back");
        assertThat(tenants(f.branch())).isZero();
        assertThat(audits(o, f.jobId())).isOne();
        // replay
        assertThat(cancel(o.token(), f.jobId()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(audits(o, f.jobId())).isOne();

        // a finished job
        Failed d = failedJob(o);
        jdbc.update("UPDATE master.provisioning_jobs SET status = 'done' WHERE id = ?", d.jobId());
        assertThat(cancel(o.token(), d.jobId()).getStatusCode()).as("a done job is no longer an open job").isIn(HttpStatus.CONFLICT, HttpStatus.NOT_FOUND);
        assertThat(tenants(d.branch())).isOne();
        assertThat(audits(o, d.jobId())).isZero();
    }

    // B08
    @Test
    void twoParallelCancelsRollBackOnce() throws Exception {
        Owned o = owned();
        Failed f = failedJob(o);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> jobs = new ArrayList<>();
            for (int i = 0; i < 2; i++) jobs.add(() -> cancel(o.token(), f.jobId()).getStatusCode().value());
            List<Integer> codes = new ArrayList<>();
            for (Future<Integer> fu : ex.invokeAll(jobs)) codes.add(fu.get());
            assertThat(codes).containsExactlyInAnyOrder(200, 409);
        } finally {
            ex.shutdownNow();
        }
        assertThat(audits(o, f.jobId())).isOne();
        assertThat(tenants(f.branch())).isZero();
    }

    // B09: the rollback itself fails. The job must not be left 'running' with the branch half undone and no way out.
    @Test
    void aRollbackThatFailsDoesNotStrandTheJobInRunning() {
        Owned o = owned();
        Failed f = failedJob(o);
        su.update("INSERT INTO lab_container_order (tenant_id, container_name, draw_sequence) VALUES (?, 'Blocker', 1)", f.branch()); // FK: blocks DELETE FROM tenants
        ResponseEntity<Map> r = cancel(o.token(), f.jobId());
        assertThat(r.getStatusCode().value()).as("the answer to the owner: %s", r.getBody()).isNotEqualTo(200);
        assertThat(status(f.jobId())).as("job status after a failed rollback").isIn("failed", "rolled_back");
        assertThat(audits(o, f.jobId())).as("no 'cancelled' audit for a cancel that did not complete").isZero();
    }
}
