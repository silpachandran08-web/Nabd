package com.nabd.hms.platform.provisioning;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.organization.api.SeriesAllocator;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLT-025: a branch gets its own gapless series with the branch prefix (two concurrent issues), the owner sets group or own GSTIN
 * per branch (state check, series in use), the owner's all-branches summary reads rollups only, in under 2 s, and a branch-A staff
 * member without owner rights gets nothing of branch B. A price change at one branch leaves the other's unchanged.
 */
class Plt025BranchBillingApiTest extends ApiTestBase {

    @Autowired JwtEncoder encoder;
    @Autowired SeriesAllocator allocator;
    @Autowired ClinicClock clock;

    private record Owned(SeededOwner owner, SeededBrand brand, SeededTenant clinic, String token) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String tag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String phone() {
        return "+9195" + (10000000 + (int) (Math.random() * 8999999));
    }

    private Owned owned() {
        SeededOwner owner = seedOwner("owner-" + tag() + "@plt025.test");
        SeededBrand brand = seedBrand(owner, "Brand " + tag());
        SeededTenant clinic = seedClinicInBrand(brand);
        return new Owned(owner, brand, clinic, workspace(owner, clinic.id()));
    }

    private String workspace(SeededOwner owner, UUID clinicId) {
        ResponseEntity<Map> r = exchange("/v1/owners/workspaces/select", HttpMethod.POST,
                authedJsonBody(ownerLoginPendingToken(owner), Map.of("clinicId", clinicId.toString())), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return (String) r.getBody().get("accessToken");
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .id(UUID.randomUUID().toString()).subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid"))
                .claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    /** Adds a branch through the owner's API and waits for the provisioning job; returns the new tenant id. */
    private UUID addBranch(Owned o, String code) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("name", "Branch " + code, "branchCode", code, "address", "12 Synthetic Road " + code,
                "timezone", "Asia/Kolkata", "copyFromTenantId", o.clinic().id().toString(), "copy", List.of("charges")));
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(o.token());
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        h.set("X-Step-Up-Token", stepUp(o.token(), "branch-add:" + code.toLowerCase()));
        ResponseEntity<Map> r = exchange("/v1/owner/branches", HttpMethod.POST, new HttpEntity<>(objectMapper.writeValueAsString(body), h), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.ACCEPTED);
        UUID job = UUID.fromString((String) r.getBody().get("provisioningJobId"));
        String status = null;
        for (int i = 0; i < 300; i++) {
            status = jdbc.queryForObject("SELECT status FROM master.provisioning_jobs WHERE id = ?", String.class, job);
            if (List.of("done", "failed", "rolled_back").contains(status)) break;
            Thread.sleep(100);
        }
        assertThat(status).isEqualTo("done");
        return UUID.fromString((String) r.getBody().get("branchTenantId"));
    }

    private String fy(UUID tenant) {
        LocalDate d = clock.today(tenant);
        int y = d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1;
        return String.format("%02d-%02d", y % 100, (y + 1) % 100);
    }

