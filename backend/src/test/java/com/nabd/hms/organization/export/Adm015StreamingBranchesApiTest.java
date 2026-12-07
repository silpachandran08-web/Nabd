package com.nabd.hms.organization.export;

import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.shared.files.ObjectStorage;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADM-015 closing the gap: the archive streams (temp file, framed encryption, nothing held whole in memory) and an export can cover
 * every branch the brand's owner owns, each read under that branch's own tenant scope. The 2 GB / 30 min figure is not run on the
 * laptop: the scaled test measures the archive + encryption throughput and the rest is arithmetic (see the sprint report).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm015StreamingBranchesApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired DataExportJob job;
    @Autowired FieldCipher fieldCipher;
    @Autowired ObjectStorage storage;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private String stepUp(String access) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", "data-export");
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> start(String token, Map<String, Object> body) throws Exception {
        return exchange("/v1/setup/export-jobs", HttpMethod.POST, authedJsonBodyWithHeader(token, "X-Step-Up-Token", stepUp(token), body), Map.class);
    }

    private void patients(UUID tenant, String... names) {
        inTenantTx(tenant, () -> {
            for (String n : names) {
                jdbc.update("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?, '1970-01-01', 'female')", tenant, n,
                        "+9197" + (10000000 + new Random().nextInt(89999999)));
            }
        });
    }

    private static Map<String, byte[]> unzip(InputStream zip) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(zip)) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                out.put(e.getName(), z.readAllBytes());
            }
        }
        return out;
    }

    private static String text(Map<String, byte[]> files, String name) {
        return new String(files.get(name), StandardCharsets.UTF_8);
    }

    @Test
    void anExportCoversEveryBranchTheOwnerOwns_eachReadInItsOwnScope_andNeverAnotherClinic() throws Exception {
        SeededOwner owner = seedOwner("adm015-br-" + UUID.randomUUID().toString().substring(0, 8) + "@a.test");
        SeededBrand brand = seedBrand(owner, "Brand");
        SeededTenant a = seedClinicInBrand(brand);
        SeededTenant b = seedClinicInBrand(brand);
        SeededTenant foreign = seedTenant();
        patients(a.id(), "Asha Rao", "Bala Iyer");
        patients(b.id(), "Branch Bee One", "Branch Bee Two", "Branch Bee Three");
        patients(foreign.id(), "Foreign Fiona");
        ResponseEntity<Map> sel = exchange("/v1/owners/workspaces/select", HttpMethod.POST,
                authedJsonBody(ownerLoginPendingToken(owner), Map.of("clinicId", a.id().toString())), Map.class);
        assertThat(sel.getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = (String) sel.getBody().get("accessToken");

        // a clinic of another brand, alone or with an owned branch, is refused and nothing is started
        for (List<String> ids : List.of(List.of(foreign.id().toString()), List.of(a.id().toString(), foreign.id().toString()))) {
            ResponseEntity<Map> no = start(token, Map.of("format", "csv", "datasets", List.of("patients"), "branchIds", ids));
            assertThat(no.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(no.getBody()).containsEntry("code", "BRANCH_NOT_ALLOWED");
        }
        assertThat(su().queryForObject("SELECT count(*) FROM data_export_jobs WHERE tenant_id = ?", Integer.class, a.id())).isZero();

        ResponseEntity<Map> ok = start(token, Map.of("format", "csv", "datasets", List.of("patients"), "branchIds", List.of(a.id().toString(), b.id().toString())));
        assertThat(ok.getStatusCode()).as(String.valueOf(ok.getBody())).isEqualTo(HttpStatus.ACCEPTED);
        String id = (String) ok.getBody().get("id");
        assertThat(job.runOnce()).isGreaterThanOrEqualTo(1);

        Map<String, Object> status = exchange("/v1/setup/export-jobs/" + id, HttpMethod.GET, authed(token), Map.class).getBody();
        assertThat(status).containsEntry("status", "done");
        assertThat(((List<Map<String, Object>>) status.get("datasets")).get(0)).containsEntry("rows", 2 + 3 + 0 * 1); // patients table rows over both branches
        String key = su().queryForObject("SELECT object_key FROM data_export_jobs WHERE id = ?::uuid", String.class, id);
        assertThat(key).endsWith(".zip.encs");
        Map<String, byte[]> files;
        try (InputStream in = new ChunkedCipher.Decrypting(storage.open(ObjectStorage.Bucket.CLEAN, key).orElseThrow(), fieldCipher, a.id(), UUID.fromString(id))) {
            byte[] zip = in.readAllBytes();
            assertThat(ExportArchive.sha256(zip)).isEqualTo(status.get("archiveSha256"));
            files = unzip(new ByteArrayInputStream(zip));
        }
        assertThat(text(files, "branches/" + a.id() + "/patients/patients.csv").split("\r\n")).hasSize(1 + 2);
        String bCsv = text(files, "branches/" + b.id() + "/patients/patients.csv");
        assertThat(bCsv.split("\r\n")).hasSize(1 + 3);
        assertThat(bCsv).contains("Branch Bee Two").doesNotContain("Asha Rao");
        assertThat(files.keySet()).noneMatch(n -> n.contains(foreign.id().toString()));
        files.values().forEach(v -> assertThat(new String(v, StandardCharsets.UTF_8)).doesNotContain("Foreign Fiona"));
        Map<String, Object> manifest = objectMapper.readValue(files.get("manifest.json"), Map.class);
        Map<String, Map<String, Map<String, Number>>> byBranch = (Map) manifest.get("branches");
        assertThat(byBranch.get(a.id().toString()).get("patients").get("patients").longValue()).isEqualTo(2);
        assertThat(byBranch.get(b.id().toString()).get("patients").get("patients").longValue()).isEqualTo(3);
        for (Map<String, Object> f : (List<Map<String, Object>>) manifest.get("files")) {
            assertThat(ExportArchive.sha256(files.get((String) f.get("file")))).as((String) f.get("file")).isEqualTo(f.get("sha256"));
        }
        // the branch it read from has its own audit row; the owner's clinic has the start
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'data_export.branch_read'", Integer.class, b.id())).isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'data_export.branch_read'", Integer.class, foreign.id())).isZero();
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'data_export.started'", Integer.class, a.id())).isEqualTo(1);
        // the start audit names the branch scope (ids only)
        String scope = su().queryForObject("SELECT after->>'branchScope' FROM audit_log WHERE tenant_id = ? AND action = 'data_export.started'", String.class, a.id());
        assertThat(scope).contains(a.id().toString(), b.id().toString()).doesNotContain(foreign.id().toString());
        // cross-tenant: the job row itself is invisible from the branch
        assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM data_export_jobs", Integer.class))).isZero();
    }

    private byte[] random(int n) {
        byte[] b = new byte[n];
        new Random(7).nextBytes(b);
        return b;
    }

    @Test
    void framedEncryptionRoundTripsPastFrameBoundaries_andRefusesTruncationAndReordering() throws Exception {
        UUID tenant = UUID.randomUUID(), jobId = UUID.randomUUID();
        for (int size : new int[]{0, 1, ChunkedCipher.FRAME, ChunkedCipher.FRAME + 1, 2 * ChunkedCipher.FRAME + 12345}) {
            byte[] plain = random(size);
            ByteArrayOutputStream enc = new ByteArrayOutputStream();
            try (OutputStream o = new ChunkedCipher.Encrypting(enc, fieldCipher, tenant, jobId)) {
                o.write(plain, 0, size / 2);
                o.write(plain, size / 2, size - size / 2);
            }
            assertThat(new ChunkedCipher.Decrypting(new ByteArrayInputStream(enc.toByteArray()), fieldCipher, tenant, jobId).readAllBytes()).as("size " + size).isEqualTo(plain);
        }
        byte[] plain = random(2 * ChunkedCipher.FRAME + 5);
        ByteArrayOutputStream enc = new ByteArrayOutputStream();
        try (OutputStream o = new ChunkedCipher.Encrypting(enc, fieldCipher, tenant, jobId)) {
            o.write(plain);
        }
        List<byte[]> frames = new ArrayList<>(); // [len][blob] x n
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(enc.toByteArray()));
        while (in.available() > 0) {
            int len = in.readInt();
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            new java.io.DataOutputStream(f).writeInt(len);
            f.write(in.readNBytes(len));
            frames.add(f.toByteArray());
        }
        assertThat(frames).hasSize(3);
        assertThatThrownBy(() -> new ChunkedCipher.Decrypting(new ByteArrayInputStream(join(frames.get(0), frames.get(1))), fieldCipher, tenant, jobId).readAllBytes()).isInstanceOf(RuntimeException.class); // cut short
        assertThatThrownBy(() -> new ChunkedCipher.Decrypting(new ByteArrayInputStream(join(frames.get(1), frames.get(0), frames.get(2))), fieldCipher, tenant, jobId).readAllBytes()).isInstanceOf(RuntimeException.class); // reordered
        assertThatThrownBy(() -> new ChunkedCipher.Decrypting(new ByteArrayInputStream(enc.toByteArray()), fieldCipher, tenant, UUID.randomUUID()).readAllBytes()).isInstanceOf(RuntimeException.class); // other job
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    /** Scaled stand-in for the 2 GB acceptance run: 300,000 rows (about 40 MB) through archive, framed encryption and decryption. */
    @Test
    void aLargeTableStreamsThroughArchiveAndCipher_withCountsAndShaMatchingTheBytes() throws Exception {
        Path zipFile = Files.createTempFile("adm015-scaled-", ".zip");
        Path encFile = Files.createTempFile("adm015-scaled-", ".enc");
        try {
            long t0 = System.nanoTime();
            int rows = 300_000;
            ExportArchive archive;
            try (OutputStream out = Files.newOutputStream(zipFile)) {
                archive = new ExportArchive(out);
                archive.csv("big/t.csv", sink -> {
                    sink.header(List.of("id", "name", "note"));
                    for (int i = 0; i < rows; i++) {
                        sink.row(List.of(i, "Patient " + i, "line, with \"quotes\" and a note that keeps the row a realistic width " + i));
                    }
                });
                archive.finish("{}");
            }
            assertThat(archive.entries()).hasSize(1);
            assertThat(archive.entries().get(0).rows()).isEqualTo(rows);
            UUID tenant = UUID.randomUUID(), jobId = UUID.randomUUID();
            try (InputStream in = Files.newInputStream(zipFile); OutputStream out = new ChunkedCipher.Encrypting(Files.newOutputStream(encFile), fieldCipher, tenant, jobId)) {
                in.transferTo(out);
            }
            String sha;
            long lines = 0;
            try (ZipInputStream z = new ZipInputStream(new ChunkedCipher.Decrypting(Files.newInputStream(encFile), fieldCipher, tenant, jobId))) {
                z.getNextEntry();
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[1 << 16];
                for (int n; (n = z.read(buf)) > 0; ) {
                    md.update(buf, 0, n);
                    for (int i = 0; i < n; i++) {
                        if (buf[i] == '\n') {
                            lines++;
                        }
                    }
                }
                sha = java.util.HexFormat.of().formatHex(md.digest());
            }
            assertThat(lines).isEqualTo(rows + 1L);
            assertThat(sha).isEqualTo(archive.entries().get(0).sha256());
            double mb = Files.size(zipFile) / 1_048_576.0, secs = (System.nanoTime() - t0) / 1e9;
            System.out.printf("ADM-015 scaled run: %.1f MB zip, %.1f s write+encrypt+decrypt, %.1f MB/s%n", mb, secs, mb / secs);
        } finally {
            Files.deleteIfExists(zipFile);
            Files.deleteIfExists(encFile);
        }
    }
}
