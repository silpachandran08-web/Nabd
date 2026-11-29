package com.nabd.control;

import com.nabd.control.provisioning.CellClient.CellException;
import com.nabd.control.provisioning.ProvisioningSaga;
import com.nabd.control.provisioning.ProvisioningSaga.JobView;
import com.nabd.control.provisioning.ProvisioningSaga.Request;
import com.nabd.control.Plt062ProvisioningSagaTest.FakeCell;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PLT-062 QA (independent): the saga when a cell call's outcome is unknown (the response was lost on every send). */
class Plt062QaSagaTest extends ControlPlaneTestBase {

    /** A cell that does the work but loses the answer {@code drops} times, and, like Core, answers 409 TENANT_EXISTS to a NEW key for an existing clinic. */
    static class LossyCell extends FakeCell {
        final String lossyStep;
        int drops;

        LossyCell(String lossyStep, int drops) {
            this.lossyStep = lossyStep;
            this.drops = drops;
        }

        private void lose(String label) {
            if (label.equals(lossyStep) && drops-- > 0) throw new CellException(0, "CELL_UNREACHABLE", "connection reset", true);
        }

        @Override
        public Map<String, Object> createTenant(String cell, UUID key, Map<String, Object> body) {
            UUID id = UUID.fromString((String) body.get("tenantId"));
            if (tenants.contains(id) && !byKey.containsKey(key)) throw new CellException(409, "TENANT_EXISTS", "exists", false);
            Map<String, Object> out = super.createTenant(cell, key, body);
            lose("create_tenant");
            return out;
        }

        @Override
        public Map<String, Object> step(String cell, UUID key, UUID tenantId, String step) {
            Map<String, Object> out = super.step(cell, key, tenantId, step);
            lose(step);
            return out;
        }
    }

    @Autowired ObjectMapper json;
    UUID operator;

    @BeforeAll
    void operator() {
        operator = UUID.randomUUID();
        superuser().update("INSERT INTO master.operators (id, name, email, role) VALUES (?, 'Op', ?, 'super_admin')", operator, "op-" + operator + "@nabd.test");
    }

    private Request clinic() {
        String slug = "q" + UUID.randomUUID().toString().substring(0, 8);
        return new Request(operator, slug, "Clinic " + slug, "IN", "Asha Owner", slug + "@owner.test", "+919800000001", "Asia/Kolkata", "starter",
                "Brand " + slug, "clinic", null, null, null, null);
    }

    @Test
    void oneLostResponseIsAbsorbedByTheSameKeyResend() {
        LossyCell in = new LossyCell("create_tenant", 1);
        ProvisioningSaga saga = new ProvisioningSaga(jdbc, json, in);
        JobView v = saga.run(saga.submit(clinic()));
        assertEquals("done", v.status());
        assertEquals(1, in.tenants.size());
    }

    /** D2: create_tenant executed in the cell but every send lost its answer: the saga fails the job without undoing create_tenant (it is not "completed"), and retry() uses a new key, so the cell says TENANT_EXISTS for ever. */
    @Disabled("QA defect D2: a step whose outcome is unknown (retries exhausted) is not compensated, and retry cannot recover (TENANT_EXISTS)")
    @Test
    void aCreateWhoseAnswerWasLostEveryTimeIsRecoverableByRetry() {
        LossyCell in = new LossyCell("create_tenant", 3);
        ProvisioningSaga saga = new ProvisioningSaga(jdbc, json, in);
        UUID job = saga.submit(clinic());
        JobView failed = saga.run(job);
        assertEquals("failed", failed.status());
        assertEquals("done", saga.retry(job).status());
        assertEquals(1, in.tenants.size());
    }

    /** D1 at the saga: go_live ran in the cell, the answer was lost 3 times, the saga undoes invite_owner and seed_presets of a clinic that is live. */
    @Disabled("QA defect D1: unknown outcome of go_live leads to compensation of invite_owner/seed_presets on a possibly live clinic")
    @Test
    void aGoLiveWhoseAnswerWasLostIsNeverFollowedByUndoOfEarlierStepsOnTheLiveClinic() {
        LossyCell in = new LossyCell("go_live", 3);
        ProvisioningSaga saga = new ProvisioningSaga(jdbc, json, in);
        JobView v = saga.run(saga.submit(clinic()));
        assertEquals("failed", v.status());
        assertFalse(in.calls.stream().anyMatch(c -> c.startsWith("undo_")), "calls: " + in.calls);
        assertTrue(List.of("create_tenant", "seed_presets", "invite_owner", "go_live").containsAll(in.calls.stream().distinct().toList()));
    }
}
