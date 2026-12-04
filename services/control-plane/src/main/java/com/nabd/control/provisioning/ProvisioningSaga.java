package com.nabd.control.provisioning;

import com.nabd.control.provisioning.CellClient.CellException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLT-062: provisions a clinic (or a branch of an existing brand) into the right regional cell.
 *
 * Steps (cell steps call Core's internal API, each with a deterministic Idempotency-Key = f(job, step, attempt)):
 * reserve_slug, pin_region, create_tenant, seed_presets, invite_owner, go_live; a branch job runs reserve_slug, pin_region,
 * create_tenant, copy_config, go_live and takes its region from the brand's source clinic.
 * State is written to provisioning_jobs.saga_state after every step. A transient failure (dropped network, 5xx) re-sends the
 * SAME key, so a cell that already ran the step answers with its stored result and nothing runs twice (AC6). A refusal fails
 * the job at that step and undoes the earlier cell steps in reverse order (AC2); retry() then starts a new attempt (new keys).
 * The tenant row exists only in the target cell: this service stores ids, slug and owner contact, never clinical data.
 *
 * shortcut: runs inline in the caller's thread (no worker queue, no backoff between transient retries), and nothing guards two
 * concurrent run() calls of one job (the cell keys make a double call harmless). Move behind a job worker when the operator API exists.
 */
@Service
public class ProvisioningSaga {

    static final List<String> SELF_SERVE = List.of("reserve_slug", "pin_region", "create_tenant", "seed_presets", "invite_owner", "go_live");
    static final List<String> BRANCH = List.of("reserve_slug", "pin_region", "create_tenant", "copy_config", "go_live");
    private static final List<String> CELL_STEPS = List.of("create_tenant", "seed_presets", "invite_owner", "copy_config", "go_live");
    private static final int TRANSIENT_ATTEMPTS = 3;

    public record Request(UUID requestedBy, String slug, String name, String region, String ownerName, String ownerEmail,
                          String ownerMobile, String timezone, String planCode, String brandName, String edition,
                          UUID sourceTenantId, String branchCode, String branchAddress, List<String> copySections) {
    }

    public record JobView(UUID jobId, UUID tenantId, String status, String cell, String region, int attempt, List<String> completed,
                          String failedStep, String failedCode, String failedMessage, boolean cellConfirmed, Instant startedAt, Instant finishedAt) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CellClient cells;
    /** PLT-063: absent in unit tests that build the saga by hand; the owner's login route is recorded once the clinic is live. */
    private com.nabd.control.router.LoginRouter loginRouter;

    public ProvisioningSaga(JdbcTemplate jdbc, ObjectMapper json, CellClient cells) {
        this.jdbc = jdbc;
        this.json = json;
        this.cells = cells;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setLoginRouter(com.nabd.control.router.LoginRouter loginRouter) {
        this.loginRouter = loginRouter;
    }

    // ---- API ----

    /** Records the job (queued). A branch job's region is the source clinic's pinned region: a different one is refused. */
    public UUID submit(Request r) {
        if (blank(r.slug()) || blank(r.name()) || blank(r.ownerName()) || blank(r.ownerEmail())) {
            throw new CellException(400, "MISSING_FIELD", "slug, name, ownerName and ownerEmail are required.", false);
        }
        if (r.requestedBy() != null && jdbc.queryForObject("SELECT count(*) FROM master.operators WHERE id = ?", Integer.class, r.requestedBy()) == 0) {
            throw new CellException(400, "UNKNOWN_OPERATOR", "X-Operator-Id is not a known operator.", false);
        }
        String region = r.region() == null ? null : r.region().toUpperCase();
        if (r.sourceTenantId() != null) {
            String pinned = jdbc.query("SELECT region_code FROM tenant_directory WHERE tenant_id = ?", rs -> rs.next() ? rs.getString(1) : null, r.sourceTenantId());
            if (pinned == null) throw new CellException(422, "SOURCE_NOT_PINNED", "The brand's source clinic has no pinned region.", false);
            if (region != null && !region.equals(pinned)) {
                throw new CellException(409, "REGION_PINNED", "A branch stays in its brand's region (" + pinned + ").", false);
            }
            region = pinned;
        }
        if (region == null || !List.of("IN", "AE", "SA", "QA").contains(region)) {
            throw new CellException(400, "UNKNOWN_REGION", "Region must be one of IN, AE, SA, QA.", false);
        }
        UUID jobId = UUID.randomUUID(), tenantId = UUID.randomUUID();
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("attempt", 1);
        state.put("completed", List.of());
        state.put("planCode", r.planCode());
        if (r.copySections() != null) state.put("copySections", r.copySections());
        jdbc.update("INSERT INTO master.provisioning_jobs (id, requested_by, tenant_slug, tenant_name, region, owner_email, owner_name, brand_name, "
                        + "owner_mobile, source_tenant_id, planned_tenant_id, branch_code, branch_address, timezone, edition, cell, saga_state, approvals) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, '[]'::jsonb)",
                jobId, r.requestedBy(), r.slug(), r.name(), region, r.ownerEmail(), r.ownerName(), r.brandName() == null ? r.name() : r.brandName(),
                r.ownerMobile(), r.sourceTenantId(), tenantId, r.branchCode(), r.branchAddress(), r.timezone(),
                r.edition() == null ? "clinic" : r.edition(), cellOf(region), write(state));
        return jobId;
    }

    /** Runs (or resumes) a queued or running job to the end or to its first refusal. */
    public JobView run(UUID jobId) {
        Row j = load(jobId);
        if (!List.of("queued", "running").contains(j.status)) {
            return view(jobId);
        }
        Map<String, Object> state = j.state;
        state.putIfAbsent("startedAt", Instant.now().toString());
        jdbc.update("UPDATE master.provisioning_jobs SET status = 'running' WHERE id = ?", jobId);
        for (String step : plan(j)) {
            if (completed(state).contains(step)) continue;
            try {
                execute(j, step, state);
            } catch (CellException e) {
                state.put("failed", Map.of("step", step, "code", e.code(), "message", String.valueOf(e.getMessage()), "retryable", e.retryable()));
                // go_live with no answer may have committed: undoing the earlier steps of a possibly live clinic would delete its owner, so retry() asks again with the same key
                if (step.equals("go_live") && e.retryable()) state.put("outcomeUnknown", true);
                else compensate(j, state);
                save(jobId, "failed", state);
                return view(jobId);
            }
            completed(state).add(step);
            save(jobId, "running", state);
        }
        state.put("finishedAt", Instant.now().toString());
        save(jobId, "done", state);
        return view(jobId);
    }

    /** A failed job, started again from where it stands: a new attempt, so new keys. Finishes an interrupted compensation first. */
    public JobView retry(UUID jobId) {
        Row j = load(jobId);
        if (!"failed".equals(j.status)) throw new CellException(409, "NOT_FAILED", "Only a failed job can be retried.", false);
        Map<String, Object> state = j.state;
        boolean unknown = state.remove("outcomeUnknown") != null; // same attempt, same keys: a go_live that did commit replays its stored answer
        if (!unknown) {
            compensate(j, state);
            if (!pending(state).isEmpty()) { // still cannot undo: stay failed, say so
                save(jobId, "failed", state);
                return view(jobId);
            }
            state.put("attempt", attempt(state) + 1);
        }
        state.remove("failed");
        save(jobId, "queued", state);
        return run(jobId);
    }

    /** AC5: the region cannot change once the clinic is pinned. */
    public void changeRegion(UUID jobId, String region) {
        Row j = load(jobId);
        if (j.sourceTenantId != null) throw new CellException(409, "REGION_PINNED", "A branch stays in its brand's region.", false);
        try {
            jdbc.update("UPDATE tenant_directory SET region_code = ?, cell = ? WHERE tenant_id = ?", region, cellOf(region), j.plannedTenantId);
        } catch (DataAccessException e) {
            if (String.valueOf(e.getMessage()).contains("REGION_PINNED")) {
                throw new CellException(409, "REGION_PINNED", "The clinic's region is pinned and cannot change.", false);
            }
            throw e;
        }
        jdbc.update("UPDATE master.provisioning_jobs SET region = ?, cell = ? WHERE id = ?", region, cellOf(region), jobId);
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    /** organization.tenant.provisioned.v1 from the cell: the cell itself confirms it finished. */
    public void cellConfirmed(UUID tenantId, String cell, List<String> steps) {
        jdbc.update("UPDATE master.provisioning_jobs SET saga_state = coalesce(saga_state, '{}'::jsonb) || jsonb_build_object('cellConfirmed', true, "
                + "'cellSteps', ?::jsonb), cell = ? WHERE planned_tenant_id = ?", write(steps), cell, tenantId);
    }

    @SuppressWarnings("unchecked")
    public JobView view(UUID jobId) {
        Row j = load(jobId);
        Map<String, Object> f = (Map<String, Object>) j.state.getOrDefault("failed", Map.of());
        return new JobView(jobId, j.plannedTenantId, j.status, j.cell, j.region, attempt(j.state), List.copyOf(completed(j.state)),
                (String) f.get("step"), (String) f.get("code"), (String) f.get("message"), Boolean.TRUE.equals(j.state.get("cellConfirmed")),
                instant(j.state.get("startedAt")), instant(j.state.get("finishedAt")));
    }

    // ---- steps ----

    private void execute(Row j, String step, Map<String, Object> state) {
        switch (step) {
            case "reserve_slug" -> {
                int n = jdbc.update("INSERT INTO master.slug_reservations (slug, tenant_id, job_id) VALUES (?, ?, ?) ON CONFLICT (slug) DO NOTHING",
                        j.slug, j.plannedTenantId, j.id);
                if (n == 0 && jdbc.queryForObject("SELECT count(*) FROM master.slug_reservations WHERE slug = ? AND job_id = ?", Integer.class, j.slug, j.id) == 0) {
                    throw new CellException(409, "SLUG_TAKEN", "That slug is reserved for another clinic.", false);
                }
            }
            case "pin_region" -> {
                try {
                    jdbc.update("INSERT INTO tenant_directory (tenant_id, region_code, cell) VALUES (?, ?, ?) ON CONFLICT (tenant_id) DO UPDATE "
                            + "SET region_code = excluded.region_code, cell = excluded.cell, updated_at = now()", j.plannedTenantId, j.region, cellOf(j.region));
                } catch (DataAccessException e) {
                    if (String.valueOf(e.getMessage()).contains("REGION_PINNED")) throw new CellException(409, "REGION_PINNED", "The clinic's region is pinned.", false);
                    throw e;
                }
                jdbc.update("UPDATE master.provisioning_jobs SET cell = ? WHERE id = ?", cellOf(j.region), j.id);
            }
            case "create_tenant" -> {
                UUID created;
                try {
                    created = UUID.fromString(String.valueOf(withRetry(() -> cells.createTenant(j.cell, key(j, step, state), createBody(j, state))).get("tenantId")));
                } catch (CellException e) {
                    // the id is ours (planned by this job): a create whose answer was lost earlier already exists in the cell
                    if (!"TENANT_EXISTS".equals(e.code())) throw e;
                    created = j.plannedTenantId;
                }
                jdbc.update("UPDATE master.provisioning_jobs SET created_tenant_id = ? WHERE id = ?", created, j.id);
            }
            default -> {
                withRetry(() -> cells.step(j.cell, key(j, step, state), j.plannedTenantId, step));
                if (step.equals("go_live") && loginRouter != null) {
                    try { // a route that cannot be written must not undo a live clinic: the owner can still sign in on the cell's own host
                        loginRouter.register(j.ownerEmail, j.region);
                        loginRouter.register(j.ownerMobile, j.region);
                    } catch (RuntimeException e) {
                        // nothing to record: the message could carry the identifier
                    }
                }
            }
        }
    }

    /** Undoes the completed cell steps, newest first, then frees the slug. A refused undo is kept in compensationPending. */
    private void compensate(Row j, Map<String, Object> state) {
        List<String> todo = new ArrayList<>(pending(state).isEmpty() ? reverse(completed(state)) : pending(state));
        List<String> left = new ArrayList<>();
        boolean stopped = false;
        for (String step : todo) {
            if (stopped) {
                left.add(step);
                continue;
            }
            try {
                if (CELL_STEPS.contains(step)) {
                    withRetry(() -> cells.compensate(j.cell, key(j, "undo_" + step, state), j.plannedTenantId, step));
                } else if (step.equals("reserve_slug")) {
                    jdbc.update("DELETE FROM master.slug_reservations WHERE slug = ? AND job_id = ?", j.slug, j.id);
                }
                // pin_region stays: the clinic's region is permanent even when provisioning fails
                if (!step.equals("pin_region")) completed(state).remove(step);
            } catch (CellException e) {
                stopped = true;
                left.add(step);
            }
        }
        if (left.isEmpty()) state.remove("compensationPending");
        else state.put("compensationPending", left);
        state.put("compensated", true);
    }

    private <T> T withRetry(java.util.function.Supplier<T> call) {
        CellException last = null;
        for (int i = 0; i < TRANSIENT_ATTEMPTS; i++) {
            try {
                return call.get();
            } catch (CellException e) {
                if (!e.retryable()) throw e;
                last = e;
            }
        }
        throw last;
    }

    private Map<String, Object> createBody(Row j, Map<String, Object> state) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("tenantId", j.plannedTenantId.toString());
        b.put("slug", j.slug);
        b.put("name", j.name);
        b.put("region", j.region);
        b.put("timezone", j.timezone);
        if (state.get("planCode") != null) b.put("planCode", state.get("planCode"));
        b.put("ownerContact", Map.of("name", j.ownerName, "email", j.ownerEmail, "mobile", j.ownerMobile == null ? "" : j.ownerMobile));
        b.put("brandName", j.brandName);
        b.put("edition", j.edition);
        if (j.sourceTenantId != null) {
            Map<String, Object> br = new LinkedHashMap<>();
            br.put("sourceTenantId", j.sourceTenantId.toString());
            br.put("code", j.branchCode);
            br.put("address", j.branchAddress);
            br.put("copySections", state.getOrDefault("copySections", List.of()));
            b.put("branch", br);
        }
        return b;
    }

    // ---- state ----

    private record Row(UUID id, UUID plannedTenantId, UUID sourceTenantId, String slug, String name, String region, String cell, String status,
                       String ownerName, String ownerEmail, String ownerMobile, String brandName, String edition, String timezone, String branchCode, String branchAddress,
                       Map<String, Object> state) {
    }

    private Row load(UUID jobId) {
        return jdbc.query("SELECT id, planned_tenant_id, source_tenant_id, tenant_slug::text, tenant_name, region, cell, status, owner_name, owner_email::text, "
                        + "owner_mobile, brand_name, edition, timezone, branch_code, branch_address, coalesce(saga_state, '{}'::jsonb)::text FROM master.provisioning_jobs WHERE id = ?",
                rs -> {
                    if (!rs.next()) throw new CellException(404, "JOB_NOT_FOUND", "No such job.", false);
                    return new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                            rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12),
                            rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), read(rs.getString(17)));
                }, jobId);
    }

    private void save(UUID jobId, String status, Map<String, Object> state) {
        jdbc.update("UPDATE master.provisioning_jobs SET status = ?, saga_state = ?::jsonb WHERE id = ?", status, write(state), jobId);
    }

    private static List<String> plan(Row j) {
        return j.sourceTenantId == null ? SELF_SERVE : BRANCH;
    }

    @SuppressWarnings("unchecked")
    private static List<String> completed(Map<String, Object> s) {
        if (!(s.get("completed") instanceof ArrayList)) s.put("completed", new ArrayList<>((List<String>) s.getOrDefault("completed", List.of())));
        return (List<String>) s.get("completed");
    }

    @SuppressWarnings("unchecked")
    private static List<String> pending(Map<String, Object> s) {
        return (List<String>) s.getOrDefault("compensationPending", List.of());
    }

    private static int attempt(Map<String, Object> s) {
        return ((Number) s.getOrDefault("attempt", 1)).intValue();
    }

    private static List<String> reverse(List<String> l) {
        List<String> r = new ArrayList<>(l);
        java.util.Collections.reverse(r);
        return r;
    }

    private static UUID key(Row j, String step, Map<String, Object> state) {
        return UUID.nameUUIDFromBytes((j.id + ":" + step + ":" + attempt(state)).getBytes(StandardCharsets.UTF_8));
    }

    private static Instant instant(Object o) {
        return o == null ? null : Instant.parse(o.toString());
    }

    static String cellOf(String region) {
        return region.toLowerCase();
    }

    private String write(Object o) {
        return json.writeValueAsString(o);
    }

    private Map<String, Object> read(String s) {
        return json.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() { });
    }
}
