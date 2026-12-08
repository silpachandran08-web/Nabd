package com.nabd.hms.organization.export;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.organization.dpa.SimplePdf;
import com.nabd.hms.shared.files.ObjectStorage;
import com.nabd.hms.shared.notify.NotificationPort;
import com.nabd.hms.shared.notify.NotificationPurpose;
import com.nabd.hms.shared.notify.NotificationRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ADM-015 (SYS-23/NFR-18): the owner's full export. Start needs setup:export (owners only) and a step-up whose jti is stored once on
 * the job; one export runs at a time per clinic. {@link DataExportJob} builds the archive in the worker under the clinic's own
 * tenant context (no RLS bypass), one dataset per transaction so the drawer sees progress, writes a manifest (rows, bytes, SHA-256
 * per file), encrypts it with the tenant key and stores it. The owner gets a WhatsApp and an email with a link that needs an OTP to
 * the owner's mobile and stops after 72 h or 3 downloads. Start, denial and every download are audited; logs and notification
 * bodies carry no PHI.
 */
@Service
public class DataExportService {

    static final Map<String, List<String>> DATASETS = new LinkedHashMap<>();
    static {
        DATASETS.put("patients", List.of("patients", "patient_proxies"));
        DATASETS.put("appointments", List.of("appointments"));
        DATASETS.put("visits", List.of("queue_entries", "clinical_notes", "clinical_documents"));
        DATASETS.put("prescriptions", List.of("prescriptions", "prescription_items"));
        DATASETS.put("results", List.of("vitals"));
        DATASETS.put("invoices", List.of("invoices", "invoice_line_items", "invoice_payments"));
        DATASETS.put("consents", List.of("consents"));
        DATASETS.put("audit", List.of("audit_log"));
        DATASETS.put("files", List.of("file_objects"));
    }
    static final Set<String> FORMATS = Set.of("xlsx", "csv", "fhir_ndjson", "pdf_per_patient");

    /** ADM-016: an export that hands over every dataset; the deletion gate accepts no less. */
    public static boolean isFull(java.util.Collection<String> datasets) {
        return datasets.containsAll(DATASETS.keySet());
    }
    static final String STEP_UP_TARGET = "data-export";
    static final Duration LINK_TTL = Duration.ofHours(72);
    static final int MAX_DOWNLOADS = 3;
    static final Duration OTP_TTL = Duration.ofMinutes(10);
    static final Duration OTP_GAP = Duration.ofSeconds(30);
    static final int OTP_MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record StartRequest(String scope, List<String> datasets, String format, List<UUID> branchIds) {
    }

    public record Started(UUID id, String status, int estimateMinutes) {
    }

    public record DatasetProgress(String name, Long rows, String status) {
    }

    public record Job(UUID id, String status, String format, List<DatasetProgress> datasets, boolean linkSent, Instant linkExpiresAt,
                      Long bytes, String archiveSha256, Instant createdAt, Instant completedAt) {
    }

    record Claimed(UUID id, String format, List<String> datasets, UUID requestedBy, List<UUID> branchIds) {
    }

    record Ready(String token, String email, String mobile) {
    }

    public record LinkView(String clinicName, Instant expiresAt, int downloadsLeft) {
    }

    public record Otp(String phone, String code) {
    }

    public enum Outcome { OK, EXPIRED, OTP_INVALID }

    /** archive is the plaintext zip, decrypted as it is read; the caller closes it. */
    public record Download(Outcome outcome, InputStream archive, long bytes) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final EventPublisher events;
    private final NotificationPort notifications;
    private final ObjectStorage storage;
    private final FieldCipher cipher;
    private final ObjectMapper json;
    private final String webBase;

