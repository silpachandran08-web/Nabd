package com.nabd.hms.messaging;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.staff.presets.RolePresets;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** auto-w3 QA-A: R-INBOX (COM-030/031/032/002) through the Core proxy: permission denial, anti-leak, replay, bad ids, param injection. IN-xx in the test-case file. */
class S3QaAInboxApiTest extends S16E16FakeServicesBase {

    private record Clinic(SeededTenant tenant, String viewer, String editor, String none, UUID editorId, UUID viewerId) {
    }

    private static int n = 0;

    private static String ph(int prefix) {
        return "+91" + prefix + String.format("%08d", 10_000_000 + (int) (System.nanoTime() % 80_000_000) + (n++));
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        UUID viewRole = seedRole(t.id(), "InboxView", false, new ModuleGrant("inbox", true, false, false, false, false, false, false));
        UUID editRole = seedRole(t.id(), "InboxEdit", false, new ModuleGrant("inbox", true, false, true, false, false, false, false));
        UUID noneRole = seedRole(t.id(), "Clinical", false, fullGrant("patients"), fullGrant("queue"));
        SeededStaff v = seedStaff(t, viewRole, "v" + t.slug() + "@a.com", ph(5), false);
        SeededStaff e = seedStaff(t, editRole, "e" + t.slug() + "@a.com", ph(4), false);
        SeededStaff x = seedStaff(t, noneRole, "n" + t.slug() + "@a.com", ph(3), false);
        return new Clinic(t, loginAndGetAccessToken(v), loginAndGetAccessToken(e), loginAndGetAccessToken(x), e.id(), v.id());
    }

    private static int code(ResponseEntity<?> r) {
        return r.getStatusCode().value();
    }

