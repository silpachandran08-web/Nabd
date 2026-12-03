package com.nabd.hms.clinical.templates;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CLN-011: smart phrases ('.fev' expands to text). A personal phrase overrides the clinic phrase with the same code; the
 * client applies that order (the list is personal first). PUT is an upsert, so a retry is harmless; a clinic phrase needs
 * clinical:approve. Every change is audited with before/after. Phrase text is never logged.
 */
@Service
public class SmartPhraseService {

    static final Pattern CODE = Pattern.compile("^\\.[a-z0-9]{2,12}$");
    static final int MAX_TEXT = 2000;
    static final int MAX_PHRASES = 300;

    public record Phrase(String code, String text, String scope) {
    }

    private final SmartPhraseRepository repo;
    private final AuditService audit;
    private final ActorDirectory actors;

    SmartPhraseService(SmartPhraseRepository repo, AuditService audit, ActorDirectory actors) {
        this.repo = repo;
        this.audit = audit;
        this.actors = actors;
    }

    @Transactional
    public List<Phrase> list(UUID tenantId, UUID doctorId) {
        return repo.visible(tenantId, doctorId).stream().map(r -> new Phrase(r.code(), r.text(), r.scope())).toList();
    }

    @Transactional
    public Phrase put(UUID tenantId, UUID staffId, boolean approver, String code, String text, String rawScope) {
        if (code == null || !CODE.matcher(code).matches()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CODE_INVALID", "Invalid phrase code",
                    "A phrase code is a dot then 2 to 12 lower-case letters or digits, like .fev");
        }
        if (text == null || text.isBlank() || text.length() > MAX_TEXT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-smart-phrase", "Invalid smart phrase",
                    "The phrase text must be 1 to " + MAX_TEXT + " characters.");
        }
        String scope = NoteTemplateRules.scope(rawScope);
        boolean clinic = NoteTemplateRules.CLINIC.equals(scope);
        if (clinic && !approver) {
            throw NoteTemplateRules.approveRequired();
        }
        UUID owner = clinic ? null : staffId;
        Phrase after = new Phrase(code, text, scope);
        if (update(tenantId, staffId, owner, after)) {
            return after;
        }
        if (repo.count(tenantId, owner) >= MAX_PHRASES) {
            throw new ApiException(HttpStatus.CONFLICT, "smart-phrase-limit", "Phrase limit reached",
                    "You can keep at most " + MAX_PHRASES + " phrases.");
        }
        UUID id = UUID.randomUUID();
        if (repo.insert(id, tenantId, owner, scope, code, text, staffId)) {
            record(tenantId, staffId, "smart_phrase.created", id, null, after);
        } else {
            update(tenantId, staffId, owner, after); // CLN-011-D4: a concurrent first PUT inserted it; this one is an update
        }
        return after;
    }

    /** Updates the existing phrase if there is one (audited only when the text changes); false when none exists yet. */
    @Transactional(propagation = Propagation.MANDATORY)
    private boolean update(UUID tenantId, UUID staffId, UUID owner, Phrase after) {
        var cur = repo.find(tenantId, owner, after.code());
        if (cur.isEmpty()) {
            return false;
        }
        if (!cur.get().text().equals(after.text())) { // same text: nothing changed, nothing to audit
            repo.updateText(tenantId, cur.get().id(), after.text(), staffId);
            record(tenantId, staffId, "smart_phrase.updated", cur.get().id(),
                    new Phrase(after.code(), cur.get().text(), after.scope()), after);
        }
        return true;
    }

    private void record(UUID tenantId, UUID staffId, String action, UUID id, Object before, Object after) {
        ActorDirectory.Actor actor = actors.findActor(tenantId, staffId).orElseThrow(ApiException::notFound);
        audit.record(tenantId, "staff", staffId, actor.name(), actor.role(), null, action, "smart_phrase", id, before, after);
    }

    static Map<String, Object> items(List<Phrase> phrases) {
        return Map.of("items", phrases);
    }
}
