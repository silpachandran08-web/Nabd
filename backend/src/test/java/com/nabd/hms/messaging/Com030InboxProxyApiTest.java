package com.nabd.hms.messaging;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-030/031/032: the Core /v1/inbox proxy. inbox:view reads, inbox:edit acts; every action is audited without the text; Comms codes reach the screen. */
class Com030InboxProxyApiTest extends S16E16FakeServicesBase {

    private record Clinic(SeededTenant tenant, String viewer, String editor, String none, UUID editorId) {
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        UUID viewRole = seedRole(t.id(), "InboxView", false, new ModuleGrant("inbox", true, false, false, false, false, false, false));
        UUID editRole = seedRole(t.id(), "InboxEdit", false, new ModuleGrant("inbox", true, false, true, false, false, false, false));
        UUID noneRole = seedRole(t.id(), "Clinical", false, fullGrant("patients"));
        SeededStaff v = seedStaff(t, viewRole, "v" + t.slug() + "@a.com", "+9195" + (10000000 + (int) (Math.random() * 89999999)), false);
        SeededStaff e = seedStaff(t, editRole, "e" + t.slug() + "@a.com", "+9194" + (10000000 + (int) (Math.random() * 89999999)), false);
        SeededStaff n = seedStaff(t, noneRole, "n" + t.slug() + "@a.com", "+9193" + (10000000 + (int) (Math.random() * 89999999)), false);
        return new Clinic(t, loginAndGetAccessToken(v), loginAndGetAccessToken(e), loginAndGetAccessToken(n), e.id());
    }

    private ResponseEntity<Map> post(String path, String token, Map<String, Object> body) {
        HttpHeaders h = authed(token).getHeaders();
        HttpHeaders hh = new HttpHeaders();
        hh.putAll(h);
        hh.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange(path, HttpMethod.POST, new HttpEntity<>(body, hh), Map.class);
    }

    @Test
    void viewReadsEditActsAndNeitherIsRefusedByDefault() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        INBOX_SEEN.clear();
        COMMS_SEEN.clear();
        ResponseEntity<Map> list = exchange("/v1/inbox/threads?filter=all", HttpMethod.GET, authed(c.viewer()), Map.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<?, ?> row = (Map<?, ?>) ((List<?>) list.getBody().get("items")).get(0);
        assertThat(row.get("optedOut")).isEqualTo(true); // COM-002: the opt-out flag reaches the screen
        assertThat(row.containsKey("surprise")).isFalse();
        assertThat(exchange("/v1/inbox/threads/" + thread + "/messages", HttpMethod.GET, authed(c.viewer()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/inbox/assignees", HttpMethod.GET, authed(c.viewer()), List.class).getBody()).hasSize(1);
        // view-only may not act
        assertThat(post("/v1/inbox/threads/" + thread + "/replies", c.viewer(), Map.of("text", "hi")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/inbox/templates", HttpMethod.GET, authed(c.viewer()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // no inbox grant at all
        assertThat(exchange("/v1/inbox/threads", HttpMethod.GET, authed(c.none()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/inbox/threads", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(INBOX_SEEN).noneMatch(x -> x.startsWith("POST"));
        assertThat(COMMS_SEEN).filteredOn(x -> x.contains("/inbox/threads")).allMatch(x -> x.endsWith("tenant=" + c.tenant().id()));
    }

    @Test
    void aReplyIsAuditedWithAHashNotTheTextAndTheStaffIdIsForwarded() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        INBOX_SEEN.clear();
        ResponseEntity<Map> r = post("/v1/inbox/threads/" + thread + "/replies", c.editor(), Map.of("text", "rash after peel", "smuggled", "x"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(INBOX_SEEN).anyMatch(x -> x.startsWith("POST") && x.contains("/replies") && x.contains("staff=" + c.editorId()) && !x.contains("smuggled"));
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        List<Map<String, Object>> rows = su.queryForList("SELECT after::text AS a FROM audit_log WHERE tenant_id = ? AND action = 'inbox.reply'", c.tenant().id());
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("a").toString()).contains("textSha256").doesNotContain("rash");
        // PHI read is logged for the thread read
        exchange("/v1/inbox/threads/" + thread + "/messages", HttpMethod.GET, authed(c.editor()), Map.class);
        assertThat(su.queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND patient_id = ?", Integer.class, c.tenant().id(), INBOX_PATIENT)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void aCommsRefusalKeepsItsCodeAndCreatesNoAuditRow() {
        Clinic c = clinic();
        ResponseEntity<Map> r = post("/v1/inbox/threads/" + UUID.randomUUID() + "/replies", c.editor(), Map.of("text", "CLOSED window"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(r.getBody())).contains("SESSION_WINDOW_CLOSED");
        assertThat(new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'inbox.reply'", Integer.class, c.tenant().id())).isZero();
    }
}
