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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-016: routing by rule, the SLA, reply / forward, the rules, permissions and tenants. The Comms Gateway is a recording fake. */
class Cln016ClinicalInboxApiTest extends ApiTestBase {

    static class FakeReplies implements ClinicalThreadReplies {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicReference<String> refuse = new AtomicReference<>();
        List<String> pushedKeywords, pushedUrgent;

        private void gate() {
            if (refuse.get() != null) throw new ApiException(HttpStatus.CONFLICT, "inbox-" + refuse.get().toLowerCase(), refuse.get(), refuse.get());
        }

        @Override public UUID sendTemplate(UUID t, UUID s, UUID thread, UUID template, String key) {
            gate();
            calls.add("template:" + thread + ":" + template);
            return UUID.randomUUID();
        }

        @Override public UUID sendText(UUID t, UUID s, UUID thread, String text, String key) {
            gate();
            calls.add("text:" + thread + ":" + text);
            return UUID.randomUUID();
        }

        @Override public void pushRoutingRules(UUID t, List<String> kw, List<String> urgent) {
            pushedKeywords = kw;
            pushedUrgent = urgent;
        }
    }

    static final FakeReplies COMMS = new FakeReplies();

    @TestConfiguration
    static class Fake {
        @Bean @Primary ClinicalThreadReplies fakeReplies() { return COMMS; }
    }

    @Autowired ClinicalInboxConsumer consumer;
    @Autowired ClinicalInboxSlaJob slaJob;

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private void deliver(UUID tenant, String type, Map<String, Object> data) {
        var node = objectMapper.valueToTree(data);
        inTenantTx(tenant, () -> consumer.handle(new EventConsumer.Event("ev:in:comms", "1-0", UUID.randomUUID().toString(), type, tenant, UUID.randomUUID(), 1, node)));
    }

    private void inbound(UUID tenant, UUID thread, String rule) {
        Map<String, Object> d = new java.util.LinkedHashMap<>(Map.of("threadId", thread.toString(), "kind", "text"));
        if (rule != null) d.put("clinicalRule", rule);
        deliver(tenant, ClinicalInboxConsumer.INBOUND, d);
    }

