package com.nabd.edge;

import com.nabd.edge.FlowHandler.Button;
import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * COM-051: 'privacy' from any step shows the privacy submenu: a copy of my data, fix my details, delete my data (each one starts
 * {@link MyDataFlow}'s code and date-of-birth check), and the two instant choices 'Stop marketing' and 'Stop messages', which need no
 * code, like a STOP (COM-002): one call to Core withdraws the consent. English copy only (shortcut: translated wording with the
 * template catalogue, as for MyDataFlow).
 */
@Component
public class PrivacyMenuIntent implements Intent {

    static final String MENU = "privacy";
    static final String STOP_MARKETING = "pv_stopmkt";
    static final String STOP_MESSAGES = "pv_stopmsg";
    static final Set<String> WORDS = Set.of("privacy", "my privacy", "privacy menu", "गोपनीयता");
    static final String MENU_TEXT = "Your privacy choices. What would you like to do?";
    static final String MARKETING_OFF = "Done. You will not get offers or promotions from us any more. Reminders and notices about your care are not affected.";
    static final String MESSAGES_OFF = "Done. We will not send you reminders and updates any more. Your records are not touched. Notices about a privacy request you made can still arrive here. "
            + "To switch messages back on, please contact the clinic.";

    private final PrivacyClient privacy;

    PrivacyMenuIntent(PrivacyClient privacy) {
        this.privacy = privacy;
    }

    static List<Button> menu() {
        return List.of(new Button(MyDataFlow.BUTTON, "Copy of my data"), new Button(MyDataFlow.FIX, "Fix my details"), new Button(MyDataFlow.DELETE, "Delete my data"),
                new Button(STOP_MARKETING, "Stop marketing"), new Button(STOP_MESSAGES, "Stop messages"));
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        String a = m.buttonAction();
        if (STOP_MARKETING.equals(a) || STOP_MESSAGES.equals(a)) {
            return Optional.of(stop(c, m, STOP_MARKETING.equals(a) ? "marketing" : "messaging"));
        }
        if (MENU.equals(a) || (a == null && m.text() != null && WORDS.contains(StatusIntent.normalise(m.text())))) {
            return Optional.of(new Outcome(c.state(), c.context(), MENU_TEXT, menu()));
        }
        return Optional.empty();
    }

    /** Instant: no code, no date of birth. 404 = Core knows no one on this phone. */
    private Outcome stop(Conversation c, Message m, String purpose) {
        String text;
        try {
            privacy.withdrawConsent(c.tenantId(), c.contactHash(), purpose, "consent:" + purpose + ":" + m.messageId());
            text = "marketing".equals(purpose) ? MARKETING_OFF : MESSAGES_OFF;
        } catch (Http.UpstreamStatusException e) {
            if (e.status != 404 && e.status != 403 && e.status != 400) {
                throw e;
            }
            text = MyDataFlow.NO_RECORD;
        }
        return new Outcome(c.state(), c.context(), text);
    }
}
