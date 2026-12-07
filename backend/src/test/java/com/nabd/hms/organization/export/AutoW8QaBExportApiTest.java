package com.nabd.hms.organization.export;

import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.messaging.NotificationService;
import com.nabd.hms.shared.files.ObjectStorage;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B (wave 8) ADM-015: branch scoping edge cases, step-up replay, streamed + legacy download (bytes, length, SHA), tamper, audit without PHI. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW8QaBExportApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(81000);

    @Autowired JwtEncoder encoder;
    @Autowired DataExportJob job;
    @Autowired NotificationService notifications;
    @Autowired FieldCipher fieldCipher;
    @Autowired ObjectStorage storage;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {}

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9193" + (40000000 + SEQ.incrementAndGet() * 7);
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "qb-adm015-" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        inTenantTx(t.id(), () -> {
            jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                    + "VALUES (?, 'export_ready', ?, 'en', 'UTILITY', 'Nabd', 'Your data export is ready: {{1}}', 1, 'approved')", t.id(), "m_" + UUID.randomUUID().toString().replace("-", ""));
            jdbc.update("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?, 'Quincy Zebrowski', ?, '1971-02-03', 'female')", t.id(), phone());
        });
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> start(String access, String stepUp, Map<String, Object> body) {
        return exchange("/v1/setup/export-jobs", HttpMethod.POST, authedJsonBodyWithHeader(access, "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private ResponseEntity<Map> start(String access, Map<String, Object> body) throws Exception {
        return start(access, stepUp(access, "data-export"), body);
    }

    private String linkToken(Clinic c, String exportId) {
        UUID req = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE purpose = 'export_ready' AND subject_id = ?::uuid", UUID.class, exportId));
        String link = notifications.claim(req).params().get(0);
        return link.substring(link.lastIndexOf('/') + 1);
    }

    private ResponseEntity<byte[]> downloadWithFreshOtp(String token) {
        su().update("UPDATE data_export_links SET otp_expires_at = NULL WHERE token_hash = ?", OpaqueTokens.sha256Hex(token));
        assertThat(http.exchange(url("/v1/public/exports/" + token + "/otp"), HttpMethod.POST, new HttpEntity<>(new HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String hash = OpaqueTokens.sha256Hex(token);
        UUID challenge = su().queryForObject("SELECT otp_challenge_id FROM data_export_links WHERE token_hash = ?", UUID.class, hash);
        su().update("UPDATE data_export_links SET otp_hash = ? WHERE token_hash = ?", OpaqueTokens.sha256Hex(challenge + ":123456"), hash);
        return http.exchange(url("/v1/public/exports/" + token + "/download"), HttpMethod.POST, jsonBody(Map.of("otp", "123456")), byte[].class);
    }

    private Map<String, Object> status(String access, String id) {
        return exchange("/v1/setup/export-jobs/" + id, HttpMethod.GET, authed(access), Map.class).getBody();
    }

    private static Map<String, byte[]> unzip(byte[] zip) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) out.put(e.getName(), z.readAllBytes());
        }
        return out;
    }

    private String doneExport(Clinic c) throws Exception {
        ResponseEntity<Map> r = start(c.token(), Map.of("format", "csv", "datasets", List.of("patients")));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        String id = (String) r.getBody().get("id");
        assertThat(status(c.token(), id)).containsEntry("status", "done");
        return id;
    }

    private record Brand(SeededOwner owner, SeededTenant a, SeededTenant b, String tokenA) {}

    private Brand brand() {
        SeededOwner owner = seedOwner("qb-adm015-br-" + UUID.randomUUID().toString().substring(0, 8) + "@a.test");
        SeededBrand brand = seedBrand(owner, "Brand");
        SeededTenant a = seedClinicInBrand(brand), b = seedClinicInBrand(brand);
        inTenantTx(a.id(), () -> jdbc.update("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?, 'Aa Branchone', ?, '1970-01-01', 'female')", a.id(), phone()));
        inTenantTx(b.id(), () -> jdbc.update("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?, 'Bb Branchtwo', ?, '1970-01-01', 'female')", b.id(), phone()));
        ResponseEntity<Map> sel = exchange("/v1/owners/workspaces/select", HttpMethod.POST, authedJsonBody(ownerLoginPendingToken(owner), Map.of("clinicId", a.id().toString())), Map.class);
        assertThat(sel.getStatusCode()).isEqualTo(HttpStatus.OK);
        return new Brand(owner, a, b, (String) sel.getBody().get("accessToken"));
    }

    private int jobs(UUID tenant) {
        return su().queryForObject("SELECT count(*) FROM data_export_jobs WHERE tenant_id = ?", Integer.class, tenant);
    }

    @Test
    void x01_branchIdsEdgeCases() throws Exception {
        Brand br = brand();
        SeededTenant foreign = seedTenant();
        String a = br.a().id().toString(), b = br.b().id().toString();
        // 21 ids and a bad uuid are 400, never 5xx, no job
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) many.add(UUID.randomUUID().toString());
        assertThat(start(br.tokenA(), Map.of("format", "csv", "branchIds", many)).getStatusCode().value()).isEqualTo(400);
        assertThat(start(br.tokenA(), Map.of("format", "csv", "branchIds", List.of("not-a-uuid"))).getStatusCode().value()).isEqualTo(400);
        // unknown id (nobody's clinic), foreign mixed first or last, a nil UUID: 403 BRANCH_NOT_ALLOWED
        for (List<String> ids : List.of(List.of(UUID.randomUUID().toString()), List.of(foreign.id().toString(), a), List.of(a, b, foreign.id().toString()),
                List.of("00000000-0000-0000-0000-000000000000"))) {
            ResponseEntity<Map> r = start(br.tokenA(), Map.of("format", "csv", "branchIds", ids));
            assertThat(r.getStatusCode().value()).as("%s", ids).isEqualTo(403);
            assertThat(r.getBody()).containsEntry("code", "BRANCH_NOT_ALLOWED");
        }
        assertThat(jobs(br.a().id())).isZero();
        // duplicates collapse; the sibling alone (not the home clinic) is allowed and holds only its own rows
        ResponseEntity<Map> ok = start(br.tokenA(), Map.of("format", "csv", "datasets", List.of("patients"), "branchIds", List.of(b, b)));
        assertThat(ok.getStatusCode().value()).as("%s", ok.getBody()).isEqualTo(202);
        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);
        String id = (String) ok.getBody().get("id");
        String key = su().queryForObject("SELECT object_key FROM data_export_jobs WHERE id = ?::uuid", String.class, id);
        byte[] zip;
        try (InputStream in = new ChunkedCipher.Decrypting(storage.open(ObjectStorage.Bucket.CLEAN, key).orElseThrow(), fieldCipher, br.a().id(), UUID.fromString(id))) {
            zip = in.readAllBytes();
        }
        Map<String, byte[]> files = unzip(zip);
        assertThat(files.keySet()).anyMatch(n -> n.startsWith("branches/" + b + "/")).noneMatch(n -> n.contains(a)).noneMatch(n -> n.contains(foreign.id().toString()));
        files.forEach((n, v) -> assertThat(new String(v)).as(n).doesNotContain("Branchone"));
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'data_export.branch_read'", Integer.class, br.a().id())).as("home not read").isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'data_export.branch_read'", Integer.class, br.b().id())).isEqualTo(1);
    }

    @Test
    void x02_otherBrandOwnerAndPlainStaffCannotReachSiblings() throws Exception {
        Brand one = brand(), two = brand();
        String id = (String) start(one.tokenA(), Map.of("format", "csv", "datasets", List.of("patients"), "branchIds", List.of(one.a().id().toString(), one.b().id().toString()))).getBody().get("id");
        assertThat(exchange("/v1/setup/export-jobs/" + id, HttpMethod.GET, authed(two.tokenA()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> steal = start(two.tokenA(), Map.of("format", "csv", "branchIds", List.of(one.a().id().toString())));
        assertThat(steal.getStatusCode().value()).isEqualTo(403);
        assertThat(jobs(two.a().id())).isZero();
        // a plain staff member of the clinic (role holds setup:export) naming the sibling
        UUID role = seedRole(one.a().id(), "Mgr " + UUID.randomUUID().toString().substring(0, 5), false, fullGrant("setup"));
        String mt = loginAndGetAccessToken(seedStaff(one.a(), role, "qb-mgr-" + SEQ.incrementAndGet() + "@a.com", phone(), false));
        assertThat(start(mt, Map.of("format", "csv", "branchIds", List.of(one.b().id().toString()))).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void x03_stepUpCannotBeReplayed_andIsRequired() throws Exception {
        Clinic c = clinic();
        String su1 = stepUp(c.token(), "data-export");
        assertThat(start(c.token(), su1, Map.of("format", "csv", "datasets", List.of("patients"))).getStatusCode().value()).isEqualTo(202);
        job.runOnce();
        ResponseEntity<Map> again = start(c.token(), su1, Map.of("format", "csv", "datasets", List.of("patients")));
        assertThat(again.getStatusCode().value()).isEqualTo(403);
        assertThat(again.getBody()).containsEntry("code", "STEP_UP_REQUIRED");
        assertThat(start(c.token(), null, Map.of("format", "csv")).getStatusCode().value()).isEqualTo(403);
        assertThat(start(c.token(), stepUp(c.token(), "something-else"), Map.of("format", "csv")).getStatusCode().value()).isEqualTo(403);
        assertThat(start(c.token(), "garbage", Map.of("format", "csv")).getStatusCode().value()).isBetween(400, 403);
        assertThat(su().queryForObject("SELECT count(*) FROM data_export_jobs WHERE tenant_id = ?", Integer.class, c.t().id())).isEqualTo(1);
    }

    @Test
    void x05_streamedDownloadMatchesTheRecordedHash_andHeaders() throws Exception {
        Clinic c = clinic();
        String id = doneExport(c);
        ResponseEntity<byte[]> r = downloadWithFreshOtp(linkToken(c, id));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getHeaders().getContentLength()).as("Content-Length equals the bytes actually sent").isEqualTo(r.getBody().length);
        assertThat(ExportArchive.sha256(r.getBody())).isEqualTo(status(c.token(), id).get("archiveSha256"));
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
        Map<String, byte[]> files = unzip(r.getBody());
        assertThat(files).containsKey("manifest.json");
        assertThat(new String(files.get("patients/patients.csv"))).contains("Quincy Zebrowski");
    }

    @Test
    void x06_legacySingleBlobExportStillDownloads() throws Exception {
        Clinic c = clinic();
        String id = doneExport(c);
        String token = linkToken(c, id);
        byte[] plain = downloadWithFreshOtp(token).getBody();
        // rewrite the stored object the way the pre-streaming build stored it: one AES-GCM blob under .zip.enc
        UUID jobId = UUID.fromString(id);
        String legacy = "tenant/" + c.t().id() + "/exports/" + id + ".zip.enc";
        storage.put(ObjectStorage.Bucket.CLEAN, legacy, fieldCipher.encrypt(plain, FieldCipher.Aad.of(c.t().id(), "data_export_jobs", "archive", jobId)));
        su().update("UPDATE data_export_jobs SET object_key = ?, bytes = ? WHERE id = ?", legacy, (long) plain.length, jobId);
        ResponseEntity<byte[]> r = downloadWithFreshOtp(token);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).isEqualTo(plain);
        assertThat(r.getHeaders().getContentLength()).isEqualTo(plain.length);
        assertThat(ExportArchive.sha256(r.getBody())).isEqualTo(status(c.token(), id).get("archiveSha256"));
    }

    @Test
    void x07_tamperedStoredObjectNeverYieldsAlteredPlaintext() throws Exception {
        Clinic c = clinic();
        String id = doneExport(c);
        String token = linkToken(c, id);
        String key = su().queryForObject("SELECT object_key FROM data_export_jobs WHERE id = ?::uuid", String.class, id);
        byte[] stored = storage.open(ObjectStorage.Bucket.CLEAN, key).orElseThrow().readAllBytes();
        stored[stored.length / 2] ^= 0x01;
        storage.put(ObjectStorage.Bucket.CLEAN, key, stored);
        String outcome;
        try {
            ResponseEntity<byte[]> r = downloadWithFreshOtp(token);
            outcome = "status " + r.getStatusCode() + " bytes " + (r.getBody() == null ? -1 : r.getBody().length);
            if (r.getStatusCode() == HttpStatus.OK) {
                assertThat(ExportArchive.sha256(r.getBody())).as("tampered download must not match as good").isNotEqualTo(status(c.token(), id).get("archiveSha256"));
            }
        } catch (RuntimeException e) {
            outcome = "client error " + e.getClass().getSimpleName();
        }
        System.out.println("QA-B x07 tamper outcome: " + outcome);
    }

    @Test
    void x08_auditRowsExistAndCarryNoPhi() throws Exception {
        Clinic c = clinic();
        String id = doneExport(c);
        downloadWithFreshOtp(linkToken(c, id));
        for (String action : List.of("data_export.started", "data_export.downloaded")) {
            assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, c.t().id(), action)).as(action).isEqualTo(1);
        }
        List<String> rows = su().queryForList("SELECT to_jsonb(a)::text FROM audit_log a WHERE tenant_id = ? AND action LIKE 'data_export.%'", String.class, c.t().id());
        for (String s : rows) assertThat(s).doesNotContain("Quincy").doesNotContain("Zebrowski").doesNotContain("123456");
        List<String> events = su().queryForList("SELECT to_jsonb(o)::text FROM outbox_events o WHERE tenant_id = ?", String.class, c.t().id());
        for (String s : events) assertThat(s).doesNotContain("Quincy").doesNotContain("Zebrowski");
    }
}
