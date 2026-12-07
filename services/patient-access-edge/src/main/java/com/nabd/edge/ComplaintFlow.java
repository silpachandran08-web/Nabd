package com.nabd.edge;

import com.nabd.edge.FlowHandler.Button;
import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import com.nabd.edge.FlowHandler.State;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * COM-058: 'complain' (or 'complaint') from any step: the patient taps what it is about (service or staff, billing, a privacy concern), types it in a few
 * words, and Core opens the complaint and answers with the public reference, which the chat shows at once. The words go to Core in that one call and are
 * never kept in the conversation row. The patient is the 'self' member of the phone's household; an unregistered number is asked to register first.
 * English copy only (shortcut: translated wording comes with the template catalogue, as for MyDataFlow).
 */
@Component
public class ComplaintFlow implements Intent {

    static final String BUTTON = "complain";
    static final String SERVICE = "cm_service";
    static final String BILLING = "cm_billing";
    static final String PRIVACY = "cm_privacy";
    static final int MAX_TEXT = 1000;
    static final Set<String> WORDS = Set.of("complain", "complaint", "make a complaint", "i want to complain", "i have a complaint", "grievance", "शिकायत");
    static final String ASK_CATEGORY = "We are sorry something went wrong. What is your complaint about?";
    static final String ASK_TEXT = "Please tell us what happened, in a few words. Please do not send medical details in this chat.";
    static final String NO_RECORD = "Please register with the clinic first, then tell us your complaint here.";
    static final String REFUSED = "We could not take your complaint from this number. Please contact the clinic.";

    private final CoreClient core;

    ComplaintFlow(CoreClient core) {
        this.core = core;
    }

    static List<Button> categories() {
        return List.of(new Button(SERVICE, "Service or staff"), new Button(BILLING, "Billing"), new Button(PRIVACY, "Privacy concern"));
    }

    private static Map<String, String> fresh(Conversation c) {
        Map<String, String> ctx = new HashMap<>();
        if (c.context().get("lang") != null) {
            ctx.put("lang", c.context().get("lang"));
        }
        return ctx;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        boolean asked = BUTTON.equals(m.buttonAction()) || (m.buttonAction() == null && m.text() != null && WORDS.contains(StatusIntent.normalise(m.text())));
        if (!asked) {
            return Optional.empty();
        }
        String self = core.household(c.tenantId(), c.contactHash()).stream().filter(x -> "self".equals(x.relation())).map(CoreClient.Member::patientRef).findFirst().orElse(null);
        if (self == null) {
            return Optional.of(new Outcome(c.state(), c.context(), NO_RECORD));
        }
        Map<String, String> ctx = fresh(c);
        ctx.put("who", self);
        return Optional.of(new Outcome(State.COMPLAINT_CATEGORY, ctx, ASK_CATEGORY, categories()));
    }

    /** Step 1: the tapped category. Anything else asks again. */
    @Component
    static class Category implements FlowHandler {
        @Override
        public State state() {
            return State.COMPLAINT_CATEGORY;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            String cat = SERVICE.equals(m.buttonAction()) ? "service" : BILLING.equals(m.buttonAction()) ? "billing" : PRIVACY.equals(m.buttonAction()) ? "privacy" : null;
            if (cat == null || c.context().get("who") == null) {
                return new Outcome(State.COMPLAINT_CATEGORY, c.context(), "Please tap one of the buttons above.", categories());
            }
            Map<String, String> ctx = new HashMap<>(c.context());
            ctx.put("cmCat", cat);
            return new Outcome(State.COMPLAINT_TEXT, ctx, ASK_TEXT);
        }
    }

    /** Step 2: the words; Core opens the complaint and the reference is shown. */
    @Component
    static class Text implements FlowHandler {
        private final CoreClient core;

        Text(CoreClient core) {
            this.core = core;
        }

        @Override
        public State state() {
            return State.COMPLAINT_TEXT;
        }

        @Override
        public Outcome handle(Conversation c, Message m) {
            String words = m.buttonAction() == null && m.text() != null ? m.text().strip() : "";
            if (words.isEmpty()) {
                return new Outcome(State.COMPLAINT_TEXT, c.context(), "Please type what happened, in a few words.");
            }
            if (words.length() > MAX_TEXT) {
                return new Outcome(State.COMPLAINT_TEXT, c.context(), "That is too long. Please describe it in fewer than " + MAX_TEXT + " characters.");
            }
            String ref = c.context().get("who"), cat = c.context().get("cmCat");
            if (ref == null || cat == null) {
                return new Outcome(State.DONE, fresh(c), "We could not continue. Please start again by typing complaint.");
            }
            String text;
            try {
                String number = core.createComplaint(c.tenantId(), ref, cat, words, "complaint:" + m.messageId());
                text = "We have received your complaint." + (number.isBlank() ? "" : " Your reference is " + number + ".")
                        + " A member of the clinic will look into it and we will message you here. Please keep the reference for any follow-up.";
            } catch (Http.UpstreamStatusException e) {
                if (e.status != 400 && e.status != 403 && e.status != 404 && e.status != 422) {
                    throw e;
                }
                text = REFUSED;
            }
            return new Outcome(State.DONE, fresh(c), text);
        }
    }
}