    private ResponseEntity<Map> billing(String token, UUID branch, Map<String, Object> body) {
        return exchange("/v1/organization/branches/" + branch + "/billing-settings", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    /** The group registration: the source clinic bills through a Karnataka (29) GSTIN of the owner's legal entity. */
    private UUID groupRegistration(Owned o, String gstin) {
        UUID legal = UUID.randomUUID();
        UUID reg = UUID.randomUUID();
        su().update("INSERT INTO legal_entities (id, owner_id, name, entity_type) VALUES (?, ?, 'LE', 'company')", legal, o.owner().id());
        su().update("INSERT INTO tax_registrations (id, legal_entity_id, jurisdiction_code, gstin_or_vat_no, registered) VALUES (?, ?, 'IN', ?, true)", reg, legal, gstin);
        su().update("UPDATE tenants SET tax_registration_id = ? WHERE id = ?", reg, o.clinic().id());
        return reg;
    }

    // AC1 (+ gapless under concurrency): the branch's invoices carry its prefix, only it uses them, and two concurrent issues get 1 and 2.
    @Test
    void newBranchGetsItsOwnGaplessSeriesWithBranchPrefix_underTwoConcurrentIssues() throws Exception {
        Owned o = owned();
        UUID branch = addBranch(o, "BLR2");
        String prefix = "BLR2-" + fy(branch) + "-";
        Map<String, Object> row = inTenantTx(branch, () -> jdbc.queryForMap("SELECT prefix, prefix_pattern, pad FROM invoice_series WHERE tenant_id = ? AND kind = 'invoice'", branch));
        assertThat(row).containsEntry("prefix", prefix).containsEntry("prefix_pattern", "BLR2-{FY}-").containsEntry("pad", 5);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<String> issue = () -> {
            go.await();
            return inTenantTx(branch, () -> allocator.allocate(SeriesAllocator.Kind.INVOICE).formatted());
        };
        Future<String> f1 = pool.submit(issue);
        Future<String> f2 = pool.submit(issue);
        go.countDown();
        assertThat(new TreeSet<>(List.of(f1.get(), f2.get()))).containsExactly(prefix + "00001", prefix + "00002");
        pool.shutdown();
        // a rolled-back issue gives its number back: the next one is 3, not 4
        try {
            inTenantTx(branch, () -> {
                allocator.allocate(SeriesAllocator.Kind.INVOICE);
                throw new IllegalStateException("rollback");
            });
        } catch (IllegalStateException expected) {
            // the issuing transaction failed after taking the number
        }
        assertThat(inTenantTx(branch, () -> allocator.allocate(SeriesAllocator.Kind.INVOICE).formatted())).isEqualTo(prefix + "00003");
        // the source clinic keeps its own series, with no branch prefix
        assertThat(inTenantTx(o.clinic().id(), () -> allocator.allocate(SeriesAllocator.Kind.INVOICE).formatted())).isEqualTo("INV-" + fy(o.clinic().id()) + "-000001");
    }

    // AC1 (GSTIN half) + AC6: group GSTIN of the same state, group GSTIN refused for another state, own GSTIN of that state; owner only; series in use.
    @Test
    void ownerSetsBranchGstin_groupGstinIsRefusedForAnotherState_ownGstinMustMatchState_usedSeriesIsFixed() throws Exception {
        Owned o = owned();
        UUID group = groupRegistration(o, "29ABCDE1234F1Z5");
        UUID blr = addBranch(o, "BLR2");
        UUID chn = addBranch(o, "CHN1");

        ResponseEntity<Map> ok = billing(o.token(), blr, Map.of("taxMode", "group", "stateCode", "29"));
        assertThat(ok.getStatusCode()).as(String.valueOf(ok.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT tax_registration_id FROM tenants WHERE id = ?", UUID.class, blr)).isEqualTo(group);
        assertThat(inTenantTx(blr, () -> jdbc.queryForObject("SELECT tax_registration_id FROM invoice_series WHERE tenant_id = ? AND kind = 'invoice'", UUID.class, blr))).isEqualTo(group);

        ResponseEntity<Map> blocked = billing(o.token(), chn, Map.of("taxMode", "group", "stateCode", "33"));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(blocked.getBody().get("type")).asString().endsWith("STATE_GSTIN_REQUIRED");
        assertThat(su().queryForObject("SELECT tax_registration_id FROM tenants WHERE id = ?", UUID.class, chn)).isNull(); // nothing changed

        ResponseEntity<Map> wrongState = billing(o.token(), chn, Map.of("taxMode", "own", "stateCode", "33", "gstin", "29ABCDE1234F1Z5"));
        assertThat(wrongState.getBody().get("type")).asString().endsWith("GSTIN_STATE_MISMATCH");
        assertThat(billing(o.token(), chn, Map.of("taxMode", "own", "stateCode", "33")).getBody().get("type")).asString().endsWith("GSTIN_REQUIRED");
        ResponseEntity<Map> own = billing(o.token(), chn, Map.of("taxMode", "own", "stateCode", "33", "gstin", "33ABCDE1234F1Z5"));
        assertThat(own.getStatusCode()).as(String.valueOf(own.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(su().queryForObject("SELECT r.gstin_or_vat_no FROM tenants t JOIN tax_registrations r ON r.id = t.tax_registration_id WHERE t.id = ?", String.class, chn))
                .isEqualTo("33ABCDE1234F1Z5");
        assertThat(su().queryForObject("SELECT branch_state_code FROM tenants WHERE id = ?", String.class, chn)).isEqualTo("33");

        // once a number is issued the registration is fixed
        inTenantTx(chn, () -> allocator.allocate(SeriesAllocator.Kind.INVOICE));
        ResponseEntity<Map> used = billing(o.token(), chn, Map.of("taxMode", "own", "stateCode", "27", "gstin", "27ABCDE1234F1Z5"));
        assertThat(used.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(used.getBody().get("type")).asString().endsWith("SERIES_IN_USE");
        assertThat(su().queryForObject("SELECT branch_state_code FROM tenants WHERE id = ?", String.class, chn)).isEqualTo("33"); // rolled back

        // not the owner: a manager is refused; another owner cannot touch this brand's branch
        UUID src = o.clinic().id();
        SeededStaff manager = seedStaff(o.clinic(), seedRole(src, "Manager", false, fullGrant("setup")), "mgr-" + tag() + "@plt025.test", phone(), false);
        ResponseEntity<Map> byManager = billing(loginAndGetAccessToken(manager), blr, Map.of("taxMode", "group", "stateCode", "29"));
        assertThat(byManager.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(byManager.getBody().get("type")).asString().endsWith("NOT_OWNER");
        Owned stranger = owned();
        assertThat(billing(stranger.token(), blr, Map.of("taxMode", "group", "stateCode", "29")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private void rollup(UUID tenant, LocalDate day, int visits, int noShows, String billed, String tax, int flowN, int waitS) {
        su().update("INSERT INTO tenant_daily_metrics (tenant_id, day, visits, no_shows, billed, tax, currency, flow_n, wait_p50_s) VALUES (?,?,?,?,?,?,'INR',?,?)",
                tenant, java.sql.Date.valueOf(day), visits, noShows, new BigDecimal(billed), new BigDecimal(tax), flowN, waitS);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> summary(String token, String query) {
        ResponseEntity<Map> r = exchange("/v1/owner/branches/summary" + query, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    // AC3 + AC4 + AC10 (range half): yesterday per branch plus the total from rollups in under 2 s; a branch-A non-owner gets nothing of branch B.
    @Test
    @SuppressWarnings("unchecked")
    void ownerSummaryCombinesBranchRollups_underTwoSeconds_andABranchAStaffMemberSeesNothingOfBranchB() throws Exception {
        Owned o = owned();
        UUID b2 = addBranch(o, "BLR2");
        UUID b3 = addBranch(o, "BLR3");
        LocalDate yesterday = clock.today(o.clinic().id()).minusDays(1);
        rollup(o.clinic().id(), yesterday, 40, 4, "20000.000", "0.000", 30, 600);
        rollup(b2, yesterday, 20, 2, "9000.500", "500.500", 10, 1200);
        rollup(b3, yesterday, 5, 1, "1000.000", "0.000", 0, 0);
        rollup(o.clinic().id(), yesterday.minusDays(3), 10, 0, "1000.000", "0.000", 10, 300); // inside d7, outside today

        long t0 = System.nanoTime();
        Map<String, Object> s = summary(o.token(), "");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(s.get("date")).isEqualTo(yesterday.toString());
        List<Map<String, Object>> rows = (List<Map<String, Object>>) s.get("branches");
        assertThat(rows).hasSize(3);
        Map<String, Object> a = rows.stream().filter(r -> o.clinic().id().toString().equals(r.get("tenantId"))).findFirst().orElseThrow();
        Map<String, Object> b = rows.stream().filter(r -> b2.toString().equals(r.get("tenantId"))).findFirst().orElseThrow();
        assertThat(a).containsEntry("visits", 40).containsEntry("noShows", 4).containsEntry("revenueMinor", 2000000).containsEntry("currency", "INR").containsEntry("medianWaitMin", 10);
        assertThat(b).containsEntry("revenueMinor", 850000).containsEntry("medianWaitMin", 20).containsEntry("label", "Branch BLR2");
        Map<String, Object> total = (Map<String, Object>) s.get("total");
        assertThat(total).containsEntry("visits", 65).containsEntry("noShows", 7).containsEntry("revenueMinor", 2000000 + 850000 + 100000)
                .containsEntry("medianWaitMin", 13); // (600*30 + 1200*10) / 40 s = 750 s
        assertThat(ms).as("owner summary, ms (3 branches, in-process)").isLessThan(2000);

        Map<String, Object> week = summary(o.token(), "?range=d7&date=" + yesterday);
        assertThat(((Map<String, Object>) week.get("total")).get("visits")).isEqualTo(75);
        assertThat(week.get("from")).isEqualTo(yesterday.minusDays(6).toString());
        assertThat(exchange("/v1/owner/branches/summary?range=d9", HttpMethod.GET, authed(o.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // the owner signed in to branch B sees the same brand
        assertThat(((List<?>) summary(workspace(o.owner(), b2), "").get("branches"))).hasSize(3);

        // AC4: a manager at branch A with reports rights but no owner role is refused and the body names no branch
        UUID src = o.clinic().id();
        SeededStaff reports = seedStaff(o.clinic(), seedRole(src, "Reports Reader", false, fullGrant("reports")), "rep-" + tag() + "@plt025.test", phone(), false);
        ResponseEntity<Map> denied = exchange("/v1/owner/branches/summary", HttpMethod.GET, authed(loginAndGetAccessToken(reports)), Map.class);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(denied.getBody().get("type")).asString().endsWith("owner-required");
        assertThat(String.valueOf(denied.getBody())).doesNotContain(b2.toString()).doesNotContain("Branch BLR2");
        // another brand's owner sees only their own clinic
        Owned other = owned();
        List<Map<String, Object>> theirs = (List<Map<String, Object>>) summary(other.token(), "").get("branches");
        assertThat(theirs).extracting(r -> r.get("tenantId")).containsExactly(other.clinic().id().toString());
    }

    // AC5: a price change at one branch leaves the other branch's price unchanged (per-tenant charge catalogue).
    @Test
    @SuppressWarnings("unchecked")
    void priceChangeAtBranchAKeepsBranchBUnchanged() throws Exception {
        Owned o = owned();
        UUID b2 = addBranch(o, "BLR2");
        UUID a = o.clinic().id();
        inTenantTx(a, () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount) VALUES (?, 'CONSX', 'Consultation', 'Consultation', 500)", a));
        inTenantTx(b2, () -> jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount) VALUES (?, 'CONSX', 'Consultation', 'Consultation', 500)", b2));
        String tokenB = workspace(o.owner(), b2);
        List<Map<String, Object>> chargesA = exchange("/v1/setup/charges", HttpMethod.GET, authed(o.token()), List.class).getBody();
        String id = chargesA.stream().filter(c -> "CONSX".equals(c.get("code"))).map(c -> (String) c.get("id")).findFirst().orElseThrow();
        ResponseEntity<Map> patched = exchange("/v1/setup/charges/" + id, HttpMethod.PATCH, authedJsonBody(o.token(), Map.of("code", "CONSX", "name", "Consultation",
                "category", "Consultation", "baseAmount", 650, "active", true, "effectiveFrom", clock.today(a).toString())), Map.class);
        assertThat(patched.getStatusCode()).as(String.valueOf(patched.getBody())).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> chargesB = exchange("/v1/setup/charges", HttpMethod.GET, authed(tokenB), List.class).getBody();
        assertThat(new BigDecimal(String.valueOf(chargesB.stream().filter(c -> "CONSX".equals(c.get("code"))).findFirst().orElseThrow().get("baseAmount")))).isEqualByComparingTo("500");
        assertThat(inTenantTx(a, () -> jdbc.queryForObject("SELECT base_amount FROM charge_catalogue WHERE tenant_id = ? AND code = 'CONSX'", BigDecimal.class, a))).isEqualByComparingTo("650");
    }

    // AC10 (static half): the combined view holds no SQL of its own and reads rollup rows only through FlowOverviewRepository.days.
    @Test
    void ownerSummaryReadsRollupTablesOnly() throws IOException {
        Path dir = Path.of("src/main/java/com/nabd/hms/reports");
        String service = Files.readString(dir.resolve("OwnerBranchSummaryService.java"));
        assertThat(service.lines().filter(l -> !l.trim().startsWith("*") && !l.trim().startsWith("//")).reduce("", (x, y) -> x + y + "\n"))
                .doesNotContain("SELECT").doesNotContain("queue_entries").doesNotContain("invoices").doesNotContain("ReportsRepository").doesNotContain("JdbcTemplate");
        assertThat(service).contains("rollups.days(");
        String repo = Files.readString(dir.resolve("FlowOverviewRepository.java"));
        assertThat(repo).contains("FROM tenant_daily_metrics WHERE tenant_id = ? AND day >= ? AND day <= ?");
    }
}