    private record Clinic(SeededTenant tenant, SeededStaff owner, String ownerToken, SeededStaff nurse, String nurseToken, SeededStaff doctor) {}

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        UUID full = seedFullAccessRole(t.id());
        SeededStaff owner = seedStaff(t, full, "o@cln016.test", "+919800016001", false);
        UUID nurseRole = seedRole(t.id(), "Nurse", false, new ModuleGrant("nursing", true, true, true, false, false, false, false));
        SeededStaff nurse = seedStaff(t, nurseRole, "n@cln016.test", "+919800016002", false);
        SeededStaff doctor = seedStaff(t, full, "d@cln016.test", "+919800016003", false);
        inTenantTx(t.id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id()));
        COMMS.calls.clear();
        COMMS.refuse.set(null);
        return new Clinic(t, owner, loginAndGetAccessToken(owner), nurse, loginAndGetAccessToken(nurse), doctor);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> items(String token, String status) {
        ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox?status=" + status, HttpMethod.GET, authed(token), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private Map<String, Object> only(String token, UUID conversation) {
        return items(token, "open").stream().filter(i -> conversation.toString().equals(i.get("conversationRef"))).findFirst().orElseThrow();
    }

    // ---- criterion 1 and 6: routing by rule, urgent 15 minutes, duplicates, every decision names its rule ----

    @Test
    void routingMatrixNamesTheRuleSetsTheSlaAndIsIdempotent() {
        Clinic c = clinic();
        UUID bleeding = UUID.randomUUID(), rash = UUID.randomUUID(), button = UUID.randomUUID(), tag = UUID.randomUUID(), plain = UUID.randomUUID();
        inbound(c.tenant().id(), bleeding, "urgent_keyword");
        inbound(c.tenant().id(), bleeding, "urgent_keyword"); // the same webhook twice: one item
        inbound(c.tenant().id(), rash, "keyword");
        inbound(c.tenant().id(), button, "bot_button");
        inbound(c.tenant().id(), plain, null); // no rule fired: nothing for the nurse
        deliver(c.tenant().id(), ClinicalInboxConsumer.TAGGED, Map.of("threadId", tag.toString(), "clinical", true));

        Map<String, Object> urgent = only(c.nurseToken(), bleeding);
        assertThat(urgent).containsEntry("rule", "urgent_keyword").containsEntry("priority", "urgent").containsEntry("status", "open");
        long minutes = Duration.between(Instant.now(), Instant.parse((String) urgent.get("slaDueAt"))).toMinutes();
        assertThat(minutes).as("urgent SLA default 15 minutes").isBetween(13L, 15L);
        Map<String, Object> routine = only(c.nurseToken(), rash);
        assertThat(routine).containsEntry("rule", "keyword").containsEntry("priority", "routine");
        assertThat(Duration.between(Instant.now(), Instant.parse((String) routine.get("slaDueAt"))).toMinutes()).isBetween(118L, 120L);
        assertThat(only(c.nurseToken(), button)).containsEntry("rule", "bot_button");
        assertThat(only(c.nurseToken(), tag)).containsEntry("rule", "reception_forward");
        assertThat(items(c.nurseToken(), "open")).hasSize(4);

        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'nursing.inbox_item.created.v1'", Integer.class, c.tenant().id()))
                .as("one created event per item, none for the duplicate").isEqualTo(4);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'nursing.inbox_routed' AND after ->> 'rule' IS NOT NULL", Integer.class, c.tenant().id()))
                .as("every routing decision records its rule").isEqualTo(4);
    }

    @Test
    void anUrgentWordOnAnOpenRoutineItemMakesItUrgentAndAClearedTagClosesAnUnansweredItem() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "keyword");
        inbound(c.tenant().id(), thread, "urgent_keyword");
        assertThat(only(c.nurseToken(), thread)).containsEntry("priority", "urgent").containsEntry("rule", "urgent_keyword");
        assertThat(items(c.nurseToken(), "open")).hasSize(1);
        deliver(c.tenant().id(), ClinicalInboxConsumer.TAGGED, Map.of("threadId", thread.toString(), "clinical", false));
        assertThat(items(c.nurseToken(), "open")).isEmpty();
    }

    // ---- criterion 4: SLA ----

    @Test
    void anItemPastItsSlaIsFlaggedRedOnceAndAnEventIsPublished() {
        Clinic c = clinic();
        UUID late = UUID.randomUUID(), fresh = UUID.randomUUID();
        inbound(c.tenant().id(), late, "keyword");
        inbound(c.tenant().id(), fresh, "keyword");
        su().update("UPDATE clinical_inbox_items SET sla_due_at = now() - interval '1 minute' WHERE tenant_id = ? AND conversation_ref = ?", c.tenant().id(), late);
        assertThat(only(c.nurseToken(), late)).containsEntry("slaBreached", false);

        assertThat(slaJob.runOnce()).isEqualTo(1);
        assertThat(slaJob.runOnce()).as("flagged once").isZero();
        assertThat(only(c.nurseToken(), late)).containsEntry("slaBreached", true);
        assertThat(only(c.nurseToken(), fresh)).containsEntry("slaBreached", false);
        assertThat(su().queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = 'nursing.inbox_item.sla_breached.v1'", Integer.class, c.tenant().id())).isEqualTo(1);
    }

    // ---- criterion 2 and 5: reply ----

    private ResponseEntity<Map> reply(Clinic c, Object id, Map<String, Object> body) {
        return exchange("/v1/nursing/clinical-inbox/" + id + "/reply", HttpMethod.POST, authedJsonBody(c.nurseToken(), body), Map.class);
    }

    private Object itemId(Clinic c, UUID thread) {
        return only(c.nurseToken(), thread).get("id");
    }

    @Test
    void anApprovedTemplateReplyIsSentFromTheTenantNumberAndMarksTheItemAnsweredWithTheTemplate() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID(), template = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "urgent_keyword");
        Object id = itemId(c, thread);

        ResponseEntity<Map> r = reply(c, id, Map.of("templateId", template.toString()));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody()).containsKey("messageRef");
        assertThat(COMMS.calls).containsExactly("template:" + thread + ":" + template);
        assertThat(items(c.nurseToken(), "open")).isEmpty();
        Map<String, Object> done = items(c.nurseToken(), "answered").get(0);
        assertThat(done).containsEntry("status", "answered").containsEntry("answeredBy", c.nurse().id().toString());
        assertThat(su().queryForObject("SELECT answered_template_id::text FROM clinical_inbox_items WHERE id = ?::uuid", String.class, id.toString())).isEqualTo(template.toString());

        assertThat(reply(c, id, Map.of("templateId", template.toString())).getStatusCode()).as("answered once").isEqualTo(HttpStatus.CONFLICT);
        assertThat(COMMS.calls).hasSize(1);
    }

    @Test
    void freeTextIsRefusedWhenTheWindowIsClosedAndTheItemStaysOpen() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "keyword");
        Object id = itemId(c, thread);
        COMMS.refuse.set("SESSION_WINDOW_CLOSED");
        ResponseEntity<Map> r = reply(c, id, Map.of("text", "Please come in today."));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(items(c.nurseToken(), "open")).hasSize(1);
        COMMS.refuse.set(null);
        assertThat(reply(c, id, Map.of("text", "Please come in today.")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(items(c.nurseToken(), "answered")).hasSize(1);
    }

    @Test
    void aReplyNeedsExactlyOneOfTemplateOrText() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "keyword");
        Object id = itemId(c, thread);
        assertThat(reply(c, id, Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reply(c, id, Map.of("text", "hi", "templateId", UUID.randomUUID().toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(COMMS.calls).isEmpty();
    }

    // ---- criterion 3: forward ----

    @Test
    void forwardingGivesTheDoctorTheItemAndTellsThePatient() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "keyword");
        Object id = itemId(c, thread);
        ResponseEntity<Map> bad = exchange("/v1/nursing/clinical-inbox/" + id + "/forward", HttpMethod.POST,
                authedJsonBody(c.nurseToken(), Map.of("doctorId", c.nurse().id().toString())), Map.class);
        assertThat(bad.getStatusCode()).as("the nurse is not a clinician").isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<Map> ok = exchange("/v1/nursing/clinical-inbox/" + id + "/forward", HttpMethod.POST,
                authedJsonBody(c.nurseToken(), Map.of("doctorId", c.doctor().id().toString())), Map.class);
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("taskId", id);
        assertThat(COMMS.calls).containsExactly("text:" + thread + ":Your question is with the doctor.");
        Map<String, Object> f = items(c.nurseToken(), "forwarded").get(0);
        assertThat(f).containsEntry("forwardedTo", c.doctor().id().toString());
        assertThat(items(c.nurseToken(), "open")).isEmpty();
    }

    @Test
    void aClosedWindowDoesNotUndoTheForward() {
        Clinic c = clinic();
        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "keyword");
        Object id = itemId(c, thread);
        COMMS.refuse.set("SESSION_WINDOW_CLOSED");
        ResponseEntity<Map> ok = exchange("/v1/nursing/clinical-inbox/" + id + "/forward", HttpMethod.POST,
                authedJsonBody(c.nurseToken(), Map.of("doctorId", c.doctor().id().toString())), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(items(c.nurseToken(), "forwarded")).hasSize(1);
    }

    // ---- rules and permissions ----

    @Test
    void onlyTheApproverEditsTheRulesAndTheListsReachTheGateway() {
        Clinic c = clinic();
        Map<String, Object> body = Map.of("keywords", List.of("Rash", "swelling"), "urgentKeywords", List.of("bleeding"), "postProcedureDays", 3, "slaMinutes", 90, "urgentSlaMinutes", 10);
        assertThat(exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.PUT, authedJsonBody(c.nurseToken(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.PUT, authedJsonBody(c.ownerToken(), body), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(COMMS.pushedKeywords).containsExactly("rash", "swelling");
        assertThat(COMMS.pushedUrgent).containsExactly("bleeding");
        assertThat(exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.GET, authed(c.nurseToken()), Map.class).getBody()).containsEntry("urgentSlaMinutes", 10);

        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "urgent_keyword");
        assertThat(Duration.between(Instant.now(), Instant.parse((String) only(c.nurseToken(), thread).get("slaDueAt"))).toMinutes()).as("the clinic's own urgent SLA").isBetween(8L, 10L);

        Map<String, Object> bad = Map.of("keywords", List.of("rash; DROP"), "urgentKeywords", List.of(), "postProcedureDays", 0, "slaMinutes", 120, "urgentSlaMinutes", 15);
        assertThat(exchange("/v1/nursing/clinical-inbox/rules", HttpMethod.PUT, authedJsonBody(c.ownerToken(), bad), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aViewOnlyRoleReadsButCannotAct() {
        Clinic c = clinic();
        UUID viewOnly = seedRole(c.tenant().id(), "Viewer", false, new ModuleGrant("nursing", true, false, false, false, false, false, false));
        String token = loginAndGetAccessToken(seedStaff(c.tenant(), viewOnly, "v@cln016.test", "+919800016004", false));
        UUID thread = UUID.randomUUID();
        inbound(c.tenant().id(), thread, "keyword");
        assertThat(items(token, "open")).hasSize(1);
        ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox/" + itemId(c, thread) + "/reply", HttpMethod.POST, authedJsonBody(token, Map.of("text", "x")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void anotherClinicNeverSeesOrActsOnTheItem() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID thread = UUID.randomUUID();
        inbound(a.tenant().id(), thread, "urgent_keyword");
        assertThat(items(b.nurseToken(), "open")).isEmpty();
        ResponseEntity<Map> r = exchange("/v1/nursing/clinical-inbox/" + itemId(a, thread) + "/reply", HttpMethod.POST, authedJsonBody(b.nurseToken(), Map.of("text", "x")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(items(a.nurseToken(), "open")).hasSize(1);
    }
}
