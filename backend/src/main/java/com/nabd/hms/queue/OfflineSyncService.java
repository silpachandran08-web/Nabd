package com.nabd.hms.queue;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.patient.PatientService;
import com.nabd.hms.queue.dto.CheckInRequest;
import com.nabd.hms.queue.dto.OfflineSyncRequest;
import com.nabd.hms.queue.dto.OfflineSyncRequest.Op;
import com.nabd.hms.queue.dto.OfflineSyncResponse;
import com.nabd.hms.queue.dto.OfflineSyncResponse.Result;
import com.nabd.hms.queue.dto.QueueStatusUpdateRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ACC-034: applies a desk device's offline operation log, oldest first, each op under the normal rules (same services as the online
 * endpoints). Idempotent at two levels: a batch already applied is answered from offline_sync_batches (409 BATCH_ALREADY_APPLIED with
 * the stored results), and each check-in is keyed by (device, provisional token, op id): a replay of the same op never mints a second token, while a different patient
 * reusing a token (the desk counter restarts daily) is still checked in, never swallowed as a duplicate.
 * Deliberately not transactional as a whole: every op commits or fails on its own, so one conflict cannot lose the others.
 */
@Service
public class OfflineSyncService {

    private static final Pattern PROVISIONAL = Pattern.compile("^[A-Za-z0-9-]{1,20}$");
    private static final TypeReference<List<Result>> RESULTS = new TypeReference<>() { };

    private final QueueService queue;
    private final QueueRepository queueRepo;
    private final PatientService patients;
    private final TenantScope tenantScope;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicClock clock;

    OfflineSyncService(QueueService queue, QueueRepository queueRepo, PatientService patients, TenantScope tenantScope, JdbcTemplate jdbc,
                       ObjectMapper json, AuditService audit, ActorDirectory actors, ClinicClock clock) {
        this.queue = queue;
        this.queueRepo = queueRepo;
        this.patients = patients;
        this.tenantScope = tenantScope;
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.actors = actors;
        this.clock = clock;
    }

