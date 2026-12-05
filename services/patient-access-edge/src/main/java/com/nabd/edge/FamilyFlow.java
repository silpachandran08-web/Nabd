package com.nabd.edge;

import com.nabd.edge.FlowHandler.Button;
import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * IDC-013: "Family" from the menu (or the word). The phone's owner adds a person (IDC-010, {@link AddMemberFlow}) or removes someone who
 * can act for them: pick the person, confirm, and Core revokes the access (effective on the next request, audited at Core). Only the
 * adult on the phone sees this; a number that needs re-verification is stopped first by {@link Reverification}. English copy only
 * (shortcut: translated wording comes with the template catalogue, as for MyDataFlow).
 */
@Component
public class FamilyFlow implements Intent {

    static final String BUTTON = "family";
    static final String ADD = "fam:add";
    static final String RM = "fam:r:";
    static final String YES = "fam:y:";
    static final String NO = "fam:no";
    static final Set<String> WORDS = Set.of("family", "my family");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern NAME = Pattern.compile("[\\p{L} .'-]{1,30}");
    private static final int ROWS = 6; // list message: 10 rows, minus add, minus margin

    private final CoreClient core;
    private final AddMemberFlow add;

    FamilyFlow(CoreClient core, AddMemberFlow add) {
        this.core = core;
        this.add = add;
    }

    static boolean claims(Message m) {
        String a = m.buttonAction();
        return a == null ? m.text() != null && WORDS.contains(StatusIntent.normalise(m.text())) : a.equals(BUTTON) || a.startsWith("fam:");
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        if (!claims(m)) {
            return Optional.empty();
        }
        String a = m.buttonAction() == null ? BUTTON : m.buttonAction();
        CoreClient.Member me = core.household(c.tenantId(), c.contactHash()).stream().filter(h -> h.years() >= 18).findFirst().orElse(null);
        if (me == null) {
            return Optional.of(say(c, "We could not find a record for this number. Please contact the clinic.", List.of()));
        }
        if (ADD.equals(a)) {
            return Optional.of(add.begin(c, me.patientRef(), c.context().get("lang")));
        }
        if (NO.equals(a)) {
            return Optional.of(say(c, "Nothing was changed.", List.of()));
        }
        List<CoreClient.Proxy> live = core.proxies(c.tenantId(), me.patientRef()).stream().filter(p -> !"revoked".equals(p.status())).toList();
        if (a.startsWith(RM) || a.startsWith(YES)) {
            boolean confirmed = a.startsWith(YES);
            String id = a.substring(confirmed ? YES.length() : RM.length());
            CoreClient.Proxy p = ID.matcher(id).matches() ? live.stream().filter(x -> x.id().replace("-", "").equals(id)).findFirst().orElse(null) : null;
            if (p == null) {
                return Optional.of(say(c, "That person no longer has access.", List.of()));
            }
            String who = NAME.matcher(p.caregiverFirstName()).matches() ? p.caregiverFirstName() : "This person";
            if (!confirmed) {
                return Optional.of(say(c, "Remove " + who + "? They will no longer be able to book or act for you.",
                        List.of(new Button(YES + id, "Yes, remove"), new Button(NO, "No, keep"))));
            }
            core.revokeProxy(c.tenantId(), me.patientRef(), p.id(), "fam-rm-" + id + "-" + UUID.nameUUIDFromBytes(m.messageId() == null ? id.getBytes() : m.messageId().getBytes()));
            return Optional.of(say(c, who + " can no longer act for you.", List.of()));
        }
        List<Button> rows = new ArrayList<>();
        rows.add(new Button(ADD, "Add a person"));
        StringBuilder text = new StringBuilder("Family");
        for (CoreClient.Proxy p : live) {
            if (rows.size() > ROWS || !ID.matcher(p.id().replace("-", "")).matches() || !NAME.matcher(p.caregiverFirstName()).matches()) {
                continue;
            }
            text.append("\n- ").append(p.caregiverFirstName()).append(" can act for you");
            rows.add(new Button(RM + p.id().replace("-", ""), "Remove " + p.caregiverFirstName()));
        }
        return Optional.of(say(c, rows.size() == 1 ? "Nobody else can act for you yet. You can add a person." : text.toString(), rows));
    }

    private static Outcome say(Conversation c, String text, List<Button> buttons) {
        return new Outcome(c.state(), c.context(), text, buttons);
    }
}