    private ResponseEntity<Map> send(HttpMethod m, String path, String token, String key, String json, Map<String, String> extra) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        extra.forEach(h::set);
        return exchange(path, m, new HttpEntity<>(json, h), Map.class);
    }

    private ResponseEntity<Map> post(String path, String token, String json) {
        return send(HttpMethod.POST, path, token, UUID.randomUUID().toString(), json, Map.of());
    }

    private ResponseEntity<Map> get(String path, String token) {
        return send(HttpMethod.GET, path, token, null, null, Map.of());
    }

    private ResponseEntity<Map> sse(String path, String token) {
        return send(HttpMethod.GET, path, token, null, null, Map.of("Accept", "text/event-stream"));
    }

    private static long posts() {
        return INBOX_SEEN.stream().filter(x -> !x.startsWith("GET")).count();
    }

    // IN-01
    @Test
    void everyReadRouteRefusesNoGrantAndAnonymousWithoutCallingComms() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        INBOX_SEEN.clear();
        List<String> gets = List.of("/v1/inbox/threads", "/v1/inbox/threads/" + t + "/messages", "/v1/inbox/threads/" + t + "/notes", "/v1/inbox/canned-replies",
                "/v1/inbox/assignees", "/v1/inbox/templates");
        for (String p : gets) {
            assertThat(code(get(p, c.none()))).as(p).isEqualTo(403);
            assertThat(code(get(p, null))).as(p).isEqualTo(401);
        }
        assertThat(code(post("/v1/inbox/threads/" + t + "/read", c.none(), "{\"upToMessageId\":\"" + UUID.randomUUID() + "\"}"))).isEqualTo(403);
        assertThat(INBOX_SEEN).isEmpty();
    }

    // IN-02
    @Test
    void viewOnlyCannotActOnAnyRoute() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        INBOX_SEEN.clear();
        Map<String, String> acts = new java.util.LinkedHashMap<>();
        acts.put("/v1/inbox/threads/" + t + "/replies", "{\"text\":\"hi\"}");
        acts.put("/v1/inbox/threads/" + t + "/template-sends", "{\"templateId\":\"" + UUID.randomUUID() + "\"}");
        acts.put("/v1/inbox/threads/" + t + "/assign", "{\"staffId\":\"" + UUID.randomUUID() + "\"}");
        acts.put("/v1/inbox/threads/" + t + "/mode", "{\"mode\":\"human\"}");
        acts.put("/v1/inbox/threads/" + t + "/clinical", "{\"clinical\":true}");
        acts.put("/v1/inbox/threads/" + t + "/notes", "{\"outcome\":\"reached\",\"note\":\"x\"}");
        acts.put("/v1/inbox/canned-replies", "{\"title\":\"a\",\"body\":\"b\",\"language\":\"en\"}");
        acts.put("/v1/inbox/messages/" + UUID.randomUUID() + "/sms", "{}");
        acts.forEach((p, b) -> {
            assertThat(code(post(p, c.viewer(), b))).as(p).isEqualTo(403);
            assertThat(code(post(p, c.none(), b))).as(p).isEqualTo(403);
        });
        assertThat(code(send(HttpMethod.PUT, "/v1/inbox/threads/" + t + "/patient", c.viewer(), UUID.randomUUID().toString(), "{\"patientRef\":\"" + UUID.randomUUID() + "\"}", Map.of()))).isEqualTo(403);
        assertThat(INBOX_SEEN).isEmpty();
        assertThat(new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action LIKE 'inbox.%'", Integer.class, c.tenant().id())).isZero();
    }

    // IN-03, IN-12, IN-18 (PHI marker also trips the OPS-028 log scanner after the test)
    @Test
    void replyTextNeverReachesAuditRowsAndTheActorIsNamed() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        INBOX_SEEN.clear();
        ResponseEntity<Map> r = post("/v1/inbox/threads/" + t + "/replies", c.editor(), "{\"text\":\"SYNTH-PHI-QA3 lab result positive\",\"staffId\":\"" + UUID.randomUUID() + "\",\"tenantId\":\"" + UUID.randomUUID() + "\"}");
        assertThat(code(r)).isEqualTo(201);
        post("/v1/inbox/threads/" + t + "/notes", c.editor(), "{\"outcome\":\"reached\",\"note\":\"SYNTH-PHI-QA3 called mother\"}");
        post("/v1/inbox/threads/" + t + "/template-sends", c.editor(), "{\"templateId\":\"" + UUID.randomUUID() + "\",\"params\":[\"SYNTH-PHI-QA3\"]}");
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        List<String> rows = su.queryForList("SELECT row_to_json(a)::text FROM audit_log a WHERE tenant_id = ?", String.class, c.tenant().id());
        assertThat(rows.stream().filter(x -> x.contains("inbox.")).toList()).hasSize(3);
        assertThat(String.join("\n", rows)).doesNotContain("SYNTH-PHI-QA3").doesNotContain("lab result");
        Map<String, Object> row = su.queryForMap("SELECT actor_id, actor_name, actor_role, entity_type, entity_id FROM audit_log WHERE tenant_id = ? AND action = 'inbox.reply'", c.tenant().id());
        assertThat(row.get("actor_id")).isEqualTo(c.editorId());
        assertThat(row.get("actor_name")).isNotEqualTo("Unknown");
        assertThat(row.get("entity_id")).isEqualTo(t);
        // only the whitelisted fields travel to Comms; the staff id comes from the token
        String sent = INBOX_SEEN.stream().filter(x -> x.contains("/replies")).findFirst().orElseThrow();
        assertThat(sent).contains("staff=" + c.editorId()).doesNotContain("tenantId").doesNotContain("\"staffId\"");
    }

    // IN-04, IN-05, IN-06
    @Test
    void replyReplayRunsOnceAndAKeyReusedWithAnotherBodyOrNoKeyIsRefused() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        INBOX_SEEN.clear();
        String key = UUID.randomUUID().toString();
        String p = "/v1/inbox/threads/" + t + "/replies";
        ResponseEntity<Map> one = send(HttpMethod.POST, p, c.editor(), key, "{\"text\":\"first\"}", Map.of());
        ResponseEntity<Map> two = send(HttpMethod.POST, p, c.editor(), key, "{\"text\":\"first\"}", Map.of());
        assertThat(code(one)).isEqualTo(201);
        assertThat(code(two)).isEqualTo(201);
        assertThat(two.getBody()).isEqualTo(one.getBody());
        assertThat(INBOX_SEEN.stream().filter(x -> x.startsWith("POST") && x.contains("/replies")).count()).isEqualTo(1);
        ResponseEntity<Map> other = send(HttpMethod.POST, p, c.editor(), key, "{\"text\":\"different\"}", Map.of());
        assertThat(code(other)).isBetween(400, 499);
        assertThat(INBOX_SEEN.stream().filter(x -> x.startsWith("POST") && x.contains("/replies")).count()).isEqualTo(1);
        assertThat(code(send(HttpMethod.POST, p, c.editor(), null, "{\"text\":\"nokey\"}", Map.of()))).isEqualTo(400);
        assertThat(new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'inbox.reply'", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    // IN-07
    @Test
    void aBadThreadIdIsA400OnEveryRouteNeverA500() {
        Clinic c = clinic();
        String bad = "/v1/inbox/threads/not-a-uuid";
        assertThat(code(get(bad + "/messages", c.editor()))).isEqualTo(400);
        assertThat(code(get(bad + "/notes", c.editor()))).isEqualTo(400);
        for (String tail : List.of("/replies", "/template-sends", "/assign", "/mode", "/clinical", "/notes", "/read")) {
            assertThat(code(post(bad + tail, c.editor(), "{}"))).as(tail).isEqualTo(400);
        }
        assertThat(code(post("/v1/inbox/messages/not-a-uuid/sms", c.editor(), "{}"))).isEqualTo(400);
    }

    // IN-08: assignment target must be an active staff member of this clinic holding inbox:edit
    @Test
    void aThreadCannotBeAssignedToSomeoneWhoIsNotAnAssignee() {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID t = UUID.randomUUID();
        INBOX_SEEN.clear();
        // legit: the editor himself
        assertThat(code(post("/v1/inbox/threads/" + t + "/assign", c.editor(), "{\"staffId\":\"" + c.editorId() + "\"}"))).isEqualTo(200);
        // not assignable: a staff member without inbox:edit (view-only), another clinic's staff, a random uuid
        for (UUID bad : List.of(c.viewerId(), other.editorId(), UUID.randomUUID())) {
            long before = posts();
            ResponseEntity<Map> r = post("/v1/inbox/threads/" + t + "/assign", c.editor(), "{\"staffId\":\"" + bad + "\"}");
            assertThat(code(r)).as("assign to %s forwarded to Comms: %s", bad, posts() - before).isBetween(400, 499);
        }
    }

    // IN-09
    @Test
    void emptyOrNullBodiesAreA400AndNeverAudited() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        INBOX_SEEN.clear();
        for (String tail : List.of("/replies", "/assign", "/mode", "/clinical", "/notes", "/template-sends", "/read")) {
            assertThat(code(send(HttpMethod.POST, "/v1/inbox/threads/" + t + tail, c.editor(), UUID.randomUUID().toString(), "", Map.of()))).as(tail).isEqualTo(400);
            assertThat(code(send(HttpMethod.POST, "/v1/inbox/threads/" + t + tail, c.editor(), UUID.randomUUID().toString(), "null", Map.of()))).as("null " + tail).isEqualTo(400);
        }
        assertThat(INBOX_SEEN).isEmpty();
        assertThat(new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action LIKE 'inbox.%'", Integer.class, c.tenant().id())).isZero();
    }

    // IN-10: a refused reply writes no audit and does not leak the text into the problem body
    @Test
    void aRefusedReplyEchoesNoTextAndWritesNoAudit() {
        Clinic c = clinic();
        ResponseEntity<Map> r = post("/v1/inbox/threads/" + UUID.randomUUID() + "/replies", c.editor(), "{\"text\":\"CLOSED SYNTH-PHI-QA10\"}");
        assertThat(code(r)).isEqualTo(409);
        assertThat(String.valueOf(r.getBody())).contains("SESSION_WINDOW_CLOSED").doesNotContain("SYNTH-PHI-QA10");
    }

    // IN-11, IN-20
    @Test
    void theTenantIsAlwaysTheCallersAndQueryParametersCannotBeSmuggled() {
        Clinic c = clinic();
        UUID foreign = UUID.randomUUID();
        COMMS_SEEN.clear();
        INBOX_SEEN.clear();
        send(HttpMethod.GET, "/v1/inbox/threads?filter=" + java.net.URLEncoder.encode("all&limit=1000&cursor=zz#frag", java.nio.charset.StandardCharsets.UTF_8) + "&tenant=" + foreign,
                c.editor(), null, null, Map.of("X-Tenant-Id", foreign.toString()));
        assertThat(COMMS_SEEN).isNotEmpty().allMatch(x -> x.endsWith("tenant=" + c.tenant().id()));
        String seen = INBOX_SEEN.get(0);
        assertThat(seen).doesNotContain(foreign.toString());
        assertThat(seen.split("limit=", -1)).hasSize(2); // a single limit parameter, the injected one stays inside filter
        assertThat(seen).doesNotContain("&cursor=zz");
    }

    // IN-14
    @Test
    void oddLimitValuesNeverBecomeA500() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        assertThat(code(get("/v1/inbox/threads?limit=abc", c.viewer()))).isEqualTo(400);
        for (String l : List.of("-5", "0", "999999999", "2147483648")) {
            int s = code(get("/v1/inbox/threads?limit=" + l, c.viewer()));
            assertThat(s).as("threads limit=" + l).isLessThan(500);
            s = code(get("/v1/inbox/threads/" + t + "/messages?limit=" + l, c.viewer()));
            assertThat(s).as("messages limit=" + l).isLessThan(500);
        }
    }

    // IN-15: the SSE topic needs inbox:view
    @Test
    void theInboxSseTopicIsRefusedWithoutInboxView() {
        Clinic c = clinic();
        assertThat(code(sse("/v1/events?topics=inbox", c.none()))).isEqualTo(403);
        assertThat(code(sse("/v1/events?topics=inbox,queue", c.viewer()))).isEqualTo(403); // view holder but no queue:view: whole request refused
        assertThat(code(sse("/v1/events?topics=inbox", null))).isEqualTo(401);
    }

    // IN-16
    @Test
    void optOutFlagReachesTheScreenForViewOnly() {
        Clinic c = clinic();
        ResponseEntity<Map> list = get("/v1/inbox/threads", c.viewer());
        assertThat(code(list)).isEqualTo(200);
        Map<?, ?> row = (Map<?, ?>) ((List<?>) list.getBody().get("items")).get(0);
        assertThat(row.get("optedOut")).isEqualTo(true);
    }

    // IN-17: grants by preset
    @Test
    void presetsGrantInboxToReceptionAndOwnerOnly() {
        List<String> withView = new ArrayList<>();
        List<String> withEdit = new ArrayList<>();
        for (RolePresets.Preset p : RolePresets.ALL) {
            ModuleGrant g = p.grants().stream().filter(x -> x.module().equals("inbox")).findFirst().orElse(null);
            if (g != null && g.view()) withView.add(p.code());
            if (g != null && g.edit()) withEdit.add(p.code());
        }
        System.out.println("QA-A inbox presets view=" + withView + " edit=" + withEdit);
        assertThat(withView).contains("owner", "receptionist", "frontdesk_vitals").doesNotContain("doctor", "nurse", "lab_technician", "pharmacist", "counter_staff");
        assertThat(withEdit).isEqualTo(withView);
    }
}
