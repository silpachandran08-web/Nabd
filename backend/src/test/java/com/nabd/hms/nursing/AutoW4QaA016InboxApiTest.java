package com.nabd.hms.nursing;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.messaging.api.ClinicalThreadReplies;
import com.nabd.hms.shared.events.consumer.EventConsumer;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 4 QA-A, CLN-016 backend: probes beyond the engineer's test. The Comms Gateway is a recording fake that can sleep, refuse and fail. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW4QaA016InboxApiTest extends ApiTestBase {

    static class Fake implements ClinicalThreadReplies {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicReference<ApiException> refuse = new AtomicReference<>();
        volatile long sleepMs;
        volatile boolean pushFails;

        private void gate() {
            if (sleepMs > 0) try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) { }
            if (refuse.get() != null) throw refuse.get();
        }

        @Override public UUID sendTemplate(UUID t, UUID s, UUID thread, UUID template, String key) { gate(); calls.add("template:" + thread); return UUID.randomUUID(); }
        @Override public UUID sendText(UUID t, UUID s, UUID thread, String text, String key) { gate(); calls.add("text:" + thread); return UUID.randomUUID(); }
        @Override public void pushRoutingRules(UUID t, List<String> kw, List<String> urgent) {
            if (pushFails) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "gateway-down", "down", "down");
        }
    }

    static final Fake COMMS = new Fake();

    @TestConfiguration
    static class Cfg {
        @Bean @Primary ClinicalThreadReplies qaFakeReplies() { return COMMS; }
    }

    @Autowired ClinicalInboxConsumer consumer;
    @Autowired ClinicalInboxSlaJob slaJob;

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 500_000);

    private JdbcTemplate su() { return new JdbcTemplate(superuserDataSource()); }

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, SeededStaff nurse, String nurseToken, SeededStaff doctor) {}

    private String phone() { return "+9195" + (10000000 + SEQ.incrementAndGet()); }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        UUID full = seedFullAccessRole(t.id());
        SeededStaff owner = seedStaff(t, full, "o" + SEQ.incrementAndGet() + "@w4q16.test", phone(), false);
        UUID nurseRole = seedRole(t.id(), "Nurse", false, new ModuleGrant("nursing", true, true, true, false, false, false, false));
        SeededStaff nurse = seedStaff(t, nurseRole, "n" + SEQ.incrementAndGet() + "@w4q16.test", phone(), false);
        SeededStaff doctor = seedStaff(t, full, "d" + SEQ.incrementAndGet() + "@w4q16.test", phone(), false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        COMMS.calls.clear();
        COMMS.refuse.set(null);
        COMMS.sleepMs = 0;
        COMMS.pushFails = false;
        return new Clinic(t, owner, loginAndGetAccessToken(owner), nurse, loginAndGetAccessToken(nurse), doctor);
    }

    private void deliver(UUID tenant, String type, Map<String, Object> data) {
        var node = objectMapper.valueToTree(data);
        inTenantTx(tenant, () -> consumer.handle(new EventConsumer.Event("ev:in:comms", "1-0", UUID.randomUUID().toString(), type, tenant, UUID.randomUUID(), 1, node)));
    }

    private void inbound(UUID tenant, UUID thread, String rule) {
        Map<String, Object> d = new LinkedHashMap<>(Map.of("threadId", thread.toString(), "kind", "text"));
        if (rule != null) d.put("clinicalRule", rule);
        deliver(tenant, ClinicalInboxConsumer.INBOUND, d);
    }

    private List<Map<String, Object>> items(String token, String status) {
        ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox?status=" + status, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private String itemId(Clinic c, UUID thread) {
        return (String) items(c.nurseToken(), "open").stream().filter(i -> thread.toString().equals(i.get("conversationRef"))).findFirst().orElseThrow().get("id");
    }

    private ResponseEntity<Map> reply(String token, String id, Map<String, Object> body) {
        return exchange("/v1/nursing/clinical-inbox/" + id + "/reply", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private ResponseEntity<Map> forward(String token, String id, Object doctorId) {
        Map<String, Object> b = new HashMap<>();
        b.put("doctorId", doctorId);
        return exchange("/v1/nursing/clinical-inbox/" + id + "/forward", HttpMethod.POST, authedJsonBody(token, b), Map.class);
    }

    private ResponseEntity<Map> rules(String token, Map<String, Object> body) {
        return exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private Map<String, Object> goodRules() {
        return new HashMap<>(Map.of("keywords", List.of("rash"), "urgentKeywords", List.of("bleeding"), "postProcedureDays", 3, "slaMinutes", 120, "urgentSlaMinutes", 15));
    }

    private void not5xx(ResponseEntity<Map> r, String what) {
        assertThat(r.getStatusCode().is5xxServerError()).as(what + " -> " + r.getStatusCode() + " " + r.getBody()).isFalse();
    }

    private int auditCount(Clinic c, String action) {
        return su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = ?", Integer.class, c.t().id(), action);
    }

    @Test
    void t16_02_permissionAbsent() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "keyword");
        String id = itemId(c, thread);
        UUID recRole = seedRole(c.t().id(), "Reception", false, new ModuleGrant("queue", true, true, true, false, false, false, false), new ModuleGrant("patients", true, true, true, false, false, false, false));
        String rec = loginAndGetAccessToken(seedStaff(c.t(), recRole, "r" + SEQ.incrementAndGet() + "@w4q16.test", phone(), false));
        assertThat(exchange("/v1/nursing/clinical-inbox", HttpMethod.GET, authed(rec), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(reply(rec, id, Map.of("text", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forward(rec, id, c.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.GET, authed(rec), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rules(rec, goodRules()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // a nurse with edit but no clinical:approve cannot edit rules; a view-only nurse cannot forward
        assertThat(rules(c.nurseToken(), goodRules()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        UUID viewRole = seedRole(c.t().id(), "Viewer", false, new ModuleGrant("nursing", true, false, false, false, false, false, false));
        String view = loginAndGetAccessToken(seedStaff(c.t(), viewRole, "v" + SEQ.incrementAndGet() + "@w4q16.test", phone(), false));
        assertThat(forward(view, id, c.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.GET, authed(view), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/nursing/clinical-inbox", HttpMethod.GET, new org.springframework.http.HttpEntity<>(new org.springframework.http.HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(COMMS.calls).isEmpty();
        assertThat(items(c.nurseToken(), "open")).hasSize(1);
    }

    @Test
    void t16_03_listInputErrorsNeverReach500() {
        Clinic c = clinic();
        for (String q : List.of("status=closed", "status=xyz", "status=%27%3B--", "cursor=garbage", "cursor=!!!!", "cursor=" + Base64.getUrlEncoder().encodeToString("a|b".getBytes()),
                "cursor=" + Base64.getUrlEncoder().encodeToString("not-a-date,not-a-uuid".getBytes()), "limit=abc", "limit=99999999999")) {
            ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox?" + q, HttpMethod.GET, authed(c.nurseToken()), Map.class);
            assertThat(r.getStatusCode().is4xxClientError()).as(q + " -> " + r.getStatusCode() + " " + r.getBody()).isTrue();
        }
        for (String q : List.of("limit=0", "limit=-3", "limit=1000")) {
            assertThat(exchange("/v1/nursing/clinical-inbox?" + q, HttpMethod.GET, authed(c.nurseToken()), Map.class).getStatusCode()).as(q).isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void t16_04_paginationWalksEveryItemOnce() {
        Clinic c = clinic();
        Set<UUID> threads = new HashSet<>();
        for (int i = 0; i < 4; i++) { UUID t = UUID.randomUUID(); threads.add(t); inbound(c.t().id(), t, "keyword"); }
        // two items with the identical due time: the cursor must still not skip or repeat
        su().update("UPDATE clinical_inbox_items SET sla_due_at = date_trunc('minute', now()) + interval '1 hour' WHERE tenant_id = ?", c.t().id());
        Set<String> seen = new LinkedHashSet<>();
        String cursor = null;
        for (int page = 0; page < 10; page++) {
            ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox?status=open&limit=1" + (cursor == null ? "" : "&cursor=" + cursor), HttpMethod.GET, authed(c.nurseToken()), Map.class);
            assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
            for (Map<String, Object> i : (List<Map<String, Object>>) r.getBody().get("items")) assertThat(seen.add((String) i.get("id"))).as("repeated item").isTrue();
            cursor = (String) r.getBody().get("nextCursor");
            if (cursor == null) break;
        }
        assertThat(seen).as("every item reached through the cursor").hasSize(4);
    }

    @Test
    void t16_05_replyInputBounds() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "keyword");
        String id = itemId(c, thread);
        assertThat(reply(c.nurseToken(), id, Map.of("text", "   ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reply(c.nurseToken(), id, Map.of("text", "x".repeat(1001))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reply(c.nurseToken(), id, Map.of("templateId", "not-a-uuid")).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/nursing/clinical-inbox/not-a-uuid/reply", HttpMethod.POST, authedJsonBody(c.nurseToken(), Map.of("text", "x")), Map.class).getStatusCode().is4xxClientError()).isTrue();
        assertThat(exchange("/v1/nursing/clinical-inbox/" + id + "/reply", HttpMethod.POST, authedJsonBody(c.nurseToken(), "null"), Map.class).getStatusCode().is5xxServerError()).as("null body").isFalse();
        assertThat(reply(c.nurseToken(), UUID.randomUUID().toString(), Map.of("text", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(COMMS.calls).isEmpty();
        assertThat(reply(c.nurseToken(), id, Map.of("text", "x".repeat(1000))).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        // closed item: answered cannot be forwarded; forwarded cannot be answered
        assertThat(forward(c.nurseToken(), id, c.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        UUID t2 = UUID.randomUUID();
        inbound(c.t().id(), t2, "keyword");
        String id2 = itemId(c, t2);
        assertThat(forward(c.nurseToken(), id2, c.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reply(c.nurseToken(), id2, Map.of("text", "late")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(COMMS.calls.stream().filter(s -> s.endsWith(t2.toString())).count()).as("only the forward notice reached thread 2").isEqualTo(1);
    }

    @Test
    void t16_06_gatewayRefusalOrOutageKeepsTheItemOpenAndWritesNoAnsweredAudit() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "keyword");
        String id = itemId(c, thread);
        for (HttpStatus s : List.of(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_CONTENT, HttpStatus.SERVICE_UNAVAILABLE)) {
            COMMS.refuse.set(new ApiException(s, "gw", "gw", "gw"));
            ResponseEntity<Map> r = reply(c.nurseToken(), id, Map.of("text", "hello"));
            assertThat(r.getStatusCode()).isEqualTo(s);
        }
        COMMS.refuse.set(new ApiException(HttpStatus.BAD_GATEWAY, "gw", "gw", "gw"));
        // W17-CI-PLAT-1 (owner decision 2026-12-07): a gateway outage is a 502 on purpose, not mapped to 503
        assertThat(reply(c.nurseToken(), id, Map.of("text", "hello")).getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(items(c.nurseToken(), "open")).hasSize(1);
        assertThat(auditCount(c, "nursing.inbox_answered")).isZero();
    }

    @Test
    void t16_07_replyReplayWithSameKeySendsOnce_andRefusalIsNotCached() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "keyword");
        String id = itemId(c, thread);
        String key = UUID.randomUUID().toString();
        COMMS.refuse.set(new ApiException(HttpStatus.CONFLICT, "w", "w", "w"));
        assertThat(exchange("/v1/nursing/clinical-inbox/" + id + "/reply", HttpMethod.POST, authedJsonBodyWithHeader(c.nurseToken(), "Idempotency-Key", key, Map.of("text", "hi")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        COMMS.refuse.set(null);
        ResponseEntity<Map> a = exchange("/v1/nursing/clinical-inbox/" + id + "/reply", HttpMethod.POST, authedJsonBodyWithHeader(c.nurseToken(), "Idempotency-Key", key, Map.of("text", "hi")), Map.class);
        ResponseEntity<Map> b = exchange("/v1/nursing/clinical-inbox/" + id + "/reply", HttpMethod.POST, authedJsonBodyWithHeader(c.nurseToken(), "Idempotency-Key", key, Map.of("text", "hi")), Map.class);
        assertThat(a.getStatusCode()).as("a refusal must not be replayed forever: %s", a.getBody()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(b.getBody().get("messageRef")).isEqualTo(a.getBody().get("messageRef"));
        assertThat(COMMS.calls).hasSize(1);
        assertThat(auditCount(c, "nursing.inbox_answered")).isEqualTo(1);
    }

    @Test
    void t16_08_twoNursesAnsweringTogetherMessageThePatientOnce() throws Exception {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "urgent_keyword");
        String id = itemId(c, thread);
        UUID nurseRole = seedRole(c.t().id(), "Nurse2", false, new ModuleGrant("nursing", true, true, true, false, false, false, false));
        String n2 = loginAndGetAccessToken(seedStaff(c.t(), nurseRole, "n2" + SEQ.incrementAndGet() + "@w4q16.test", phone(), false));
        COMMS.sleepMs = 400;
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> f1 = ex.submit(() -> reply(c.nurseToken(), id, Map.of("text", "from one")));
            Future<ResponseEntity<Map>> f2 = ex.submit(() -> reply(n2, id, Map.of("text", "from two")));
            ResponseEntity<Map> r1 = f1.get(60, TimeUnit.SECONDS), r2 = f2.get(60, TimeUnit.SECONDS);
            COMMS.sleepMs = 0;
            assertThat(List.of(r1.getStatusCode(), r2.getStatusCode())).as("one wins, one is told").containsExactlyInAnyOrder(HttpStatus.ACCEPTED, HttpStatus.CONFLICT);
        } finally { ex.shutdownNow(); COMMS.sleepMs = 0; }
        assertThat(COMMS.calls).as("the patient got exactly one message").hasSize(1);
    }

    @Test
    void t16_09_forwardTargetMustBeAnActiveClinicianOfThisClinic() {
        Clinic c = clinic();
        Clinic o = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "keyword");
        String id = itemId(c, thread);
        assertThat(forward(c.nurseToken(), id, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(forward(c.nurseToken(), id, "garbage").getStatusCode().is4xxClientError()).isTrue();
        assertThat(forward(c.nurseToken(), id, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(forward(c.nurseToken(), id, o.doctor().id().toString()).getStatusCode()).as("clinician of another clinic").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(forward(c.nurseToken(), id, c.nurse().id().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // a suspended clinician must not receive the item
        su().update("UPDATE staff SET status = 'suspended' WHERE id = ?", c.doctor().id());
        ResponseEntity<Map> r = forward(c.nurseToken(), id, c.doctor().id().toString());
        assertThat(r.getStatusCode()).as("forwarded to a suspended clinician: %s", r.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(items(c.nurseToken(), "open")).hasSize(1);
    }

    @Test
    void t16_10_forwardReplay() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.t().id(), thread, "keyword");
        String id = itemId(c, thread);
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = Map.of("doctorId", c.doctor().id().toString());
        ResponseEntity<Map> a = exchange("/v1/nursing/clinical-inbox/" + id + "/forward", HttpMethod.POST, authedJsonBodyWithHeader(c.nurseToken(), "Idempotency-Key", key, b), Map.class);
        ResponseEntity<Map> a2 = exchange("/v1/nursing/clinical-inbox/" + id + "/forward", HttpMethod.POST, authedJsonBodyWithHeader(c.nurseToken(), "Idempotency-Key", key, b), Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(a2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(forward(c.nurseToken(), id, c.doctor().id().toString()).getStatusCode()).as("no key, second forward").isEqualTo(HttpStatus.CONFLICT);
        assertThat(COMMS.calls).as("one doctor notice").hasSize(1);
        assertThat(auditCount(c, "nursing.inbox_forwarded")).isEqualTo(1);
    }

    @Test
    void t16_11_slaFiresOnceEvenFromTwoThreads() throws Exception {
        Clinic c = clinic();
        for (int i = 0; i < 5; i++) inbound(c.t().id(), UUID.randomUUID(), "keyword");
        su().update("UPDATE clinical_inbox_items SET sla_due_at = now() - interval '1 minute' WHERE tenant_id = ?", c.t().id());
        ExecutorService ex = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int i = 0; i < 4; i++) fs.add(ex.submit(() -> slaJob.runOnce()));
            int total = 0;
            for (Future<Integer> f : fs) total += f.get(60, TimeUnit.SECONDS);
            assertThat(total).as("flagged items across all concurrent runs").isEqualTo(5);
        } finally { ex.shutdownNow(); }
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'nursing.inbox_item.sla_breached.v1'", Integer.class, c.t().id())).isEqualTo(5);
        assertThat(auditCount(c, "nursing.inbox_sla_breached")).isEqualTo(5);
    }

    @Test
    void t16_12_slaIgnoresAnsweredAndForwardedAndOtherTenants() {
        Clinic c = clinic();
        Clinic o = clinic();
        UUID a = UUID.randomUUID(), f = UUID.randomUUID(), late = UUID.randomUUID();
        inbound(c.t().id(), a, "keyword");
        inbound(c.t().id(), f, "keyword");
        inbound(c.t().id(), late, "keyword");
        inbound(o.t().id(), UUID.randomUUID(), "keyword");
        assertThat(reply(c.nurseToken(), itemId(c, a), Map.of("text", "ok")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(forward(c.nurseToken(), itemId(c, f), c.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        su().update("UPDATE clinical_inbox_items SET sla_due_at = now() - interval '1 hour' WHERE tenant_id = ? AND status = 'open' AND conversation_ref = ?", c.t().id(), late);
        su().update("UPDATE clinical_inbox_items SET sla_due_at = now() - interval '1 hour' WHERE tenant_id = ? AND status <> 'open'", c.t().id());
        slaJob.runOnce();
        assertThat(su().queryForObject("SELECT count(*) FROM clinical_inbox_items WHERE tenant_id = ? AND sla_breached_at IS NOT NULL", Integer.class, c.t().id())).as("only the open late item").isEqualTo(1);
        assertThat(su().queryForObject("SELECT count(*) FROM clinical_inbox_items WHERE tenant_id = ? AND sla_breached_at IS NOT NULL", Integer.class, o.t().id())).isZero();
    }

    @Test
    void t16_13_routingConsumerEdgeCases() {
        Clinic c = clinic();
        UUID t = UUID.randomUUID();
        inbound(c.t().id(), t, "keyword");
        assertThat(reply(c.nurseToken(), itemId(c, t), Map.of("text", "ok")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        inbound(c.t().id(), t, "keyword");
        assertThat(items(c.nurseToken(), "open")).as("a new inbound after an answer opens a new item").hasSize(1);
        inbound(c.t().id(), UUID.randomUUID(), "unknown_rule");
        deliver(c.t().id(), ClinicalInboxConsumer.INBOUND, Map.of("kind", "text", "clinicalRule", "keyword"));
        assertThat(items(c.nurseToken(), "open")).as("unknown rule and missing thread are ignored").hasSize(1);
        // a malformed thread id must not poison the consumer into a retry loop; it may be ignored or raise, record which
        Throwable thrown = null;
        try { deliver(c.t().id(), ClinicalInboxConsumer.INBOUND, Map.of("threadId", "not-a-uuid", "kind", "text", "clinicalRule", "keyword")); } catch (Throwable e) { thrown = e; }
        assertThat(thrown).as("non-UUID threadId escapes the consumer as %s", thrown).isNull();
    }

    @Test
    void t16_14_rulesBounds() {
        Clinic c = clinic();
        record Case(String what, String field, Object value, boolean ok) {}
        List<Case> cases = List.of(
                new Case("sla 4", "slaMinutes", 4, false), new Case("sla 5", "slaMinutes", 5, true), new Case("sla 1440", "slaMinutes", 1440, true), new Case("sla 1441", "slaMinutes", 1441, false),
                new Case("urgent 241", "urgentSlaMinutes", 241, false), new Case("urgent 240", "urgentSlaMinutes", 240, true), new Case("urgent 4", "urgentSlaMinutes", 4, false),
                new Case("days 61", "postProcedureDays", 61, false), new Case("days -1", "postProcedureDays", -1, false), new Case("days 60", "postProcedureDays", 60, true),
                new Case("1 char word", "keywords", List.of("a"), false), new Case("41 chars", "keywords", List.of("a".repeat(41)), false), new Case("40 chars", "keywords", List.of("a".repeat(40)), true),
                new Case("quote", "keywords", List.of("it's"), false), new Case("arabic", "keywords", List.of("طفح"), null == null),
                new Case("null element", "keywords", Arrays.asList("rash", null), false), new Case("null list", "keywords", null, true),
                new Case("blank", "keywords", List.of("  "), false), new Case("newline", "keywords", List.of("a\nb"), false));
        for (Case k : cases) {
            Map<String, Object> b = goodRules();
            b.put(k.field(), k.value());
            ResponseEntity<Map> r = rules(c.ownerToken(), b);
            not5xx(r, k.what());
            if (!k.what().equals("arabic")) assertThat(r.getStatusCode().is2xxSuccessful()).as(k.what() + " -> " + r.getStatusCode() + " " + r.getBody()).isEqualTo(k.ok());
        }
        List<String> hundred = new ArrayList<>(), over = new ArrayList<>();
        for (int i = 0; i < 101; i++) { over.add("word" + (char) ('a' + i % 26) + (i / 26)); if (i < 100) hundred.add(over.get(i)); }
        Map<String, Object> b = goodRules();
        b.put("keywords", hundred);
        assertThat(rules(c.ownerToken(), b).getStatusCode()).isEqualTo(HttpStatus.OK);
        b.put("keywords", over);
        assertThat(rules(c.ownerToken(), b).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> dup = goodRules();
        dup.put("keywords", List.of("Rash", "rash", " RASH "));
        ResponseEntity<Map> d = rules(c.ownerToken(), dup);
        assertThat(d.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List) d.getBody().get("keywords")).containsExactly("rash");
    }

    @Test
    void t16_15_rulesAuditHoldsCountsAndAGatewayFailureLeavesRulesSaved() {
        Clinic c = clinic();
        Map<String, Object> b = goodRules();
        b.put("keywords", List.of("secretword"));
        COMMS.pushFails = true;
        ResponseEntity<Map> r = rules(c.ownerToken(), b);
        COMMS.pushFails = false;
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(((List) exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.GET, authed(c.nurseToken()), Map.class).getBody().get("keywords"))).containsExactly("secretword");
        assertThat(rules(c.ownerToken(), b).getStatusCode()).as("repeat after the outage").isEqualTo(HttpStatus.OK);
        String audit = su().queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'nursing.inbox_rules_changed'", String.class, c.t().id()).toString();
        assertThat(audit).doesNotContain("secretword");
        assertThat(auditCount(c, "nursing.inbox_rules_changed")).isEqualTo(2);
    }

    @Test
    void t16_16_eventsAndAuditCarryIdsOnlyNoMessageText() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        deliver(c.t().id(), ClinicalInboxConsumer.INBOUND, new LinkedHashMap<>(Map.of("threadId", thread.toString(), "kind", "text", "clinicalRule", "urgent_keyword", "text", "PATIENTSECRETTEXT bleeding", "from", "+919812345678")));
        String id = itemId(c, thread);
        su().update("UPDATE clinical_inbox_items SET sla_due_at = now() - interval '1 minute' WHERE id = ?::uuid", id);
        slaJob.runOnce();
        assertThat(reply(c.nurseToken(), id, Map.of("text", "NURSEFREETEXT go to hospital")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String events = su().queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type LIKE 'nursing.inbox%'", String.class, c.t().id()).toString();
        String audits = su().queryForList("SELECT coalesce(after::text,'') FROM audit_log WHERE tenant_id = ? AND action LIKE 'nursing.inbox%'", String.class, c.t().id()).toString();
        assertThat(events + audits).doesNotContain("PATIENTSECRETTEXT", "NURSEFREETEXT", "+919812345678", "go to hospital");
        assertThat(exchange("/v1/nursing/clinical-inbox?status=answered", HttpMethod.GET, authed(c.nurseToken()), String.class).getBody()).doesNotContain("PATIENTSECRETTEXT", "NURSEFREETEXT", "+9198");
    }

    @Test
    void t16_17_crossTenant() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID thread = UUID.randomUUID();
        inbound(a.t().id(), thread, "urgent_keyword");
        String id = itemId(a, thread);
        assertThat(items(b.nurseToken(), "open")).isEmpty();
        assertThat(reply(b.nurseToken(), id, Map.of("text", "x")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(forward(b.nurseToken(), id, b.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(forward(a.nurseToken(), id, b.doctor().id().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> body = goodRules();
        body.put("urgentSlaMinutes", 7);
        assertThat(rules(a.ownerToken(), body).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.GET, authed(b.nurseToken()), Map.class).getBody()).containsEntry("urgentSlaMinutes", 15);
        assertThat(COMMS.calls).isEmpty();
        assertThat(items(a.nurseToken(), "open")).hasSize(1);
    }
}
