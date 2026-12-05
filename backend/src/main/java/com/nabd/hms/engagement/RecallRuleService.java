package com.nabd.hms.engagement;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.engagement.dto.RecallRuleRequest;
import com.nabd.hms.engagement.dto.RecallRuleRequest.Trigger;
import com.nabd.hms.engagement.dto.RecallRuleResponse;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * COM-053: the clinic's recall rules (setup:view lists, setup:edit changes; every change is audited). A clinic with no rule yet gets the
 * starter rules of its specialties on first read. Rules are never deleted, only deactivated: orders already made stay as they are.
 */
@Service
public class RecallRuleService {

    static final String SUBJECT = "recall_rule";
    private static final Map<String, String> REF_FIELD = Map.of("charge", "chargeCode", "chronic_condition", "condition", "vaccine", "vaccine");

    private final RecallRuleRepository repo;
    private final AuditService audit;
    private final ActorDirectory actors;

    RecallRuleService(RecallRuleRepository repo, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public List<RecallRuleResponse> list(UUID tenantId) {
        if (repo.count(tenantId) == 0) repo.seedStarterRules(tenantId);
        return repo.list(tenantId);
    }

    @Transactional
    public RecallRuleResponse create(UUID tenantId, UUID staffId, RecallRuleRequest req) {
        if (req.name() == null || req.trigger() == null) throw invalid("name and trigger are required.");
        String type = type(req.trigger());
        Integer interval = req.intervalDays();
        UUID id = repo.insert(tenantId, name(req.name()), type, ref(type, req.trigger()), interval(type, interval),
                callback(req.callbackAfterDays() == null ? 7 : req.callbackAfterDays()), maxMsgs(req.maxMessages() == null ? 2 : req.maxMessages()),
                purpose(req.purpose()), req.active() == null || req.active());
        RecallRuleResponse out = repo.find(tenantId, id).orElseThrow();
        record(tenantId, staffId, "recall_rule.created", id, null, out);
        return out;
    }

    @Transactional
    public RecallRuleResponse update(UUID tenantId, UUID staffId, UUID id, RecallRuleRequest req) {
        RecallRuleResponse cur = repo.find(tenantId, id).orElseThrow(ApiException::notFound);
        purpose(req.purpose()); // a promotional purpose is refused even when sent alone
        Trigger t = req.trigger() != null ? req.trigger() : cur.trigger();
        String type = type(t);
        Integer interval = req.intervalDays() != null ? req.intervalDays() : cur.intervalDays();
        repo.update(tenantId, id, req.name() != null ? name(req.name()) : cur.name(), type, ref(type, t), interval(type, interval),
                callback(req.callbackAfterDays() != null ? req.callbackAfterDays() : cur.callbackAfterDays()),
                maxMsgs(req.maxMessages() != null ? req.maxMessages() : cur.maxMessages()), req.active() != null ? req.active() : cur.active());
        RecallRuleResponse out = repo.find(tenantId, id).orElseThrow();
        record(tenantId, staffId, "recall_rule.updated", id, cur, out);
        return out;
    }

    private static String type(Trigger t) {
        if (t == null || t.type() == null || !REF_FIELD.containsKey(t.type())) throw invalid("trigger.type must be charge, chronic_condition or vaccine.");
        return t.type();
    }

    private static String ref(String type, Trigger t) {
        String v = switch (type) {
            case "charge" -> t.chargeCode();
            case "chronic_condition" -> t.condition();
            default -> t.vaccine();
        };
        v = v == null || v.isBlank() ? null : v.trim();
        if (v == null && "charge".equals(type)) throw invalid("A charge trigger needs trigger.chargeCode.");
        if (v != null && v.length() > 64) throw invalid("trigger." + REF_FIELD.get(type) + " is too long (64 characters at most).");
        return v;
    }

    private static Integer interval(String type, Integer days) {
        if (days == null) {
            if ("charge".equals(type)) throw invalid("A charge trigger needs intervalDays.");
            return null;
        }
        if (days < 1 || days > RecallService.MAX_INTERVAL_DAYS) throw invalid("intervalDays must be between 1 and " + RecallService.MAX_INTERVAL_DAYS + ".");
        return days;
    }

    private static Integer callback(Integer d) {
        if (d < 1 || d > 90) throw invalid("callbackAfterDays must be between 1 and 90.");
        return d;
    }

    private static Integer maxMsgs(Integer m) {
        if (m < 1 || m > 10) throw invalid("maxMessages must be between 1 and 10.");
        return m;
    }

    private static String name(String n) {
        String v = n.trim();
        if (v.isEmpty() || v.length() > 80) throw invalid("name must be 1 to 80 characters.");
        return v;
    }

    /** Only the care purpose exists: a recall is a care message, never promotional (T-308). */
    private static String purpose(String p) {
        if (p != null && !"recall_due".equals(p)) throw invalid("purpose must be recall_due: recalls are care messages, never promotional.");
        return "recall_due";
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-trigger", "Invalid recall rule", detail, Map.of("code", "INVALID_TRIGGER"));
    }

    private void record(UUID tenantId, UUID staffId, String action, UUID id, RecallRuleResponse before, RecallRuleResponse after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, action, SUBJECT, id, view(before), view(after));
    }

    private static Map<String, Object> view(RecallRuleResponse r) {
        if (r == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", r.name());
        m.put("triggerType", r.trigger().type());
        m.put("intervalDays", r.intervalDays());
        m.put("callbackAfterDays", r.callbackAfterDays());
        m.put("maxMessages", r.maxMessages());
        m.put("active", r.active());
        return m;
    }
}
