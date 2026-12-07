package com.nabd.hms.nursing;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.Cursor;
import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.messaging.api.ClinicalThreadReplies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CLN-016: the nurse's clinical inbox. Routing is by rule, never by inference: a bot button, a keyword from the clinic's list (matched by the
 * Comms Gateway, which is the only place that sees the text), or reception's clinical tag. The item records which rule fired. Core holds
 * the conversation id and the SLA, never the message text. The calls to the Gateway happen outside any transaction.
 * shortcut: SLA minutes are wall-clock, not clinic working hours; move to ClinicCalendar when the clinic's hours are wanted (see DECISIONS_PENDING).
 */
@Service
public class ClinicalInboxService implements com.nabd.hms.nursing.api.CheckinInbox {

    private static final Logger log = LoggerFactory.getLogger(ClinicalInboxService.class);

    static final Set<String> STATUSES = Set.of("open", "answered", "forwarded");
    static final Set<String> RULES = Set.of("bot_button", "urgent_keyword", "keyword", "reception_forward");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} -]{1,39}");
    private static final String DOCTOR_NOTICE = "Your question is with the doctor."; // fixed text, no clinical content

    public record ItemView(UUID id, UUID conversationRef, String reason, String rule, String priority, Instant slaDueAt, boolean slaBreached, String status,
                           UUID answeredBy, Instant answeredAt, UUID forwardedTo, UUID encounterId) {}

    public record Page(List<ItemView> items, String nextCursor) {}

    public record RulesView(List<String> keywords, List<String> urgentKeywords, int postProcedureDays, int slaMinutes, int urgentSlaMinutes) {}

    private final ClinicalInboxRepository repo;
    private final TenantContext tenant;
    // shortcut: in-process claim, covers one instance only; move to a DB 'answering' state when the backend runs more than one replica.
    private final Set<UUID> answering = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final TenantScope tenantScope;
    private final ClinicClock clock;
    private final EventPublisher events;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ClinicalThreadReplies comms;

    ClinicalInboxService(ClinicalInboxRepository repo, TenantContext tenant, TenantScope tenantScope, ClinicClock clock, EventPublisher events,
                         AuditService audit, ActorDirectory actors, ClinicalThreadReplies comms) {
        this.repo = repo;
        this.tenant = tenant;
        this.tenantScope = tenantScope;
        this.clock = clock;
        this.events = events;
        this.audit = audit;
        this.actors = actors;
        this.comms = comms;
    }

    // ---- routing (event consumer) ----

    /** Opens an item for the conversation, or shortens the SLA of the open one when an urgent keyword arrives. Idempotent. Runs in the tenant's transaction. */
    @Transactional
    public void route(UUID tenantId, UUID conversation, String rule) {
        if (!RULES.contains(rule)) throw new IllegalArgumentException("unknown routing rule");
        ClinicalInboxRepository.Rules rules = repo.rules(tenantId);
        boolean urgent = rule.equals("urgent_keyword");
        Instant due = clock.now().plus(urgent ? rules.urgentSlaMinutes() : rules.slaMinutes(), ChronoUnit.MINUTES);
        String priority = urgent ? "urgent" : "routine";
        var created = repo.insertOpen(tenantId, conversation, rule, priority, due);
        if (created.isPresent()) {
            UUID id = created.get();
            audit.record(tenantId, "system", null, "System", "System", null, "nursing.inbox_routed", "clinical_inbox_item", id, null, Map.of("rule", rule, "priority", priority));
            events.publish(tenantId, DomainEventType.NURSING_INBOX_ITEM_CREATED, id, Map.of("itemId", id, "priority", priority, "slaDueAt", due.toString()));
        } else if (urgent && repo.escalateOpen(tenantId, conversation, rule, due) == 1) {
            audit.record(tenantId, "system", null, "System", "System", null, "nursing.inbox_escalated", "clinical_inbox_item", conversation, null, Map.of("rule", rule));
        }
    }

    /** COM-046: a "Not well" check-in reply. Same SLA default as any routed item; the item carries the visit, never text. */
    @Override
    @Transactional
    public void openForCheckin(UUID tenantId, UUID patientId, UUID encounterId, UUID checkinId) {
        Instant due = clock.now().plus(repo.rules(tenantId).slaMinutes(), ChronoUnit.MINUTES);
        repo.insertCheckin(tenantId, patientId, encounterId, checkinId, due).ifPresent(id -> {
            audit.record(tenantId, "system", null, "System", "System", null, "nursing.inbox_routed", "clinical_inbox_item", id, null, Map.of("rule", "checkin_not_well", "priority", "routine"));
            events.publish(tenantId, DomainEventType.NURSING_INBOX_ITEM_CREATED, id, Map.of("itemId", id, "priority", "routine", "slaDueAt", due.toString()));
        });
    }

    /** Reception cleared the clinical tag: an unanswered item is closed. */
    @Transactional
    public void tagCleared(UUID tenantId, UUID conversation) {
        repo.closeOpen(tenantId, conversation);
    }

    // ---- reads ----

    @Transactional(readOnly = true)
    public Page list(String status, String cursor, int limit) {
        String st = status == null || status.isBlank() ? "open" : status;
        if (!STATUSES.contains(st)) throw invalid("status must be open, answered or forwarded.");
        int n = Math.max(1, Math.min(limit, 100));
        Cursor c = cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor);
        List<ClinicalInboxRepository.Item> rows = repo.list(st, c == null ? null : c.createdAt(), c == null ? null : c.id(), n + 1);
        List<ClinicalInboxRepository.Item> page = rows.subList(0, Math.min(n, rows.size()));
        String next = rows.size() > n ? new Cursor(page.get(page.size() - 1).slaDueAt(), page.get(page.size() - 1).id()).encode() : null;
        return new Page(page.stream().map(ClinicalInboxService::view).toList(), next);
    }

    @Transactional(readOnly = true)
    public RulesView rules() {
        return rulesView(repo.rules(tenant.current()));
    }

    // ---- actions ----

    /** The nurse answers with an approved template or, inside the session window, free text. The Gateway enforces both; a refusal keeps its code. */
    public Map<String, Object> reply(UUID t, UUID id, UUID staff, String ip, UUID templateId, String text, String idemKey) {
        if ((templateId == null) == (text == null || text.isBlank())) throw invalid("Send either templateId or text.");
        if (text != null && text.length() > 1000) throw invalid("text: at most 1000 characters.");
        if (!answering.add(id)) throw alreadyHandled(); // a second nurse arriving while the first send is in flight must not message the patient twice
        try {
            ClinicalInboxRepository.Item item = tenantScope.run(t, () -> open(repo.find(id))); // checked after the claim, so a late nurse sees 'answered'
            if (item.conversationRef() == null) throw invalid("This item came from a check-in and has no chat thread. Forward it to the doctor or call the patient.");
            UUID messageRef = templateId != null ? comms.sendTemplate(t, staff, item.conversationRef(), templateId, idemKey)
                    : comms.sendText(t, staff, item.conversationRef(), text, idemKey);
            tenantScope.run(t, () -> {
                if (!repo.markAnswered(id, staff, templateId)) throw alreadyHandled();
                audited(t, staff, ip, "nursing.inbox_answered", id, Map.of("status", "answered", "templateId", String.valueOf(templateId), "messageRef", messageRef.toString()));
            });
            return Map.of("messageRef", messageRef);
        } finally {
            answering.remove(id); // released only after the item is marked answered
        }
    }

    /** One tap to the treating doctor. Until the doctor task list (CLN-017) exists the forwarded item itself is the task (taskId = item id). */
    public Map<String, Object> forward(UUID t, UUID id, UUID staff, String ip, UUID doctorId) {
        ClinicalInboxRepository.Item item = tenantScope.run(t, () -> {
            ClinicalInboxRepository.Item i = open(repo.find(id));
            ActorDirectory.Actor d = actors.listClinicians(t).stream().filter(a -> a.id().equals(doctorId)).findFirst().orElseThrow(() -> invalid("doctorId must be an active clinician."));
            if (!repo.markForwarded(id, d.id())) throw alreadyHandled();
            audited(t, staff, ip, "nursing.inbox_forwarded", id, Map.of("status", "forwarded", "doctorId", doctorId.toString()));
            return i;
        });
        if (item.conversationRef() == null) return Map.of("taskId", id); // a check-in item has no chat thread to tell
        try { // the patient is told in the same session window; a closed window or a Gateway outage never undoes the forward
            comms.sendText(t, staff, item.conversationRef(), DOCTOR_NOTICE, "inbox-forward-" + id);
        } catch (RuntimeException e) {
            log.warn("doctor notice not sent for inbox item {}: {}", id, e.getClass().getSimpleName()); // log-phi-ok: exception class name
        }
        return Map.of("taskId", id);
    }

    /** Owner/CSO: save the clinic's lists and SLA defaults, then hand the word lists to the Gateway. Saved even if the push fails (503: repeat the same PUT). */
    public RulesView saveRules(UUID t, UUID staff, String ip, RulesView in) {
        List<String> kw = words(in.keywords());
        List<String> urgent = words(in.urgentKeywords());
        if (in.postProcedureDays() < 0 || in.postProcedureDays() > 60) throw invalid("postProcedureDays: 0 to 60.");
        if (in.slaMinutes() < 5 || in.slaMinutes() > 1440) throw invalid("slaMinutes: 5 to 1440.");
        if (in.urgentSlaMinutes() < 5 || in.urgentSlaMinutes() > 240) throw invalid("urgentSlaMinutes: 5 to 240.");
        ClinicalInboxRepository.Rules r = new ClinicalInboxRepository.Rules(kw, urgent, in.postProcedureDays(), in.slaMinutes(), in.urgentSlaMinutes());
        tenantScope.run(t, () -> {
            ClinicalInboxRepository.Rules before = repo.rules(t);
            repo.saveRules(t, r, staff);
            audited(t, staff, ip, "nursing.inbox_rules_changed", t, Map.of("before", counts(before), "after", counts(r)));
        });
        comms.pushRoutingRules(t, kw, urgent);
        return rulesView(r);
    }

    // ---- SLA job ----

    /** Flags every open item past its SLA (once) and tells the nurses' topic; returns how many. */
    public int flagBreached(UUID tenantId) {
        return tenantScope.run(tenantId, () -> {
            List<UUID> ids = repo.flagBreached();
            for (UUID id : ids) {
                audit.record(tenantId, "system", null, "System", "System", null, "nursing.inbox_sla_breached", "clinical_inbox_item", id, null, Map.of("status", "open"));
                events.publish(tenantId, DomainEventType.NURSING_INBOX_ITEM_SLA_BREACHED, id, Map.of("itemId", id));
            }
            return ids.size();
        });
    }

    // ---- helpers ----

    private static ClinicalInboxRepository.Item open(java.util.Optional<ClinicalInboxRepository.Item> found) { // the lookup stays in the caller's TenantScope lambda
        ClinicalInboxRepository.Item i = found.orElseThrow(() -> ApiException.notFound("The clinical inbox item was not found."));
        if (!"open".equals(i.status())) throw alreadyHandled();
        return i;
    }

    private void audited(UUID t, UUID staff, String ip, String action, UUID entity, Map<String, Object> after) {
        ActorDirectory.Actor a = actors.findActor(t, staff).orElse(new ActorDirectory.Actor(staff, "Unknown", "Unknown", false));
        audit.record(t, "staff", staff, a.name(), a.role(), ip, action, "clinical_inbox_item", entity, null, after);
    }

    private static Map<String, Object> counts(ClinicalInboxRepository.Rules r) { // the word lists are content, not PHI, but a count keeps the log short
        return Map.of("keywords", r.keywords().size(), "urgentKeywords", r.urgentKeywords().size(), "postProcedureDays", r.postProcedureDays(),
                "slaMinutes", r.slaMinutes(), "urgentSlaMinutes", r.urgentSlaMinutes());
    }

    private static List<String> words(List<String> in) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : in == null ? List.<String>of() : in) {
            String x = w == null ? "" : w.trim().toLowerCase(java.util.Locale.ROOT);
            if (!WORD.matcher(x).matches()) throw invalid("Each keyword is 2 to 40 letters, digits, spaces or hyphens.");
            out.add(x);
        }
        if (out.size() > 100) throw invalid("At most 100 keywords per list.");
        return List.copyOf(out);
    }

    private static RulesView rulesView(ClinicalInboxRepository.Rules r) {
        return new RulesView(r.keywords(), r.urgentKeywords(), r.postProcedureDays(), r.slaMinutes(), r.urgentSlaMinutes());
    }

    private static ItemView view(ClinicalInboxRepository.Item i) {
        return new ItemView(i.id(), i.conversationRef(), i.conversationRef() == null ? "checkin_not_well" : "clinical_question", i.rule(), i.priority(), i.slaDueAt(), i.slaBreachedAt() != null, i.status(),
                i.answeredBy(), i.answeredAt(), i.forwardedTo(), i.encounterId());
    }

    private static ApiException alreadyHandled() {
        return new ApiException(HttpStatus.CONFLICT, "inbox-item-handled", "Already handled", "Someone already answered or forwarded this question.");
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", detail);
    }
}