    DataExportService(JdbcTemplate jdbc, TenantContext tenantContext, ClinicClock clock, AuditService audit, ActorDirectory actors, EventPublisher events,
                      NotificationPort notifications, ObjectStorage storage, FieldCipher cipher, ObjectMapper json,
                      @Value("${app.patient-web-base-url:http://localhost:3810}") String webBase) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.events = events;
        this.notifications = notifications;
        this.storage = storage;
        this.cipher = cipher;
        this.json = json;
        this.webBase = webBase.replaceAll("/+$", "");
    }

    // ---------------------------------------------------------------- owner: start, progress

    static final String NOT_OWNER = "not owner";

    /** T1-BUG-3: a full export is the owner's alone (spec "owner; export:full"); a custom role granted setup:export is refused, and
     * the controller's AccessDeniedException handler audits it like a missing permission. Checked on the built-in Owner role (as ADM-004's
     * owner lookup), not the role name. */
    @Transactional(readOnly = true)
    public void requireOwner(UUID staffId) {
        if (actors.activeOwners(tenantContext.current()).stream().noneMatch(o -> o.id().equals(staffId))) {
            throw new AccessDeniedException(NOT_OWNER);
        }
    }

    @Transactional
    public Started start(UUID staffId, UUID stepUpId, StartRequest r, String ip) {
        UUID tenant = tenantContext.current();
        if (r.scope() != null && !"full_tenant".equals(r.scope())) {
            throw invalid("scope must be full_tenant.");
        }
        if (!FORMATS.contains(r.format())) {
            throw invalid("format must be xlsx, csv, fhir_ndjson or pdf_per_patient.");
        }
        List<String> datasets = r.datasets() == null || r.datasets().isEmpty() ? List.copyOf(DATASETS.keySet()) : List.copyOf(new java.util.LinkedHashSet<>(r.datasets()));
        if (!DATASETS.keySet().containsAll(datasets)) {
            throw invalid("datasets must be among " + String.join(", ", DATASETS.keySet()) + ".");
        }
        List<UUID> branches = r.branchIds() == null ? List.of() : List.copyOf(new java.util.LinkedHashSet<>(r.branchIds()));
        if (!branches.isEmpty()) { // one branch or every branch the caller owns (the brand's owner account); never another clinic
            Set<UUID> owned = new java.util.HashSet<>(jdbc.queryForList("SELECT o_tenant_id FROM brand_login_branches(?, ?) WHERE o_owner_id IS NOT NULL", UUID.class, staffId, tenant));
            owned.add(tenant);
            if (!owned.containsAll(branches)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "branch-not-allowed", "Branch not allowed", "You can only export branches you own.", Map.of("code", "BRANCH_NOT_ALLOWED"));
            }
        }
        if (!jdbc.queryForList("SELECT 1 FROM data_export_jobs WHERE step_up_id = ?", stepUpId).isEmpty()) { // replayed confirmation, whatever else is true
            throw new ApiException(HttpStatus.FORBIDDEN, "step-up-required", "Step-up verification required", "This confirmation was already used; confirm again.", Map.of("code", "STEP_UP_REQUIRED"));
        }
        if (!jdbc.queryForList("SELECT 1 FROM data_export_jobs WHERE tenant_id = ? AND format IS NOT NULL AND status IN ('pending','running')", tenant).isEmpty()) {
            throw running();
        }
        Map<String, Object> progress = new LinkedHashMap<>();
        datasets.forEach(d -> progress.put(d, Map.of("status", "queued")));
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("INSERT INTO data_export_jobs (id, tenant_id, export_type, status, requested_by, datasets, format, progress, step_up_id, branch_ids) "
                            + "VALUES (?,?, 'full_tenant', 'running', ?, ?, ?, ?::jsonb, ?, ?::uuid[])",
                    id, tenant, staffId, datasets.toArray(new String[0]), r.format(), json.writeValueAsString(progress), stepUpId,
                    branches.isEmpty() ? null : branches.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}")));
        } catch (DuplicateKeyException e) {
            if (String.valueOf(e.getMessage()).contains("uq_data_export_jobs_step_up")) {
                throw new ApiException(HttpStatus.FORBIDDEN, "step-up-required", "Step-up verification required", "This confirmation was already used; confirm again.", Map.of("code", "STEP_UP_REQUIRED"));
            }
            throw running();
        }
        ActorDirectory.Actor actor = actors.findActor(tenant, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenant, "staff", staffId, actor.name(), actor.role(), ip, "data_export.started", "data_export_job", id, null,
                Map.of("format", r.format(), "datasets", String.join(",", datasets), "stepUpId", stepUpId.toString(), "branches", branches.size(),
                        "branchScope", branches.isEmpty() ? "own_clinic" : branches.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(","))));
        Integer patients = jdbc.queryForObject("SELECT count(*) FROM patients WHERE tenant_id = ?", Integer.class, tenant);
        return new Started(id, "running", 1 + patients * Math.max(1, branches.size()) / 2000);
    }

    /** One branch the owner may pick in the export drawer (ids and branch names only). */
    @io.swagger.v3.oas.annotations.media.Schema(name = "DataExportBranchOption")
    public record BranchOption(UUID id, String name, String branchCode, boolean current) {
    }

    /** ADM-015: the branches this owner owns (always their own clinic; the brand's others for the brand owner account), for the picker. */
    @Transactional(readOnly = true)
    public List<BranchOption> ownedBranches(UUID staffId) {
        UUID tenant = tenantContext.current();
        List<BranchOption> out = new ArrayList<>(jdbc.query("SELECT o_tenant_id, o_name, o_branch_code FROM brand_login_branches(?, ?) WHERE o_owner_id IS NOT NULL ORDER BY o_name, o_tenant_id",
                (rs, i) -> new BranchOption(rs.getObject("o_tenant_id", UUID.class), rs.getString("o_name"), rs.getString("o_branch_code"), false), staffId, tenant));
        if (out.stream().noneMatch(b -> b.id().equals(tenant))) {
            out.addAll(jdbc.query("SELECT id, name, branch_code FROM tenants WHERE id = ?",
                    (rs, i) -> new BranchOption(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("branch_code"), false), tenant));
        }
        return out.stream().map(b -> new BranchOption(b.id(), b.name(), b.branchCode(), b.id().equals(tenant))).toList();
    }

    @Transactional
    public Job get(UUID id) {
        Map<String, Object> r = jdbc.queryForList("SELECT status, format, array_to_string(datasets, ',') AS datasets, progress::text AS progress, manifest::text AS manifest, "
                        + "link_id, bytes, created_at, completed_at FROM data_export_jobs WHERE tenant_id = ? AND id = ? AND format IS NOT NULL", tenantContext.current(), id)
                .stream().findFirst().orElseThrow(ApiException::notFound);
        List<DatasetProgress> ds = new ArrayList<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> progress = r.get("progress") == null ? Map.of() : json.readValue((String) r.get("progress"), Map.class);
        for (String name : ((String) r.get("datasets")).split(",")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) progress.getOrDefault(name, Map.of());
            ds.add(new DatasetProgress(name, p.get("rows") == null ? null : ((Number) p.get("rows")).longValue(), (String) p.getOrDefault("status", "queued")));
        }
        Timestamp linkExp = r.get("link_id") == null ? null : jdbc.queryForObject("SELECT expires_at FROM data_export_links WHERE id = ?", Timestamp.class, r.get("link_id"));
        @SuppressWarnings("unchecked")
        Map<String, Object> manifest = r.get("manifest") == null ? Map.of() : json.readValue((String) r.get("manifest"), Map.class);
        return new Job(id, (String) r.get("status"), (String) r.get("format"), ds, r.get("link_id") != null, linkExp == null ? null : linkExp.toInstant(),
                r.get("bytes") == null ? null : ((Number) r.get("bytes")).longValue(), (String) manifest.get("archiveSha256"),
                ((Timestamp) r.get("created_at")).toInstant(), r.get("completed_at") == null ? null : ((Timestamp) r.get("completed_at")).toInstant());
    }

    @Transactional
    public void denied(UUID staffId, String ip, String reason) {
        UUID tenant = tenantContext.current();
        ActorDirectory.Actor a = actors.findActor(tenant, staffId).orElse(null);
        audit.record(tenant, "staff", staffId, a == null ? "unknown" : a.name(), a == null ? null : a.role(), ip, "data_export.denied", "data_export_job", null, null,
                Map.of("reason", reason));
    }

    // ---------------------------------------------------------------- worker steps (each its own tenant transaction)

    @Transactional(propagation = Propagation.MANDATORY)
    Claimed claimNext() {
        return jdbc.query("UPDATE data_export_jobs SET started_at = now() WHERE id = (SELECT id FROM data_export_jobs WHERE tenant_id = ? AND format IS NOT NULL "
                        + "AND status = 'running' AND started_at IS NULL ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING id, format, datasets, requested_by, branch_ids",
                (rs, i) -> new Claimed(rs.getObject(1, UUID.class), rs.getString(2), List.of((String[]) rs.getArray(3).getArray()), rs.getObject(4, UUID.class),
                        rs.getArray(5) == null ? List.of() : java.util.Arrays.stream((Object[]) rs.getArray(5).getArray()).map(o -> UUID.fromString(String.valueOf(o))).toList()),
                tenantContext.current()).stream().findFirst().orElse(null);
    }

    /** Writes one dataset of the clinic bound to this transaction (the job's own, or one of its branches) into the archive under
     * prefix, records its table counts and returns its row count. The caller bumps the progress in the job's own clinic. */
    @Transactional(propagation = Propagation.MANDATORY)
    long writeDataset(Claimed job, String prefix, String dataset, ExportArchive zip, Map<String, Map<String, Long>> counts) {
        UUID tenant = tenantContext.current();
        Map<String, Long> tables = new LinkedHashMap<>();
        List<ExportArchive.Sheet> sheets = new ArrayList<>();
        long[] rows = {0};
        boolean fhir = "fhir_ndjson".equals(job.format());
        boolean pdf = "pdf_per_patient".equals(job.format());
        boolean xlsx = "xlsx".equals(job.format());
        for (String table : DATASETS.get(dataset)) {
            if (xlsx) {
                sheets.add(new ExportArchive.Sheet(table, sink -> tally(tables, rows, table, read(tenant, table, sink))));
            } else if (!(fhir && fhirCovered(table)) && !pdf) {
                zip.csv(prefix + (fhir ? "tables/" : "") + dataset + "/" + table + ".csv", sink -> tally(tables, rows, table, read(tenant, table, sink)));
            } else {
                tally(tables, rows, table, count(tenant, table));
            }
        }
        if (!sheets.isEmpty()) {
            zip.xlsx(prefix + dataset + ".xlsx", sheets);
        }
        if (fhir) {
            fhir(tenant, dataset, prefix, zip);
        }
        if (pdf && "patients".equals(dataset)) {
            patientPdfs(tenant, prefix, zip);
        }
        if ("files".equals(dataset)) {
            files(tenant, prefix, zip);
        }
        counts.put(dataset, tables);
        return rows[0];
    }

    private static void tally(Map<String, Long> tables, long[] rows, String table, long n) {
        tables.put(table, n);
        rows[0] += n;
    }

    private long count(UUID tenant, String table) { // the table name comes from DATASETS only
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Long.class, tenant);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void progress(UUID job, String dataset, long rows) {
        progress(job, dataset, rows, "done");
    }

    /** One audit row in a branch the export read from (the job lives in the owner's own clinic). */
    @Transactional(propagation = Propagation.MANDATORY)
    void auditBranchRead(Claimed job, UUID home) {
        audit.record(tenantContext.current(), "system", null, "data export worker", "system", null, "data_export.branch_read", "data_export_job", job.id(), null,
                Map.of("homeClinic", home.toString()));
    }

    /** Writes the manifest (row counts, size and SHA-256 per file) last into the archive and completes the zip. Returns the manifest
     * without the file list (the row keeps the counts; the list lives in the archive). */
    Map<String, Object> sealArchive(Claimed job, ExportArchive zip, Map<UUID, Map<String, Map<String, Long>>> counts, UUID home) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("exportId", job.id().toString());
        manifest.put("format", job.format());
        manifest.put("createdAt", clock.now().toString());
        if (job.branchIds().isEmpty()) {
            manifest.put("datasets", counts.get(home));
        } else {
            Map<String, Object> byBranch = new LinkedHashMap<>();
            counts.forEach((b, c) -> byBranch.put(b.toString(), c));
            manifest.put("branches", byBranch);
        }
        Map<String, Object> full = new LinkedHashMap<>(manifest);
        full.put("files", zip.entries().stream().map(ExportArchive::manifestEntry).toList());
        zip.finish(json.writeValueAsString(full));
        return manifest;
    }

    /** Encrypts the finished zip frame by frame and streams it to the regional store; no clinic data is held in memory. Returns the object key. */
    String store(UUID tenant, UUID jobId, Path archive) {
        String key = "tenant/" + tenant + "/exports/" + jobId + ".zip.encs";
        Path enc = null;
        try {
            enc = Files.createTempFile("nabd-export-enc-", ".bin");
            try (InputStream in = Files.newInputStream(archive); OutputStream out = new ChunkedCipher.Encrypting(Files.newOutputStream(enc), cipher, tenant, jobId)) {
                in.transferTo(out);
            }
            try (InputStream in = Files.newInputStream(enc)) {
                storage.put(ObjectStorage.Bucket.CLEAN, key, in, Files.size(enc));
            }
            return key;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (enc != null) {
                try {
                    Files.deleteIfExists(enc);
                } catch (IOException ignored) {
                    // temp file in the OS temp dir
                }
            }
        }
    }

    /** Opens the link to the stored archive, completes the job and notifies the owner (WhatsApp here, email by the caller after commit). */
    @Transactional(propagation = Propagation.MANDATORY)
    Ready finish(Claimed job, Map<String, Object> manifest, String sha256, long bytes, int files, String key) {
        UUID tenant = tenantContext.current();
        manifest.put("archiveSha256", sha256);
        String token = OpaqueTokens.generate();
        UUID link = UUID.randomUUID();
        jdbc.update("INSERT INTO data_export_links (id, tenant_id, job_id, token_hash, recipient_staff_id, expires_at, max_downloads) VALUES (?,?,?,?,?,?,?)",
                link, tenant, job.id(), OpaqueTokens.sha256Hex(token), job.requestedBy(), Timestamp.from(clock.now().plus(LINK_TTL)), MAX_DOWNLOADS);
        jdbc.update("UPDATE data_export_jobs SET status = 'done', manifest = ?::jsonb, object_key = ?, link_id = ?, bytes = ?, completed_at = now() WHERE id = ?",
                json.writeValueAsString(manifest), key, link, bytes, job.id());
        audit.record(tenant, "system", null, "data export worker", "system", null, "data_export.completed", "data_export_job", job.id(), null,
                Map.of("bytes", bytes, "files", files));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("exportId", job.id());
        data.put("linkId", link);
        data.put("bytes", bytes);
        events.publish(tenant, DomainEventType.ORGANIZATION_EXPORT_READY, job.id(), data);
        Map<String, Object> contact = jdbc.queryForMap("SELECT email::text AS email, mobile_phone::text AS mobile_phone FROM staff WHERE id = ?", job.requestedBy());
        String url = downloadUrl(token);
        String mobile = (String) contact.get("mobile_phone");
        if (mobile != null && !mobile.isBlank() && notifications.sendable(NotificationPurpose.EXPORT_READY, "en")) {
            notifications.request(new NotificationRequest(NotificationPurpose.EXPORT_READY, "data_export_job", job.id(), null, mobile, "en", List.of(url),
                    null, null, null, "export-ready:" + job.id()));
        }
        return new Ready(token, (String) contact.get("email"), mobile);
    }

    String downloadUrl(String token) {
        return webBase + "/export-download/" + token;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void fail(UUID jobId) {
        jdbc.update("UPDATE data_export_jobs SET status = 'failed', error_message = 'The export could not be completed. Start it again.' WHERE id = ?", jobId);
        audit.record(tenantContext.current(), "system", null, "data export worker", "system", null, "data_export.failed", "data_export_job", jobId, null, Map.of());
    }

    // ---------------------------------------------------------------- the link (public, OTP to the owner's mobile)

    @Transactional(propagation = Propagation.MANDATORY)
    public LinkView view(String hash) {
        Map<String, Object> l = live(hash, false);
        return new LinkView(jdbc.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenantContext.current()),
                ((Timestamp) l.get("expires_at")).toInstant(), (Integer) l.get("max_downloads") - (Integer) l.get("downloads"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Otp issueOtp(String hash) {
        Map<String, Object> l = live(hash, true);
        Instant now = clock.now();
        Timestamp last = (Timestamp) l.get("otp_expires_at");
        if (last != null && last.toInstant().minus(OTP_TTL).plus(OTP_GAP).isAfter(now)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "otp-too-soon", "Please wait", "A code was sent a moment ago.");
        }
        String mobile = jdbc.queryForObject("SELECT mobile_phone::text FROM staff WHERE id = ?", String.class, l.get("recipient_staff_id"));
        if (mobile == null || mobile.isBlank()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "no-mobile", "No mobile number", "The owner has no mobile number on file.");
        }
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        UUID challenge = UUID.randomUUID();
        jdbc.update("UPDATE data_export_links SET otp_hash = ?, otp_expires_at = ?, otp_attempts = 0, otp_challenge_id = ? WHERE token_hash = ?",
                OpaqueTokens.sha256Hex(challenge + ":" + code), Timestamp.from(now.plus(OTP_TTL)), challenge, hash);
        return new Otp(mobile, code);
    }

    /** One download per OTP. A wrong code counts an attempt and is committed (outcome, not exception). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Download download(String hash, String otp, String ip) {
        UUID tenant = tenantContext.current();
        Map<String, Object> l = jdbc.queryForList("SELECT l.*, j.object_key, j.bytes FROM data_export_links l JOIN data_export_jobs j ON j.id = l.job_id WHERE l.token_hash = ? FOR UPDATE OF l", hash)
                .stream().findFirst().orElse(null);
        Instant now = clock.now();
        if (l == null || !((Timestamp) l.get("expires_at")).toInstant().isAfter(now) || (Integer) l.get("downloads") >= (Integer) l.get("max_downloads")) {
            return new Download(Outcome.EXPIRED, null, 0);
        }
        UUID challenge = (UUID) l.get("otp_challenge_id");
        Timestamp otpExp = (Timestamp) l.get("otp_expires_at");
        boolean live = challenge != null && otpExp != null && otpExp.toInstant().isAfter(now) && (Integer) l.get("otp_attempts") < OTP_MAX_ATTEMPTS;
        if (!live || otp == null || !MessageDigest.isEqual(OpaqueTokens.sha256Hex(challenge + ":" + otp).getBytes(StandardCharsets.UTF_8),
                String.valueOf(l.get("otp_hash")).getBytes(StandardCharsets.UTF_8))) {
            if (live) {
                jdbc.update("UPDATE data_export_links SET otp_attempts = otp_attempts + 1 WHERE token_hash = ?", hash);
            }
            return new Download(Outcome.OTP_INVALID, null, 0);
        }
        jdbc.update("UPDATE data_export_links SET downloads = downloads + 1, otp_hash = NULL, otp_challenge_id = NULL WHERE token_hash = ?", hash);
        UUID job = (UUID) l.get("job_id");
        String objectKey = (String) l.get("object_key");
        InputStream raw = storage.open(ObjectStorage.Bucket.CLEAN, objectKey).orElseThrow(ApiException::notFound);
        UUID staff = (UUID) l.get("recipient_staff_id");
        ActorDirectory.Actor a = actors.findActor(tenant, staff).orElse(null);
        audit.record(tenant, "staff", staff, a == null ? "owner" : a.name(), a == null ? null : a.role(), ip, "data_export.downloaded", "data_export_job", job, null,
                Map.of("download", (Integer) l.get("downloads") + 1, "otpChallengeId", challenge.toString()));
        InputStream plain;
        if (objectKey.endsWith(".zip.encs")) { // framed: decrypted as the owner's browser reads it
            plain = new ChunkedCipher.Decrypting(raw, cipher, tenant, job);
        } else { // exports made before streaming existed: one encrypted blob
            try (raw) {
                plain = new java.io.ByteArrayInputStream(cipher.decrypt(raw.readAllBytes(), aad(tenant, job)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return new Download(Outcome.OK, plain, ((Number) l.get("bytes")).longValue());
    }

    // ---------------------------------------------------------------- helpers

    private Map<String, Object> live(String hash, boolean lock) {
        Map<String, Object> l = jdbc.queryForList("SELECT * FROM data_export_links WHERE token_hash = ?" + (lock ? " FOR UPDATE" : ""), hash).stream().findFirst().orElse(null);
        if (l == null || !((Timestamp) l.get("expires_at")).toInstant().isAfter(clock.now()) || (Integer) l.get("downloads") >= (Integer) l.get("max_downloads")) {
            throw gone();
        }
        return l;
    }

    /** Streams every column except binary ones (ciphertext is useless outside Nabd) in 1,000-row fetches and returns the row count.
     * The table name comes from DATASETS only. */
    private long read(UUID tenant, String table, ExportArchive.RowSink sink) {
        List<Integer> keep = new ArrayList<>();
        long[] n = {0};
        boolean[] head = {false};
        jdbc.query(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement("SELECT * FROM " + table + " WHERE tenant_id = ? ORDER BY 1");
            ps.setFetchSize(1000);
            ps.setObject(1, tenant);
            return ps;
        }, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            if (!head[0]) {
                head[0] = true;
                List<String> cols = new ArrayList<>();
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    int type = md.getColumnType(i);
                    if (type != Types.BINARY && type != Types.VARBINARY && type != Types.LONGVARBINARY && type != Types.BLOB) {
                        cols.add(md.getColumnName(i));
                        keep.add(i);
                    }
                }
                sink.header(cols);
            }
            List<Object> r = new ArrayList<>(keep.size());
            for (int i : keep) {
                Object v = rs.getObject(i);
                r.add(v instanceof java.sql.Array a ? String.join("|", java.util.Arrays.stream((Object[]) a.getArray()).map(String::valueOf).toList()) : v);
            }
            sink.row(r);
            n[0]++;
        });
        if (!head[0]) { // no rows: the header still lists the columns
            sink.header(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ? AND data_type <> 'bytea' ORDER BY ordinal_position", String.class, table));
        }
        return n[0];
    }

    /** Runs the query with a 1,000-row fetch and hands each row to the consumer. */
    private void each(String sql, java.util.function.Consumer<Map<String, Object>> row, Object... args) {
        jdbc.query(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(sql);
            ps.setFetchSize(1000);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, (org.springframework.jdbc.core.RowCallbackHandler) rs -> row.accept(new org.springframework.jdbc.core.ColumnMapRowMapper().mapRow(rs, 0)));
    }

    private static boolean fhirCovered(String table) {
        return Set.of("patients", "queue_entries", "prescriptions", "prescription_items", "vitals").contains(table);
    }

    /** FHIR R4 resources as NDJSON: Patient, Encounter (visits), MedicationRequest, Observation (vital signs, LOINC codes). */
    private void fhir(UUID tenant, String dataset, String prefix, ExportArchive zip) {
        String file = switch (dataset) {
            case "patients" -> "fhir/Patient.ndjson";
            case "visits" -> "fhir/Encounter.ndjson";
            case "prescriptions" -> "fhir/MedicationRequest.ndjson";
            case "results" -> "fhir/Observation.ndjson";
            default -> null;
        };
        if (file == null) {
            return;
        }
        zip.ndjson(prefix + file, line -> fhirLines(tenant, dataset, r -> line.accept(json.writeValueAsString(r))));
    }

    private void fhirLines(UUID tenant, String dataset, java.util.function.Consumer<Map<String, Object>> out) {
        switch (dataset) {
            case "patients" -> {
                each("SELECT id, mrn, name, phone, dob, gender FROM patients WHERE tenant_id = ? ORDER BY id", p -> {
                    Map<String, Object> r = res("Patient", p.get("id"));
                    if (p.get("mrn") != null) r.put("identifier", List.of(Map.of("system", "urn:nabd:mrn", "value", p.get("mrn"))));
                    r.put("name", List.of(Map.of("text", p.get("name"))));
                    r.put("gender", gender((String) p.get("gender")));
                    if (p.get("dob") != null) r.put("birthDate", p.get("dob").toString());
                    if (p.get("phone") != null) r.put("telecom", List.of(Map.of("system", "phone", "value", p.get("phone"))));
                    out.accept(r);
                }, tenant);
            }
            case "visits" -> {
                each("SELECT id, patient_id, status, created_at FROM queue_entries WHERE tenant_id = ? ORDER BY id", e -> {
                    Map<String, Object> r = res("Encounter", e.get("id"));
                    r.put("status", "completed".equals(e.get("status")) ? "finished" : "cancelled".equals(e.get("status")) ? "cancelled" : "in-progress");
                    r.put("class", Map.of("system", "http://terminology.hl7.org/CodeSystem/v3-ActCode", "code", "AMB"));
                    r.put("subject", Map.of("reference", "Patient/" + e.get("patient_id")));
                    r.put("period", Map.of("start", ((Timestamp) e.get("created_at")).toInstant().toString()));
                    out.accept(r);
                }, tenant);
            }
            case "prescriptions" -> {
                each("SELECT i.id, i.drug_name, i.dosage, i.frequency, i.duration, i.instructions, p.patient_id, p.queue_entry_id, p.status, p.signed_at "
                        + "FROM prescription_items i JOIN prescriptions p ON p.id = i.prescription_id WHERE i.tenant_id = ? ORDER BY i.id", m -> {
                    Map<String, Object> r = res("MedicationRequest", m.get("id"));
                    r.put("status", "signed".equals(m.get("status")) ? "active" : "draft");
                    r.put("intent", "order");
                    r.put("medicationCodeableConcept", Map.of("text", m.get("drug_name")));
                    r.put("subject", Map.of("reference", "Patient/" + m.get("patient_id")));
                    r.put("encounter", Map.of("reference", "Encounter/" + m.get("queue_entry_id")));
                    String dose = String.join(" ", java.util.stream.Stream.of(m.get("dosage"), m.get("frequency"), m.get("duration"), m.get("instructions"))
                            .filter(java.util.Objects::nonNull).map(String::valueOf).toList());
                    if (!dose.isBlank()) r.put("dosageInstruction", List.of(Map.of("text", dose)));
                    if (m.get("signed_at") != null) r.put("authoredOn", ((Timestamp) m.get("signed_at")).toInstant().toString());
                    out.accept(r);
                }, tenant);
            }
            case "results" -> {
                // LOINC vital-sign codes and UCUM units, as in the FHIR R4 vital signs profile
                String[][] map = {{"height_cm", "8302-2", "Body height", "cm"}, {"weight_kg", "29463-7", "Body weight", "kg"},
                        {"bp_systolic", "8480-6", "Systolic blood pressure", "mm[Hg]"}, {"bp_diastolic", "8462-4", "Diastolic blood pressure", "mm[Hg]"},
                        {"pulse_bpm", "8867-4", "Heart rate", "/min"}, {"temp_celsius", "8310-5", "Body temperature", "Cel"},
                        {"spo2_percent", "59408-5", "Oxygen saturation in Arterial blood by Pulse oximetry", "%"}};
                each("SELECT * FROM vitals WHERE tenant_id = ? ORDER BY id", v -> {
                    for (String[] f : map) {
                        if (v.get(f[0]) == null) continue;
                        Map<String, Object> r = res("Observation", v.get("id") + "-" + f[1]);
                        r.put("status", "final");
                        r.put("category", List.of(Map.of("coding", List.of(Map.of("system", "http://terminology.hl7.org/CodeSystem/observation-category", "code", "vital-signs")))));
                        r.put("code", Map.of("coding", List.of(Map.of("system", "http://loinc.org", "code", f[1], "display", f[2]))));
                        r.put("subject", Map.of("reference", "Patient/" + v.get("patient_id")));
                        r.put("encounter", Map.of("reference", "Encounter/" + v.get("queue_entry_id")));
                        r.put("effectiveDateTime", ((Timestamp) v.get("recorded_at")).toInstant().toString());
                        r.put("valueQuantity", Map.of("value", v.get(f[0]), "unit", f[3], "system", "http://unitsofmeasure.org", "code", f[3]));
                        out.accept(r);
                    }
                }, tenant);
            }
            default -> {
            }
        }
    }

    private static Map<String, Object> res(String type, Object id) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("resourceType", type);
        r.put("id", String.valueOf(id));
        return r;
    }

    private static String gender(String g) {
        return g == null ? "unknown" : switch (g.toLowerCase()) {
            case "male", "m" -> "male";
            case "female", "f" -> "female";
            case "other", "o" -> "other";
            default -> "unknown";
        };
    }

    /** One PDF per patient: demographics, visits, prescriptions, vital signs. */
    private void patientPdfs(UUID tenant, String prefix, ExportArchive zip) {
        for (Map<String, Object> p : jdbc.queryForList("SELECT id, mrn, name, dob, gender FROM patients WHERE tenant_id = ? ORDER BY id", tenant)) {
            UUID id = (UUID) p.get("id");
            List<String> lines = new ArrayList<>(List.of("# " + p.get("name"), "MRN: " + p.get("mrn"), "Date of birth: " + p.get("dob"), "Sex: " + p.get("gender"), "", "## Visits"));
            jdbc.queryForList("SELECT queue_date, status FROM queue_entries WHERE tenant_id = ? AND patient_id = ? ORDER BY queue_date", tenant, id)
                    .forEach(v -> lines.add(v.get("queue_date") + "  " + v.get("status")));
            lines.add("");
            lines.add("## Prescriptions");
            jdbc.queryForList("SELECT p.signed_at, i.drug_name, i.dosage, i.frequency, i.duration FROM prescription_items i JOIN prescriptions p ON p.id = i.prescription_id "
                    + "WHERE p.tenant_id = ? AND p.patient_id = ? ORDER BY p.created_at, i.display_order", tenant, id)
                    .forEach(m -> lines.add(m.get("signed_at") + "  " + m.get("drug_name") + " " + java.util.Objects.toString(m.get("dosage"), "") + " "
                            + java.util.Objects.toString(m.get("frequency"), "") + " " + java.util.Objects.toString(m.get("duration"), "")));
            lines.add("");
            lines.add("## Vital signs");
            jdbc.queryForList("SELECT recorded_at, height_cm, weight_kg, bp_systolic, bp_diastolic, pulse_bpm, temp_celsius, spo2_percent FROM vitals WHERE tenant_id = ? AND patient_id = ? ORDER BY recorded_at", tenant, id)
                    .forEach(v -> lines.add(v.get("recorded_at") + "  height " + v.get("height_cm") + " cm, weight " + v.get("weight_kg") + " kg, BP " + v.get("bp_systolic") + "/"
                            + v.get("bp_diastolic") + ", pulse " + v.get("pulse_bpm") + ", temp " + v.get("temp_celsius") + " C, SpO2 " + v.get("spo2_percent") + "%"));
            zip.add(prefix + "patients/" + id + ".pdf", SimplePdf.render(lines), 1);
        }
    }

    /** The clean copies of available files (the metadata is in files/file_objects.*). */
    private void files(UUID tenant, String prefix, ExportArchive zip) {
        for (Map<String, Object> f : jdbc.queryForList("SELECT id, storage_key FROM file_objects WHERE tenant_id = ? AND status = 'available' ORDER BY id", tenant)) {
            storage.get(ObjectStorage.Bucket.CLEAN, (String) f.get("storage_key")).ifPresent(b -> zip.add(prefix + "files/blobs/" + f.get("id"), b, 1));
        }
    }

    private void progress(UUID job, String dataset, long rows, String status) {
        jdbc.update("UPDATE data_export_jobs SET progress = jsonb_set(coalesce(progress, '{}'::jsonb), ARRAY[?], ?::jsonb) WHERE id = ?",
                dataset, json.writeValueAsString(Map.of("rows", rows, "status", status)), job);
    }

    private static FieldCipher.Aad aad(UUID tenant, UUID job) {
        return FieldCipher.Aad.of(tenant, "data_export_jobs", "archive", job);
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }

    private static ApiException running() {
        return new ApiException(HttpStatus.CONFLICT, "export-running", "Export already running", "An export is already running for this clinic. Wait for it to finish.",
                Map.of("code", "EXPORT_RUNNING"));
    }

    static ApiException gone() {
        return new ApiException(HttpStatus.GONE, "export-link-expired", "Link expired", "This download link has expired or was used three times. Start a new export.",
                Map.of("code", "export-link-expired"));
    }

}