    public OfflineSyncResponse sync(UUID tenantId, UUID staffId, Set<String> authorities, OfflineSyncRequest req) {
        String hash = hash(req);
        String stored = tenantScope.run(tenantId, () -> jdbc.query(
                "SELECT results::text FROM offline_sync_batches WHERE tenant_id = ? AND device_id = ? AND batch_hash = ?",
                (rs, i) -> rs.getString(1), tenantId, req.deviceId(), hash).stream().findFirst().orElse(null));
        if (stored != null) {
            throw new ApiException(HttpStatus.CONFLICT, "batch-already-applied", "Batch already applied",
                    "This operation log was already applied; the stored results are returned.",
                    Map.of("code", "BATCH_ALREADY_APPLIED", "results", read(stored)));
        }

        Map<String, UUID> registered = new HashMap<>(); // opId of a register op -> the patient it made, for later ops of this log
        List<Result> results = new java.util.ArrayList<>();
        for (Op op : req.ops()) {
            results.add(applyOne(tenantId, staffId, authorities, req.deviceId(), op, registered));
        }

        String out = write(results);
        tenantScope.run(tenantId, () -> jdbc.update(
                "INSERT INTO offline_sync_batches (tenant_id, device_id, batch_hash, results) VALUES (?,?,?,?::jsonb) " +
                        "ON CONFLICT (tenant_id, device_id, batch_hash) DO NOTHING", tenantId, req.deviceId(), hash, out));
        var actor = tenantScope.run(tenantId, () -> actors.findActor(tenantId, staffId).orElseThrow());
        long applied = results.stream().filter(r -> "applied".equals(r.outcome())).count();
        long duplicate = results.stream().filter(r -> "duplicate".equals(r.outcome())).count();
        tenantScope.run(tenantId, () -> audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null,
                "offline.sync", "offline_sync_batch", null, null,
                Map.of("deviceId", req.deviceId(), "ops", results.size(), "applied", applied, "duplicate", duplicate,
                        "rejected", results.size() - applied - duplicate)));
        return new OfflineSyncResponse(results);
    }

    private Result applyOne(UUID tenantId, UUID staffId, Set<String> authorities, String deviceId, Op op, Map<String, UUID> registered) {
        try {
            return switch (op.type()) {
                case "register" -> register(tenantId, staffId, authorities, deviceId, op, registered);
                case "check_in" -> checkIn(tenantId, staffId, deviceId, op, registered);
                case "status" -> status(tenantId, staffId, authorities, deviceId, op);
                default -> rejected(op, "unknown-type");
            };
        } catch (ApiException e) {
            return rejected(op, e.typeSlug());
        } catch (IllegalArgumentException e) {
            return rejected(op, "invalid-payload");
        } catch (DataIntegrityViolationException e) {
            return rejected(op, "conflict");
        }
    }

    private Result register(UUID tenantId, UUID staffId, Set<String> authorities, String deviceId, Op op, Map<String, UUID> registered) {
        if (!authorities.contains("patients:create")) return rejected(op, "forbidden");
        UUID prior = priorPatient(tenantId, deviceId, op.opId());
        if (prior != null) { // the same op sent in an earlier batch
            registered.put(op.opId(), prior);
            return new Result(op.opId(), "duplicate", null, null, null, prior);
        }
        Map<String, Object> p = op.payload();
        int age = Integer.parseInt(str(p, "ageYears"));
        UUID id = patients.registerWalkIn(tenantId, staffId, str(p, "name"), str(p, "phone"), age, str(p, "gender"),
                Boolean.parseBoolean(String.valueOf(p.getOrDefault("confirmedNotDuplicate", false))));
        registered.put(op.opId(), id);
        return new Result(op.opId(), "applied", null, null, null, id);
    }

    private Result checkIn(UUID tenantId, UUID staffId, String deviceId, Op op, Map<String, UUID> registered) {
        Map<String, Object> p = op.payload();
        String token = str(p, "provisionalToken");
        if (!PROVISIONAL.matcher(token).matches()) throw new IllegalArgumentException("provisionalToken");
        var again = offlineEntry(tenantId, deviceId, token, op.opId());
        if (again.isPresent()) return duplicate(op, again.get().get("id"), again.get().get("token_number"));

        String ref = p.get("patientRef") == null ? null : String.valueOf(p.get("patientRef"));
        UUID patientId = ref == null ? uuid(p, "patientId") : registered.getOrDefault(ref, priorPatient(tenantId, deviceId, ref));
        if (patientId == null) return rejected(op, "patient-not-registered");
        UUID appointmentId = p.get("appointmentId") == null ? null : uuid(p, "appointmentId");
        Instant client = op.clientTime() != null && !op.clientTime().isAfter(clock.now()) ? op.clientTime() : null;
        var checkIn = new CheckInRequest(appointmentId, patientId, uuid(p, "doctorId"), null,
                p.get("presentingComplaint") == null ? null : String.valueOf(p.get("presentingComplaint")), null);
        try {
            var entry = queue.checkIn(tenantId, staffId, checkIn, new QueueService.OfflineMeta(deviceId, token, op.opId(), client));
            return new Result(op.opId(), "applied", entry.tokenNumber(), null, entry.id(), null);
        } catch (ApiException e) {
            if ("ALREADY_CHECKED_IN".equals(e.extras().get("code"))) { // another desk (or a retry) got there first: keep that token
                return duplicate(op, e.extras().get("queueEntryId"), e.extras().get("tokenNumber"));
            }
            throw e;
        } catch (DataIntegrityViolationException e) { // the (device, token) index: a concurrent replay of this op
            var raced = offlineEntry(tenantId, deviceId, token, op.opId());
            if (raced.isPresent()) return duplicate(op, raced.get().get("id"), raced.get().get("token_number"));
            throw e;
        }
    }

    private Result status(UUID tenantId, UUID staffId, Set<String> authorities, String deviceId, Op op) {
        if (!authorities.contains("queue:edit")) return rejected(op, "forbidden");
        Map<String, Object> p = op.payload();
        UUID entryId;
        if (p.get("queueEntryId") != null) {
            entryId = uuid(p, "queueEntryId");
        } else {
            var found = tenantScope.run(tenantId, () -> queueRepo.findLatestOfflineEntry(tenantId, deviceId, str(p, "provisionalToken")));
            if (found.isEmpty()) return rejected(op, "entry-not-found");
            entryId = (UUID) found.get().get("id");
        }
        var moved = queue.updateStatus(tenantId, staffId, entryId, new QueueStatusUpdateRequest(str(p, "status"), str(p, "expectedStatus")));
        return new Result(op.opId(), "applied", moved.tokenNumber(), null, moved.id(), null);
    }

    private java.util.Optional<Map<String, Object>> offlineEntry(UUID tenantId, String deviceId, String token, String opId) {
        return tenantScope.run(tenantId, () -> queueRepo.findOfflineEntry(tenantId, deviceId, token, opId));
    }

    private UUID priorPatient(UUID tenantId, String deviceId, String opId) {
        return tenantScope.run(tenantId, () -> jdbc.query(
                "SELECT r->>'patientId' FROM offline_sync_batches b, jsonb_array_elements(b.results) r " +
                        "WHERE b.tenant_id = ? AND b.device_id = ? AND r->>'opId' = ? AND r->>'outcome' IN ('applied', 'duplicate') AND r->>'patientId' IS NOT NULL LIMIT 1",
                (rs, i) -> UUID.fromString(rs.getString(1)), tenantId, deviceId, opId).stream().findFirst().orElse(null));
    }

    private static Result duplicate(Op op, Object entryId, Object token) {
        return new Result(op.opId(), "duplicate", token instanceof Number n ? n.intValue() : null, null,
                entryId == null ? null : UUID.fromString(String.valueOf(entryId)), null);
    }

    private static Result rejected(Op op, String error) {
        return new Result(op.opId(), "rejected", null, error, null, null);
    }

    private static String str(Map<String, Object> p, String key) {
        Object v = p.get(key);
        if (v == null || String.valueOf(v).isBlank()) throw new IllegalArgumentException(key);
        return String.valueOf(v);
    }

    private static UUID uuid(Map<String, Object> p, String key) {
        return UUID.fromString(str(p, key));
    }

    private String hash(OfflineSyncRequest req) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsString(req.ops()).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private String write(List<Result> results) {
        try {
            return json.writeValueAsString(results);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<Result> read(String stored) {
        try {
            return json.readValue(stored, RESULTS);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
